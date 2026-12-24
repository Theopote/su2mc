"""Phase 2.2.3c WAL performance + recovery finalization tests."""
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.persistence import (
    Persistence,
    PersistenceError,
    load_snapshot,
    peek_wal_lsn,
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


def _acked(batch_id="b1", session="s", results=None, revision=1):
    return {
        "type": "batch_ack",
        "batch_id": batch_id,
        "session_id": session,
        "revision": revision,
        "results": results if results is not None else ["ok"],
    }


def assert_engine_state_equal(test, before, after, label=""):
    prefix = f"{label}: " if label else ""
    test.assertEqual(before.binding, after.binding, f"{prefix}binding")
    test.assertEqual(before.revision, after.revision, f"{prefix}revision")
    test.assertEqual(before.desired, after.desired, f"{prefix}desired")
    test.assertEqual(before.acknowledged, after.acknowledged, f"{prefix}acknowledged")
    test.assertEqual(before.revoked, after.revoked, f"{prefix}revoked")
    test.assertEqual(before.blocked, after.blocked, f"{prefix}blocked")
    test.assertEqual(before.forced, after.forced, f"{prefix}forced")
    test.assertEqual(before.inflight, after.inflight, f"{prefix}inflight")
    test.assertEqual(before.retired, after.retired, f"{prefix}retired")
    test.assertEqual(before.retired_acks, after.retired_acks, f"{prefix}retired_acks")
    test.assertEqual(before.last_ack, after.last_ack, f"{prefix}last_ack")
    test.assertEqual(before.checkpoint_lsn, after.checkpoint_lsn, f"{prefix}checkpoint_lsn")
    test.assertEqual(before.last_applied_lsn, after.last_applied_lsn, f"{prefix}last_applied_lsn")
    test.assertEqual(before.bind_generation, after.bind_generation, f"{prefix}bind_generation")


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

    def test_preserve_backup_skips_copying_primary(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            write_snapshot(path, {"format": 1, "revision": 1, "checkpoint_lsn": 0})
            write_snapshot(path, {"format": 1, "revision": 2, "checkpoint_lsn": 0})
            bak = path.with_name("core-state.json.bak")
            self.assertEqual(load_snapshot(bak)["revision"], 1)
            # Simulate corrupt primary bytes still on disk while writing recovery snapshot.
            path.write_text("{corrupt", encoding="utf-8")
            write_snapshot(
                path,
                {"format": 1, "revision": 2, "checkpoint_lsn": 5, "desired": []},
                preserve_backup=True,
            )
            self.assertEqual(load_snapshot(bak)["revision"], 1)
            self.assertEqual(load_snapshot(path)["revision"], 2)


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

    def test_hot_append_does_not_rescan_history(self):
        scans_after_open = self.store.metrics["wal_scan_calls"]
        for i in range(20):
            self.store.append_transaction(_issued(f"b{i}"))
        self.assertEqual(self.store.metrics["wal_scan_calls"], scans_after_open)
        # Tamper size → next append must repair/rescan once.
        with self.store.wal_path.open("ab") as stream:
            stream.write(b'{"lsn":99')
        before = self.store.metrics["wal_scan_calls"]
        self.store.append_transaction(_issued("after-repair"))
        self.assertGreater(self.store.metrics["wal_scan_calls"], before)

    def test_torn_tail_truncated_before_append_roundtrip(self):
        self.store.append_transaction(_issued("ok"))
        with self.store.wal_path.open("ab") as stream:
            stream.write(b'{"lsn":2,"type":"batch_ack"')  # torn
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

    def test_checksum_mismatch_at_tail_is_hard_fail(self):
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
        with self.assertRaises(PersistenceError):
            list(self.store.read_transactions(after_lsn=0))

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

    def test_partial_write_triggers_rollback(self):
        self.store.append_transaction(_issued("keep"))
        pre = self.store.wal_path.stat().st_size
        before_lsn = self.store.next_lsn
        real_open = Path.open

        def flaky_open(self_path, *args, **kwargs):
            stream = real_open(self_path, *args, **kwargs)
            mode = args[0] if args else kwargs.get("mode", "")
            if self_path == self.store.wal_path and mode and "a" in mode:
                original_write = stream.write

                def boom(data):
                    original_write(data[: max(1, len(data) // 2)])
                    raise OSError("partial write")

                stream.write = boom
            return stream

        with patch.object(Path, "open", flaky_open):
            with self.assertRaises(OSError):
                self.store.append_transaction(_issued("partial"))
        self.assertEqual(self.store.next_lsn, before_lsn)
        self.assertEqual(self.store.wal_path.stat().st_size, pre)

    def test_rollback_fsync_failure_blocks_append(self):
        self.store.append_transaction(_issued("keep"))
        fails = {"n": 0}
        real_fsync = __import__("os").fsync

        def flaky_fsync(fd):
            fails["n"] += 1
            # First fsync: append path fails. Second: rollback fsync fails → blocked.
            if fails["n"] <= 2:
                raise OSError("fsync failed")
            return real_fsync(fd)

        with patch("su2mc_core.persistence.os.fsync", side_effect=flaky_fsync):
            with self.assertRaises(OSError):
                self.store.append_transaction(_issued("fail"))
        self.assertTrue(self.store.append_blocked)
        # D9P-02: next append attempts repair; once the WAL is consistent the latch clears.
        self.store.append_transaction(_issued("after-repair"))
        self.assertFalse(self.store.append_blocked)
        with patch.object(self.store, "repair_wal_tail", side_effect=PersistenceError("still torn")):
            self.store.append_blocked = True
            with self.assertRaises(PersistenceError):
                self.store.append_transaction(_issued("still-blocked"))

    def test_checkpoint_covered_corrupt_record_is_skipped(self):
        """C-02: LSN <= checkpoint must not hard-fail scan/repair."""
        from su2mc_core.persistence import record_checksum

        good = self.store.append_transaction(_issued("a"))
        self.store.checkpoint_lsn = good["lsn"]
        bad = {
            "lsn": good["lsn"],
            "type": "batch_issued",
            "batch_id": "stale",
            "session_id": "s",
            "revision": 1,
            "operations": [],
            "checksum": "deadbeef",
        }
        with self.store.wal_path.open("ab") as stream:
            stream.write((json.dumps(bad) + "\n").encode("utf-8"))
        above = {
            "lsn": good["lsn"] + 1,
            "type": "batch_issued",
            "batch_id": "b",
            "session_id": "s",
            "revision": 1,
            "operations": [],
        }
        above["checksum"] = record_checksum(above)
        with self.store.wal_path.open("ab") as stream:
            stream.write((json.dumps(above) + "\n").encode("utf-8"))
        rows = list(self.store.read_transactions(after_lsn=good["lsn"]))
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["batch_id"], "b")
        self.store.repair_wal_tail()
        self.assertFalse(self.store.append_blocked)

    def test_checkpoint_covered_unparseable_json_is_skipped(self):
        """C-02 residual: mid-file JSON failure with peekable LSN under checkpoint is skipped."""
        from su2mc_core.persistence import record_checksum

        good = self.store.append_transaction(_issued("a"))
        with self.store.wal_path.open("ab") as stream:
            stream.write(f'{{"lsn": {good["lsn"]}, "type": "batch_issued", NOT_JSON\n'.encode("utf-8"))
        above = {
            "lsn": good["lsn"] + 1,
            "type": "batch_issued",
            "batch_id": "b",
            "session_id": "s",
            "revision": 1,
            "operations": [],
        }
        above["checksum"] = record_checksum(above)
        with self.store.wal_path.open("ab") as stream:
            stream.write((json.dumps(above) + "\n").encode("utf-8"))
        rows = list(self.store.read_transactions(after_lsn=good["lsn"]))
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["batch_id"], "b")

    def test_write_snapshot_skips_bak_promote_when_primary_corrupt(self):
        """C-05: corrupt primary must not overwrite a healthy bak."""
        bak = self.state.with_name(self.state.name + ".bak")
        write_snapshot(self.state, {"format": 1, "revision": 1, "checkpoint_lsn": 1})
        write_snapshot(self.state, {"format": 1, "revision": 2, "checkpoint_lsn": 2})
        healthy_bak = bak.read_text("utf-8")
        self.state.write_text("{not-json", encoding="utf-8")
        stats = write_snapshot(self.state, {"format": 1, "revision": 3, "checkpoint_lsn": 3})
        self.assertEqual(stats["backup_bytes"], 0)
        self.assertEqual(bak.read_text("utf-8"), healthy_bak)
        self.assertEqual(load_snapshot(self.state)["revision"], 3)

    def test_write_snapshot_skips_stale_lsn_replace(self):
        """S-2: stale async writer must not replace a newer primary."""
        write_snapshot(self.state, {"format": 1, "revision": 2, "checkpoint_lsn": 2})
        stats = write_snapshot(
            self.state,
            {"format": 1, "revision": 1, "checkpoint_lsn": 1},
            min_replace_lsn=1,
            known_primary_lsn=2,
        )
        self.assertTrue(stats.get("snapshot_skipped"))
        self.assertEqual(load_snapshot(self.state)["revision"], 2)
        # Unique staging names must not leave a fixed .tmp behind.
        self.assertFalse(self.state.with_suffix(self.state.suffix + ".tmp").exists())

    def test_promote_primary_to_bak_uses_known_good_fast_path(self):
        """PERF-02: promote after write_snapshot should not re-parse JSON when SHA is known."""
        write_snapshot(self.state, {"format": 1, "revision": 1, "checkpoint_lsn": 1})
        self.store._cached_primary_lsn = 1
        with patch("su2mc_core.persistence.load_snapshot", side_effect=AssertionError("should use SHA path")):
            stats = self.store.promote_primary_to_bak()
        self.assertGreater(stats["bak_promote_bytes"], 0)
        self.assertLess(stats["bak_promote_validate_ms"], 2_000.0)
        bak = self.state.with_name(self.state.name + ".bak")
        self.assertEqual(load_snapshot(bak)["revision"], 1)

    def test_successful_repair_clears_append_block(self):
        """C-06: repair_wal_tail clears append_blocked after consistency is restored."""
        self.store.append_transaction(_issued("keep"))
        self.store.append_blocked = True
        self.store.repair_wal_tail()
        self.assertFalse(self.store.append_blocked)
        self.store.append_transaction(_issued("again"))

    def test_r10_02_compact_truncates_ghost_before_stale_offset(self):
        """R11-02: ghost must be cut before compact when offset would go stale after rewrite.

        Geometry: large lsn<=retain prefix + small unreconciled ghost. Without pre-compact
        repair, compact keeps only the ghost and leaves offset pointing past the new file
        size — old clear_append_block would unlatch without truncating.
        """
        from su2mc_core.persistence import record_checksum

        def encode(body):
            row = dict(body)
            row["checksum"] = record_checksum({k: v for k, v in row.items() if k != "checksum"})
            return (json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")

        # Durable snapshot floor so compact retain_after == 1.
        self.store.checkpoint({"format": 1, "revision": 1, "checkpoint_lsn": 1},
                              up_to_lsn=0, last_applied_lsn=0)
        write_snapshot(self.state, {"format": 1, "revision": 1, "checkpoint_lsn": 1})
        write_snapshot(self.state, {"format": 1, "revision": 1, "checkpoint_lsn": 1})
        self.store._cached_primary_lsn = 1
        self.store._cached_bak_lsn = 1
        self.store.checkpoint_lsn = 1
        self.store.next_lsn = 2

        dropped = encode({
            "type": "batch_issued",
            "batch_id": "old-prefix",
            "session_id": "s",
            "revision": 1,
            "lsn": 1,
            "operations": [
                {"op": "set", "pos": [i, 80, 0], "block": "minecraft:stone"} for i in range(80)
            ],
        })
        ghost = encode({
            "type": "batch_issued",
            "batch_id": "b-ghost",
            "session_id": "s",
            "revision": 1,
            "lsn": 2,
            "operations": [{"op": "set", "pos": [0, 80, 0], "block": "minecraft:stone"}],
        })
        self.store.wal_path.write_bytes(dropped + ghost)
        self.store.valid_end_offset = len(dropped) + len(ghost)
        self.store.next_lsn = 3
        self.store.append_blocked = True
        self.store._unreconciled_wal_offset = len(dropped)
        self.assertGreater(len(dropped), len(ghost))

        self.store.compact_wal(1)
        raw = self.store.wal_path.read_bytes() if self.store.wal_path.exists() else b""
        self.assertNotIn(b"b-ghost", raw)
        self.assertIsNone(self.store._unreconciled_wal_offset)
        self.assertFalse(self.store.append_blocked)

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

    def test_r7_16_peek_wal_lsn_requires_top_level_key(self):
        """R7-16: nested / trailing 'lsn' substrings must not fake a top-level LSN."""
        self.assertEqual(peek_wal_lsn('{"lsn": 12, "type": "x"'), 12)
        self.assertIsNone(peek_wal_lsn('{"ops":[{"lsn":99}],"type":"x"}'))
        self.assertIsNone(peek_wal_lsn('garbage "lsn": 7 trailing'))

    def test_r8_01_peek_real_batch_issued_and_checkpoint_skip(self):
        """R8-01: real append_transaction lines put lsn after nested ops; peek must work."""
        from su2mc_core.persistence import record_checksum

        ops = [
            {"pos": [i, 80, 0], "op": "set", "block": "minecraft:stone"}
            for i in range(8)
        ]
        good = self.store.append_transaction(_issued("a", ops=ops))
        raw_line = self.store.wal_path.read_text("utf-8").strip().splitlines()[-1]
        self.assertGreater(raw_line.find('"lsn"'), 240)
        self.assertEqual(peek_wal_lsn(raw_line), good["lsn"])

        damaged = raw_line[:-12] + '"checksum":"bad"!!!\n'
        self.assertEqual(peek_wal_lsn(damaged.strip()), good["lsn"])
        with self.store.wal_path.open("ab") as stream:
            stream.write(damaged.encode("utf-8"))
        above = {
            "lsn": good["lsn"] + 1,
            "type": "batch_issued",
            "batch_id": "b",
            "session_id": "s",
            "revision": 1,
            "operations": [],
        }
        above["checksum"] = record_checksum(above)
        with self.store.wal_path.open("ab") as stream:
            stream.write((json.dumps(above) + "\n").encode("utf-8"))
        rows = list(self.store.read_transactions(after_lsn=good["lsn"]))
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["batch_id"], "b")

    def test_dead_wal_type_between_live_does_not_gap(self):
        """R7-01: skipping legacy dead types must still advance expected_lsn."""
        from su2mc_core.persistence import record_checksum

        live1 = self.store.append_transaction(_issued("a"))
        dead = {"lsn": live1["lsn"] + 1, "type": "undo_applied", "undo_id": "legacy"}
        live2 = {
            "lsn": live1["lsn"] + 2,
            "type": "batch_issued",
            "batch_id": "b",
            "session_id": "s",
            "revision": 1,
            "operations": [],
        }
        live2["checksum"] = record_checksum(live2)
        with self.store.wal_path.open("ab") as stream:
            stream.write((json.dumps(dead) + "\n").encode("utf-8"))
            stream.write((json.dumps(live2) + "\n").encode("utf-8"))
        rows = list(self.store.read_transactions(after_lsn=0))
        self.assertEqual([r["batch_id"] for r in rows], ["a", "b"])
        self.store.repair_wal_tail()
        self.assertFalse(self.store.append_blocked)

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

        def fail_write(path, value, preserve_backup=False, **_kwargs):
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
            engine._durable_checkpoint(promote_bak=True)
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
            restored = Engine(state_path=engine.state_path)
            self.assertEqual(restored.inflight["batch_id"], batch["batch_id"])

    def test_periodic_checkpoint_promotes_bak_so_wal_compacts(self):
        """Stale bak_lsn must not pin compact retain floor (0.10.80 WAL storm)."""
        from su2mc_core.engine import Engine
        from su2mc_core import persistence as persist_mod

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=8)
            # Tiny threshold so a few batch/ack pairs trip periodic checkpoint.
            with patch.object(persist_mod, "CHECKPOINT_WAL_BYTES", 800):
                with patch("su2mc_core.engine.CHECKPOINT_WAL_BYTES", 800):
                    for _ in range(12):
                        batch = engine.batch("s", run_deferred_checkpoint=False)
                        if batch.get("type") == "idle":
                            engine.desired = {
                                (i, 80, 0): "minecraft:stone" for i in range(8)
                            }
                            engine.acknowledged.clear()
                            engine.ready = True
                            engine.requeue()
                            batch = engine.batch("s", run_deferred_checkpoint=False)
                        engine.ack({
                            "session_id": "s",
                            "batch_id": batch["batch_id"],
                            "results": ["ok"] * len(batch["operations"]),
                        })
                        engine._periodic_checkpoint_pending = False
                        engine._periodic_checkpoint_scheduled = False
                    wal_before = engine.store.wal_size()
                    self.assertGreaterEqual(wal_before, 800)
                    engine._periodic_checkpoint_pending = True
                    engine._safe_background_checkpoint()
            bak = path.with_name(path.name + ".bak")
            primary_lsn = int(load_snapshot(path)["checkpoint_lsn"])
            bak_lsn = int(load_snapshot(bak)["checkpoint_lsn"])
            self.assertEqual(
                primary_lsn,
                bak_lsn,
                "periodic checkpoint must align bak LSN for compact",
            )
            self.assertEqual(engine.store._cached_bak_lsn, engine.store._cached_primary_lsn)
            wal_after = engine.store.wal_size()
            self.assertLess(
                wal_after,
                800,
                f"WAL should compact under threshold (before={wal_before} after={wal_after})",
            )
            # Next prepare must not immediately re-fire solely due to bloated WAL.
            engine._periodic_checkpoint_pending = True
            job = engine._prepare_periodic_checkpoint_job()
            self.assertIsNone(job)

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
            assert_engine_state_equal(self, engine, restored, "ack-restore")
            self.assertFalse(restored.remaining)

    def test_persist_advances_checkpoint_lsn_after_wal(self):
        from su2mc_core.engine import Engine

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=2)
            batch = engine.batch("s")
            engine.ack({
                "session_id": "s",
                "batch_id": batch["batch_id"],
                "results": ["ok", "ok"],
            })
            applied = engine.last_applied_lsn
            self.assertGreater(applied, 0)
            # Undo after ACK then persist must stamp last_applied so restart skips WAL replay.
            engine.undo({
                "session_id": "s",
                "undo_id": "u1",
                "epoch": engine.revoke_epoch,
                "positions": [[0, 80, 0]],
            })
            self.assertEqual(engine.checkpoint_lsn, engine.last_applied_lsn)
            self.assertEqual(load_snapshot(path)["checkpoint_lsn"], engine.last_applied_lsn)
            restored = Engine(state_path=path)
            assert_engine_state_equal(self, engine, restored, "undo-persist")
            self.assertNotIn((0, 80, 0), restored.acknowledged)
            self.assertIn((0, 80, 0), restored.revoked)

    def test_bak_plus_wal_restore_preserves_bak(self):
        from su2mc_core.engine import Engine

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=2)
            bak = path.with_name("core-state.json.bak")
            bak_before = bak.read_bytes()
            batch = engine.batch("s")
            path.write_text("{not-json", encoding="utf-8")
            recovered = Engine(state_path=path)
            self.assertIsNotNone(recovered.inflight)
            self.assertEqual(recovered.inflight["batch_id"], batch["batch_id"])
            # Healthy bak must not be overwritten by corrupt primary bytes.
            self.assertEqual(bak.read_bytes(), bak_before)
            self.assertEqual(load_snapshot(bak)["format"], 1)

    def test_session_isolation_on_replay(self):
        from su2mc_core.engine import Engine

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=2)
            batch = engine.batch("s")
            engine._durable_checkpoint(promote_bak=True)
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

    def test_revision_mismatch_on_replay_refuses_silent_apply(self):
        from su2mc_core.engine import Conflict, Engine
        from su2mc_core.persistence import record_checksum

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=1)
            desired_before = dict(engine.desired)
            acknowledged_before = dict(engine.acknowledged)
            body = {
                "lsn": engine.last_applied_lsn + 1,
                "type": "batch_issued",
                "batch_id": "bad-rev",
                "session_id": "s",
                "revision": engine.revision + 99,
                "bind_generation": engine.bind_generation,
                "operations": [{"op": "set", "pos": [0, 80, 0], "block": "minecraft:white_concrete"}],
            }
            body["checksum"] = record_checksum(body)
            with engine.store.wal_path.open("ab") as stream:
                stream.write((json.dumps(body) + "\n").encode("utf-8"))
            # Recovery must keep snapshot state, retain files, and block dispatch.
            recovered = Engine(state_path=path)
            inflight_id = (recovered.inflight or {}).get("batch_id")
            self.assertNotEqual(inflight_id, "bad-rev")
            self.assertIsNotNone(recovered.recovery_error)
            self.assertEqual(recovered.desired, desired_before)
            self.assertEqual(recovered.acknowledged, acknowledged_before)
            self.assertTrue(path.exists())
            self.assertTrue(path.with_name("core-state.json.bak").exists())
            self.assertTrue(path.with_name("core-runtime.wal").exists())
            with self.assertRaises(Conflict):
                recovered.batch("s")

    def test_undo_promote_bak_survives_primary_loss(self):
        from su2mc_core.engine import Engine

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=2)
            batch = engine.batch("s")
            engine.ack({
                "session_id": "s",
                "batch_id": batch["batch_id"],
                "results": ["ok", "ok"],
            })
            engine.undo({
                "session_id": "s",
                "undo_id": "u-bak",
                "epoch": engine.revoke_epoch,
                "positions": [[0, 80, 0]],
            })
            self.assertIn((0, 80, 0), engine.revoked)
            self.assertNotIn((0, 80, 0), engine.desired)
            path.write_text("{not-json", encoding="utf-8")
            recovered = Engine(state_path=path)
            self.assertIsNone(recovered.recovery_error)
            self.assertIn((0, 80, 0), recovered.revoked)
            self.assertNotIn((0, 80, 0), recovered.desired)
            self.assertNotIn((0, 80, 0), recovered.acknowledged)
            self.assertIn("u-bak", recovered.processed_undo_ids)

    def test_dual_corrupt_snapshots_refuse_blank_reinit(self):
        from su2mc_core.engine import Conflict, Engine

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            bak = path.with_name("core-state.json.bak")
            wal = path.with_name("core-runtime.wal")
            path.write_text("{not-json", encoding="utf-8")
            bak.write_text("{also-bad", encoding="utf-8")
            wal.write_text("", encoding="utf-8")
            recovered = Engine(state_path=path)
            self.assertIsNotNone(recovered.recovery_error)
            self.assertTrue(path.exists())
            self.assertTrue(bak.exists())
            self.assertTrue(wal.exists())
            self.assertFalse(recovered.ready)
            self.assertIsNone(recovered.binding)
            with self.assertRaises(Conflict):
                recovered.batch("s")

    def test_lsn_cache_survives_restart_and_bak_wal_recovery(self):
        from su2mc_core.engine import Engine

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=6)
            engine._durable_checkpoint(promote_bak=True)
            # Restart must hydrate primary/bak LSN caches from disk (not guess bak = new primary).
            restarted = Engine(state_path=path)
            self.assertEqual(
                restarted.store._cached_primary_lsn,
                restarted.checkpoint_lsn,
            )
            bak = path.with_name("core-state.json.bak")
            self.assertTrue(bak.exists())
            self.assertEqual(
                restarted.store._cached_bak_lsn,
                int(load_snapshot(bak).get("checkpoint_lsn", 0)),
            )
            batch = restarted.batch("s")
            restarted.ack({
                "session_id": "s",
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })
            restarted._durable_checkpoint(promote_bak=True)
            expected = Engine(state_path=path)
            path.write_text("{not-json", encoding="utf-8")
            recovered = Engine(state_path=path)
            self.assertIsNone(recovered.recovery_error)
            assert_engine_state_equal(self, expected, recovered, "lsn-bak-wal")

    def test_corrupt_complete_wal_starts_with_recovery_error(self):
        from su2mc_core.engine import Conflict, Engine
        from su2mc_core.persistence import record_checksum

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=2)
            bad = {
                "lsn": engine.last_applied_lsn + 1,
                "type": "batch_issued",
                "batch_id": "bad-checksum",
                "session_id": "s",
                "revision": engine.revision,
                "bind_generation": engine.bind_generation,
                "operations": [],
            }
            bad["checksum"] = "0" * 64
            with engine.store.wal_path.open("ab") as stream:
                stream.write((json.dumps(bad) + "\n").encode("utf-8"))
            recovered = Engine(state_path=path)
            self.assertIsNotNone(recovered.recovery_error)
            status = recovered.status()
            self.assertEqual(status["recovery_error"], recovered.recovery_error)
            self.assertTrue(path.exists())
            self.assertTrue(path.with_name("core-runtime.wal").exists())
            with self.assertRaises(Conflict):
                recovered.batch("s")

    def test_recovery_bind_archives_wal_and_clears_on_restart(self):
        from su2mc_core.engine import Engine
        from su2mc_core.persistence import record_checksum

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=1)
            body = {
                "lsn": engine.last_applied_lsn + 1,
                "type": "batch_issued",
                "batch_id": "bad-rev",
                "session_id": "s",
                "revision": engine.revision + 99,
                "bind_generation": engine.bind_generation,
                "operations": [{"op": "set", "pos": [0, 80, 0], "block": "minecraft:white_concrete"}],
            }
            body["checksum"] = record_checksum(body)
            wal = path.with_name("core-runtime.wal")
            with wal.open("ab") as stream:
                stream.write((json.dumps(body) + "\n").encode("utf-8"))
            recovered = Engine(state_path=path)
            self.assertIsNotNone(recovered.recovery_error)
            recovered.bind({
                "session_id": "fresh",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
                "owned": [],
            })
            self.assertIsNone(recovered.recovery_error)
            quarantined = list(Path(tmp).glob("core-runtime.wal.quarantine.*"))
            self.assertTrue(quarantined)
            # Quarantined WAL must not poison a subsequent cold start.
            again = Engine(state_path=path)
            self.assertIsNone(again.recovery_error)
            self.assertEqual(again.binding["session_id"], "fresh")

    def test_write_snapshot_does_not_guess_bak_lsn_from_new_primary(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            store = Persistence(path, repair=False)
            store.write_snapshot({"format": 1, "revision": 1, "checkpoint_lsn": 3})
            self.assertEqual(store._cached_primary_lsn, 3)
            # First write has no previous primary cache; bak must stay unknown.
            self.assertIsNone(store._cached_bak_lsn)
            store.write_snapshot({"format": 1, "revision": 2, "checkpoint_lsn": 5})
            self.assertEqual(store._cached_primary_lsn, 5)
            self.assertEqual(store._cached_bak_lsn, 3)

    def test_periodic_checkpoint_without_promote_bak_survives_primary_loss(self):
        from su2mc_core.engine import Engine

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=4)
            bak = path.with_name("core-state.json.bak")
            bak_lsn_before = int(load_snapshot(bak).get("checkpoint_lsn", 0))
            batch = engine.batch("s")
            engine.ack({
                "session_id": "s",
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })
            # Ordinary compact checkpoint must not invent bak LSN == new primary.
            engine._durable_checkpoint(promote_bak=False)
            self.assertEqual(
                int(load_snapshot(bak).get("checkpoint_lsn", 0)),
                bak_lsn_before,
            )
            expected = Engine(state_path=path)
            path.write_text("{not-json", encoding="utf-8")
            recovered = Engine(state_path=path)
            self.assertIsNone(recovered.recovery_error)
            assert_engine_state_equal(self, expected, recovered, "periodic-bak-wal")

    def test_orphan_wal_without_snapshot_sets_recovery_error(self):
        from su2mc_core.engine import Conflict, Engine
        from su2mc_core.persistence import record_checksum

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            wal = path.with_name("core-runtime.wal")
            body = {
                "lsn": 1,
                "type": "batch_issued",
                "batch_id": "orphan",
                "session_id": "s",
                "revision": 0,
                "operations": [],
            }
            body["checksum"] = record_checksum(body)
            wal.write_bytes((json.dumps(body) + "\n").encode("utf-8"))
            recovered = Engine(state_path=path)
            self.assertIsNotNone(recovered.recovery_error)
            self.assertIn("Orphan WAL", recovered.recovery_error)
            with self.assertRaises(Conflict) as ctx:
                recovered.batch("s")
            self.assertEqual(getattr(ctx.exception, "code", None), "RECOVERY_REQUIRED")

    def test_wal_archive_failure_keeps_recovery_error(self):
        from su2mc_core.engine import Conflict, Engine
        from su2mc_core.persistence import record_checksum

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = self._bound_engine(path, n=1)
            body = {
                "lsn": engine.last_applied_lsn + 1,
                "type": "batch_issued",
                "batch_id": "bad-rev",
                "session_id": "s",
                "revision": engine.revision + 7,
                "bind_generation": engine.bind_generation,
                "operations": [],
            }
            body["checksum"] = record_checksum(body)
            with engine.store.wal_path.open("ab") as stream:
                stream.write((json.dumps(body) + "\n").encode("utf-8"))
            recovered = Engine(state_path=path)
            self.assertIsNotNone(recovered.recovery_error)
            prior = recovered.recovery_error
            with patch.object(recovered, "_archive_runtime_file", return_value=None):
                with self.assertRaises(Conflict) as ctx:
                    recovered.bind({
                        "session_id": "fresh",
                        "world_id": "w",
                        "dimension": "minecraft:overworld",
                        "anchor": [0, 80, 0],
                        "owned": [],
                    })
            self.assertEqual(getattr(ctx.exception, "code", None), "RECOVERY_REQUIRED")
            self.assertEqual(recovered.recovery_error, prior)
            self.assertTrue(path.with_name("core-runtime.wal").exists())


if __name__ == "__main__":
    unittest.main()
