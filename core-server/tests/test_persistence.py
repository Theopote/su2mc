"""Phase 2.2.3b persistence WAL harden + Engine Batch/ACK WAL tests."""
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.persistence import (
    Persistence,
    PersistenceError,
    load_snapshot,
    write_snapshot,
)


def _issued(batch_id="b1", session="s", revision=1, ops=None):
    return {
        "type": "batch_issued",
        "batch_id": batch_id,
        "session_id": session,
        "revision": revision,
        "operations": ops if ops is not None else [],
    }


def _acked(batch_id="b1", session="s", results=None):
    return {
        "type": "batch_ack",
        "batch_id": batch_id,
        "session_id": session,
        "revision": 1,
        "results": results if results is not None else ["ok"],
    }


class SnapshotPersistenceTests(unittest.TestCase):
    def test_write_and_load_roundtrip_with_backup(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            value = {"format": 1, "revision": 3, "checkpoint_lsn": 0, "desired": []}
            stats = write_snapshot(path, value)
            self.assertGreater(stats["snapshot_bytes"], 0)
            self.assertEqual(load_snapshot(path)["revision"], 3)
            write_snapshot(path, {**value, "revision": 4})
            self.assertTrue(path.with_name("core-state.json.bak").exists())
            self.assertEqual(load_snapshot(path)["revision"], 4)
            self.assertEqual(load_snapshot(path.with_name("core-state.json.bak"))["revision"], 3)


class WalPersistenceTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state = Path(self.tmp.name) / "core-state.json"
        write_snapshot(self.state, {"format": 1, "checkpoint_lsn": 0})
        self.store = Persistence(self.state)

    def tearDown(self):
        self.tmp.cleanup()

    def test_append_read_and_replay_idempotent(self):
        first = self.store.append_transaction(_issued())
        self.assertEqual(first["lsn"], 1)
        self.store.append_transaction(_acked())
        records = list(self.store.read_transactions(after_lsn=0))
        self.assertEqual(len(records), 2)
        seen = {}
        applied = []
        self.store.replay_transactions(0, applied.append, seen=seen)
        self.assertEqual(len(applied), 2)
        self.store.append_transaction(_acked())
        applied2 = []
        self.store.replay_transactions(0, applied2.append, seen=seen)
        self.assertEqual(applied2, [])

    def test_torn_tail_truncated_before_append_roundtrip(self):
        self.store.append_transaction(_issued("ok"))
        with self.store.wal_path.open("ab") as stream:
            stream.write(b'{"lsn":2,"type":"batch_ack"')  # torn
        # Restart repairs tail then allows append.
        restarted = Persistence(self.state)
        self.assertEqual(restarted.wal_path.stat().st_size, restarted.valid_end_offset)
        restarted.append_transaction(_acked("ok", results=[]))
        again = Persistence(self.state)
        records = list(again.read_transactions(after_lsn=0))
        self.assertEqual(len(records), 2)
        self.assertEqual(records[0]["batch_id"], "ok")
        self.assertEqual(records[1]["type"], "batch_ack")

    def test_mid_file_corruption_hard_fails(self):
        self.store.append_transaction(_issued("a"))
        from su2mc_core.persistence import record_checksum
        body = {
            "lsn": 2,
            "type": "batch_issued",
            "batch_id": "b",
            "session_id": "s",
            "revision": 1,
            "operations": [],
        }
        body["checksum"] = record_checksum(body)
        with self.store.wal_path.open("ab") as stream:
            stream.write(b"{not-json}\n")
            stream.write((json.dumps(body) + "\n").encode("utf-8"))
        with self.assertRaises(PersistenceError):
            Persistence(self.state)

    def test_checksum_mismatch_at_tail_ignored_on_read(self):
        self.store.append_transaction(_issued("a"))
        bad = {
            "lsn": 2,
            "type": "batch_ack",
            "batch_id": "a",
            "session_id": "s",
            "revision": 1,
            "results": ["ok"],
            "checksum": "deadbeef",
        }
        with self.store.wal_path.open("ab") as stream:
            stream.write((json.dumps(bad) + "\n").encode("utf-8"))
        records = list(self.store.read_transactions(after_lsn=0))
        self.assertEqual(len(records), 1)

    def test_append_failure_does_not_advance_lsn(self):
        before = self.store.next_lsn
        with patch.object(Path, "open", side_effect=OSError("disk full")):
            with self.assertRaises(OSError):
                self.store.append_transaction(_issued("x"))
        self.assertEqual(self.store.next_lsn, before)
        self.assertTrue(not self.store.wal_path.exists() or self.store.wal_path.stat().st_size == 0)

    def test_fsync_failure_rolls_back_to_pre_len(self):
        self.store.append_transaction(_issued("keep"))
        pre = self.store.wal_path.stat().st_size
        before_lsn = self.store.next_lsn
        fails = {"n": 0}
        real_fsync = __import__("os").fsync

        def flaky_fsync(fd):
            fails["n"] += 1
            if fails["n"] == 1:
                raise OSError("fsync failed")
            return real_fsync(fd)

        with patch("su2mc_core.persistence.os.fsync", side_effect=flaky_fsync):
            with self.assertRaises(OSError):
                self.store.append_transaction(_issued("fail"))
        self.assertFalse(self.store.append_blocked)
        self.assertEqual(self.store.next_lsn, before_lsn)
        self.assertEqual(self.store.wal_path.stat().st_size, pre)
        ok = self.store.append_transaction(_issued("fail"))
        self.assertEqual(ok["lsn"], before_lsn)
        records = list(self.store.read_transactions(after_lsn=0))
        self.assertEqual([r["batch_id"] for r in records], ["keep", "fail"])

    def test_lsn_gap_raises(self):
        self.store.append_transaction(_issued("a"))
        with self.store.wal_path.open("ab") as stream:
            from su2mc_core.persistence import record_checksum
            body = {
                "lsn": 3,
                "type": "batch_issued",
                "batch_id": "gap",
                "session_id": "s",
                "revision": 1,
                "operations": [],
            }
            body["checksum"] = record_checksum(body)
            stream.write((json.dumps(body) + "\n").encode("utf-8"))
        with self.assertRaises(PersistenceError) as ctx:
            list(self.store.read_transactions(after_lsn=0))
        self.assertIn("gap", str(ctx.exception).lower())

    def test_duplicate_lsn_conflict_content(self):
        first = self.store.append_transaction(_issued("a"))
        with self.store.wal_path.open("ab") as stream:
            from su2mc_core.persistence import record_checksum
            body = {
                "lsn": first["lsn"],
                "type": "batch_issued",
                "batch_id": "other",
                "session_id": "s",
                "revision": 1,
                "operations": [],
            }
            body["checksum"] = record_checksum(body)
            stream.write((json.dumps(body) + "\n").encode("utf-8"))
        with self.assertRaises(PersistenceError):
            list(self.store.read_transactions(after_lsn=0))

    def test_checkpoint_rejects_beyond_applied(self):
        self.store.append_transaction(_issued("c"))
        with self.assertRaises(PersistenceError):
            self.store.checkpoint({"format": 1}, up_to_lsn=100, last_applied_lsn=10)

    def test_checkpoint_failure_keeps_wal(self):
        self.store.append_transaction(_issued("keep"))
        wal_before = self.store.wal_path.read_bytes()

        def fail_write(path, value):
            raise OSError("snapshot failed")

        with patch("su2mc_core.persistence.write_snapshot", side_effect=fail_write):
            with self.assertRaises(OSError):
                self.store.checkpoint({"format": 1}, up_to_lsn=1, last_applied_lsn=1)
        self.assertEqual(self.store.wal_path.read_bytes(), wal_before)

    def test_compact_requires_durable_snapshot_lsn(self):
        self.store.append_transaction(_issued("c1"))
        with self.assertRaises(PersistenceError):
            self.store.compact_wal(1)
        self.store.checkpoint({"format": 1, "revision": 1}, up_to_lsn=1, last_applied_lsn=1)
        self.assertEqual(load_snapshot(self.state)["checkpoint_lsn"], 1)
        remaining = list(self.store.read_transactions(after_lsn=0))
        self.assertEqual(len(remaining), 1)
        self.store.checkpoint({"format": 1, "revision": 2}, up_to_lsn=1, last_applied_lsn=1)
        self.assertEqual(list(self.store.read_transactions(after_lsn=0)), [])


class EngineBatchWalTests(unittest.TestCase):
    def _bound_engine(self, path, n=10, checkpoint_desired=True):
        from su2mc_core.engine import Engine
        engine = Engine(state_path=path)
        engine.bind({
            "session_id": "s",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": [],
        })
        engine.desired = {(i, 80, 0): "minecraft:white_concrete" for i in range(n)}
        engine.acknowledged = {}
        engine.ready = True
        engine.requeue()
        if checkpoint_desired:
            # Flush desired into snapshot (+ .bak) before WAL-only batch/ack work.
            engine._durable_checkpoint()
        return engine

    def test_batch_wal_failure_does_not_leak_inflight(self):
        from su2mc_core.engine import Engine

        with tempfile.TemporaryDirectory() as tmp:
            engine = self._bound_engine(Path(tmp) / "core-state.json")
            real = engine._append_durable_transaction
            calls = {"n": 0}

            def flaky(record):
                calls["n"] += 1
                if calls["n"] == 1:
                    raise OSError("disk full")
                return real(record)

            with patch.object(engine, "_append_durable_transaction", side_effect=flaky):
                with self.assertRaises(OSError):
                    engine.batch("s")
            self.assertIsNone(engine.inflight)
            self.assertEqual(len(engine.remaining), 10)
            batch = engine.batch("s")
            self.assertEqual(batch["type"], "batch")
            self.assertIsNotNone(engine.inflight)
            # Snapshot may not contain inflight; WAL replay restores it.
            restored = Engine(state_path=engine.state_path)
            self.assertEqual(restored.inflight["batch_id"], batch["batch_id"])
            status = engine.status()
            self.assertEqual(status["queued"] + status["inflight"], status["pending"])
            self.assertEqual(status["inflight"], len(batch["operations"]))

    def test_ack_uses_wal_not_full_snapshot_each_time(self):
        with tempfile.TemporaryDirectory() as tmp:
            engine = self._bound_engine(Path(tmp) / "core-state.json", n=3)
            snaps_before = engine.metrics.get("snapshot_calls", 0)
            batch = engine.batch("s")
            engine.ack({
                "session_id": "s",
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })
            self.assertGreater(engine.metrics.get("wal_calls", 0), 0)
            # Normal ACK should not force a new full snapshot (bind already checkpointed).
            self.assertEqual(engine.metrics.get("snapshot_calls", 0), snaps_before)

    def test_lost_response_after_wal_ack_is_idempotent(self):
        with tempfile.TemporaryDirectory() as tmp:
            engine = self._bound_engine(Path(tmp) / "core-state.json", n=2)
            batch = engine.batch("s")
            payload = {
                "session_id": "s",
                "batch_id": batch["batch_id"],
                "results": ["ok", "ok"],
            }
            engine.ack(payload)
            # Client lost response; retry same ACK.
            status = engine.ack(payload)
            self.assertEqual(status["pending"], 0)
            with self.assertRaises(Exception):
                engine.ack({**payload, "results": ["ok", "skipped"]})

    def test_restore_replays_wal_inflight_and_ack(self):
        from su2mc_core.engine import Engine

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=4)
            batch = engine.batch("s")
            engine.ack({
                "session_id": "s",
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })
            restored = Engine(state_path=path)
            self.assertEqual(restored.acknowledged, engine.desired)
            self.assertIsNone(restored.inflight)
            self.assertFalse(restored.remaining)

    def test_bak_plus_wal_restore_order(self):
        from su2mc_core.engine import Engine

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=2)
            batch = engine.batch("s")
            # Corrupt primary but keep bak + WAL.
            path.write_text("{not-json", encoding="utf-8")
            recovered = Engine(state_path=path)
            self.assertIsNotNone(recovered.inflight)
            self.assertEqual(recovered.inflight["batch_id"], batch["batch_id"])

    def test_session_isolation_on_replay(self):
        from su2mc_core.engine import Engine

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=2)
            batch = engine.batch("s")
            # Force a checkpoint so WAL retains records under bak floor, then rebind.
            engine._durable_checkpoint()
            engine.bind({
                "session_id": "other",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
                "owned": [],
            })
            restored = Engine(state_path=path)
            self.assertNotEqual(
                (restored.inflight or {}).get("batch_id"),
                batch["batch_id"],
            )
            self.assertEqual(restored.binding["session_id"], "other")


if __name__ == "__main__":
    unittest.main()
