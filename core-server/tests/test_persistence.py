"""Phase 2.2.3a persistence snapshot + WAL foundation tests."""
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.persistence import Persistence, PersistenceError, load_snapshot, write_snapshot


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
        first = self.store.append_transaction({
            "type": "batch_issued",
            "batch_id": "b1",
            "session_id": "s",
            "revision": 1,
            "operations": [{"op": "set", "pos": [0, 80, 0], "block": "minecraft:stone"}],
        })
        self.assertEqual(first["lsn"], 1)
        self.store.append_transaction({
            "type": "batch_ack",
            "batch_id": "b1",
            "session_id": "s",
            "revision": 1,
            "results": ["ok"],
        })
        records = list(self.store.read_transactions(after_lsn=0))
        self.assertEqual(len(records), 2)
        seen = set()
        applied = []
        self.store.replay_transactions(0, applied.append, seen=seen)
        self.assertEqual(len(applied), 2)
        # Duplicate batch_ack with new lsn is skipped by idempotency key.
        self.store.append_transaction({
            "type": "batch_ack",
            "batch_id": "b1",
            "session_id": "s",
            "revision": 1,
            "results": ["ok"],
        })
        applied2 = []
        self.store.replay_transactions(0, applied2.append, seen=seen)
        self.assertEqual(applied2, [])

    def test_torn_tail_is_ignored(self):
        self.store.append_transaction({"type": "batch_issued", "batch_id": "ok", "operations": []})
        with self.store.wal_path.open("ab") as stream:
            stream.write(b'{"lsn":2,"type":"batch_ack"')  # torn
        records = list(self.store.read_transactions(after_lsn=0))
        self.assertEqual(len(records), 1)
        self.assertEqual(records[0]["batch_id"], "ok")

    def test_checksum_mismatch_stops_replay(self):
        self.store.append_transaction({"type": "batch_issued", "batch_id": "a", "operations": []})
        bad = {
            "lsn": 2,
            "type": "batch_ack",
            "batch_id": "a",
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
                self.store.append_transaction({"type": "batch_issued", "batch_id": "x", "operations": []})
        self.assertEqual(self.store.next_lsn, before)
        self.assertTrue(not self.store.wal_path.exists() or self.store.wal_path.stat().st_size == 0)

    def test_checkpoint_failure_keeps_wal(self):
        self.store.append_transaction({"type": "batch_issued", "batch_id": "keep", "operations": []})
        wal_before = self.store.wal_path.read_bytes()

        def fail_write(path, value):
            raise OSError("snapshot failed")

        with patch("su2mc_core.persistence.write_snapshot", side_effect=fail_write):
            with self.assertRaises(OSError):
                self.store.checkpoint({"format": 1}, up_to_lsn=1)
        self.assertEqual(self.store.wal_path.read_bytes(), wal_before)

    def test_compact_requires_durable_snapshot_lsn(self):
        self.store.append_transaction({"type": "batch_issued", "batch_id": "c1", "operations": []})
        with self.assertRaises(PersistenceError):
            self.store.compact_wal(1)
        self.store.checkpoint({"format": 1, "revision": 1}, up_to_lsn=1)
        self.assertEqual(load_snapshot(self.state)["checkpoint_lsn"], 1)
        # .bak still references LSN 0, so record 1 is retained for backup recovery.
        remaining = list(self.store.read_transactions(after_lsn=0))
        self.assertEqual(len(remaining), 1)
        # Another checkpoint promotes .bak to LSN 1, allowing safe compaction.
        self.store.checkpoint({"format": 1, "revision": 2}, up_to_lsn=1)
        self.assertEqual(list(self.store.read_transactions(after_lsn=0)), [])


class EngineBatchPersistContractTests(unittest.TestCase):
    def test_batch_persist_failure_does_not_leak_inflight(self):
        from unittest.mock import patch
        from su2mc_core.engine import Engine

        with tempfile.TemporaryDirectory() as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            engine.bind({
                "session_id": "s",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
                "owned": [],
            })
            engine.desired = {(i, 80, 0): "minecraft:white_concrete" for i in range(10)}
            engine.acknowledged = {}
            engine.ready = True
            engine.requeue()
            real = engine.persist
            calls = {"n": 0}

            def flaky():
                calls["n"] += 1
                if calls["n"] == 1:
                    raise OSError("disk full")
                return real()

            with patch.object(engine, "persist", side_effect=flaky):
                with self.assertRaises(OSError):
                    engine.batch("s")
            self.assertIsNone(engine.inflight)
            self.assertEqual(len(engine.remaining), 10)
            # Retry succeeds and returns a durable batch.
            batch = engine.batch("s")
            self.assertEqual(batch["type"], "batch")
            self.assertIsNotNone(engine.inflight)
            restored = Engine(state_path=engine.state_path)
            self.assertEqual(restored.inflight["batch_id"], batch["batch_id"])
            status = engine.status()
            self.assertEqual(status["queued"] + status["inflight"], status["pending"])
            self.assertEqual(status["inflight"], len(batch["operations"]))


if __name__ == "__main__":
    unittest.main()
