"""Recheck-10 regression tests: R10-01, R7-14, R10-02, R10-05."""

from __future__ import annotations

import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.engine import Conflict, Engine
from su2mc_core.geometry import voxelize
from su2mc_core.persistence import Persistence, record_checksum, write_snapshot
from su2mc_core.uploads import SCENE_UPLOAD_RESTARTED, SceneUploads


def _plant_unreconciled_ghost(store: Persistence, batch_id: str, *, session_id: str = "s1",
                              bind_generation: int = 1) -> bytes:
    """Write a complete WAL line that was never applied and latch append_blocked.

    Mirrors append_transaction after a successful write when rollback truncate also fails:
    bytes remain on disk, next_lsn is not advanced, offset points at pre-append length.
    """
    pre_len = store.wal_path.stat().st_size if store.wal_path.exists() else 0
    body = {
        "type": "batch_issued",
        "batch_id": batch_id,
        "session_id": session_id,
        "revision": 0,
        "bind_generation": bind_generation,
        "lsn": store.next_lsn,
        "operations": [{"op": "set", "pos": [0, 80, 0], "block": "minecraft:stone"}],
    }
    body["checksum"] = record_checksum({k: v for k, v in body.items() if k != "checksum"})
    raw = (json.dumps(body, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")
    store.wal_path.parent.mkdir(parents=True, exist_ok=True)
    with store.wal_path.open("ab") as stream:
        stream.write(raw)
        stream.flush()
        os.fsync(stream.fileno())
    store.append_blocked = True
    store._unreconciled_wal_offset = pre_len
    return raw


def _cube():
    return {
        "vertices": [
            [0, 0, 0], [1, 0, 0], [1, 1, 0], [0, 1, 0],
            [0, 0, 1], [1, 0, 1], [1, 1, 1], [0, 1, 1],
        ],
        "triangles": [
            [0, 2, 1], [0, 3, 2], [4, 5, 6], [4, 6, 7], [0, 1, 5], [0, 5, 4],
            [1, 2, 6], [1, 6, 5], [2, 3, 7], [2, 7, 6], [3, 0, 4], [3, 4, 7],
        ],
    }


class Recheck10Tests(unittest.TestCase):
    def test_r10_01_dual_corrupt_startup_preserves_forensic_files(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            primary = Path(tmp) / "core-state.json"
            bak = Path(tmp) / "core-state.json.bak"
            wal = Path(tmp) / "core-runtime.wal"
            primary.write_text("{corrupt-primary", encoding="utf-8")
            bak.write_text("{corrupt-bak", encoding="utf-8")
            wal.write_text('{"lsn":1,"type":"batch_issued"}\n', encoding="utf-8")

            engine = Engine(state_path=primary)
            self.assertIsNotNone(engine.recovery_error)
            self.assertFalse(engine.ready)
            # R10-01: bootstrap failure must NOT overwrite primary/bak or compact WAL.
            self.assertEqual(primary.read_text(encoding="utf-8"), "{corrupt-primary")
            self.assertEqual(bak.read_text(encoding="utf-8"), "{corrupt-bak")
            self.assertEqual(wal.read_text(encoding="utf-8"), '{"lsn":1,"type":"batch_issued"}\n')

    def test_d14_04_dual_corrupt_caps_forensic_copies(self):
        """D14-04: repeated dual-corrupt boots must not accumulate unbounded .corrupt-* files."""
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            primary = Path(tmp) / "core-state.json"
            bak = Path(tmp) / "core-state.json.bak"
            primary.write_text("{corrupt-primary", encoding="utf-8")
            bak.write_text("{corrupt-bak", encoding="utf-8")
            for _ in range(Engine.MAX_CORRUPT_SNAPSHOT_COPIES + 3):
                engine = Engine(state_path=primary)
                self.assertIsNotNone(engine.recovery_error)
            copies = list(Path(tmp).glob("core-state.json.corrupt-*"))
            self.assertLessEqual(len(copies), Engine.MAX_CORRUPT_SNAPSHOT_COPIES)
            # Forensic primary/bak still intact.
            self.assertEqual(primary.read_text(encoding="utf-8"), "{corrupt-primary")
            self.assertEqual(bak.read_text(encoding="utf-8"), "{corrupt-bak")

    def test_r10_01_orphan_wal_startup_does_not_write_snapshot(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            primary = Path(tmp) / "core-state.json"
            bak = Path(tmp) / "core-state.json.bak"
            wal = Path(tmp) / "core-runtime.wal"
            store = Persistence(primary, repair=False)
            store.append_transaction({
                "type": "batch_issued",
                "batch_id": "b1",
                "session_id": "s",
                "revision": 0,
                "bind_generation": 1,
                "operations": [{"op": "set", "pos": [0, 80, 0], "block": "minecraft:stone"}],
            })
            wal_before = wal.read_bytes()

            engine = Engine(state_path=primary)
            self.assertIsNotNone(engine.recovery_error)
            self.assertFalse(primary.exists())
            self.assertFalse(bak.exists())
            self.assertEqual(wal.read_bytes(), wal_before)

    def test_r7_14_complete_rebind_rejects_old_commit_replay(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            path = Path(tmp) / "core-state.json"
            engine = Engine(state_path=path)
            uploads = SceneUploads(engine)
            try:
                engine.bind({
                    "session_id": "s1",
                    "world_id": "w",
                    "dimension": "minecraft:overworld",
                    "anchor": [0, 80, 0],
                })
                payload = json.dumps({
                    "session_id": "s1",
                    "request_id": "req-1",
                    "base_revision": 0,
                    "scale": 1,
                    "origin": [0, 0, 0],
                    "block": "minecraft:stone",
                    "meshes": {"m": _cube()},
                    "instances": {
                        "i": {
                            "mesh_id": "m",
                            "transform": [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1],
                        }
                    },
                })
                uploads.part({"session_id": "s1", "request_id": "req-1", "index": 0, "text": payload})
                uploads.commit({"session_id": "s1", "request_id": "req-1", "parts": 1})
                # Wait for compute worker to finish.
                import time
                deadline = time.monotonic() + 10
                while time.monotonic() < deadline:
                    if engine.scene_job and engine.scene_job.get("state") == "complete":
                        break
                    time.sleep(0.02)
                self.assertEqual(engine.scene_job["state"], "complete")

                # Same-session rebind bumps bind_generation.
                engine.bind({
                    "session_id": "s1",
                    "world_id": "w",
                    "dimension": "minecraft:overworld",
                    "anchor": [0, 80, 0],
                    "build_min_y": -64,
                    "build_max_y": 319,
                })

                # Replaying old commit must be rejected as superseded, not replayed as current.
                with self.assertRaises(Conflict) as ctx:
                    uploads.commit({"session_id": "s1", "request_id": "req-1", "parts": 1})
                self.assertEqual(ctx.exception.code, SCENE_UPLOAD_RESTARTED)
            finally:
                uploads.close()

    def test_r10_02_unreconciled_failed_append_truncated_before_next_append(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            primary = Path(tmp) / "core-state.json"
            engine = Engine(state_path=primary)
            engine.bind({
                "session_id": "s1",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            store = engine.store
            ghost = _plant_unreconciled_ghost(
                store, "b-ghost", bind_generation=engine.bind_generation
            )
            self.assertTrue(store.append_blocked)
            self.assertIsNotNone(store._unreconciled_wal_offset)
            self.assertGreater(store.wal_path.stat().st_size, store._unreconciled_wal_offset)
            self.assertIn(b"b-ghost", store.wal_path.read_bytes())
            self.assertEqual(store.wal_path.read_bytes()[-len(ghost):], ghost)

            # Once disk recovers, next append must truncate the unapplied ghost record first.
            rec2 = {
                "type": "batch_issued",
                "batch_id": "b-real",
                "session_id": "s1",
                "revision": 0,
                "bind_generation": engine.bind_generation,
                "operations": [{"op": "set", "pos": [1, 80, 0], "block": "minecraft:stone"}],
            }
            store.append_transaction(rec2)
            self.assertFalse(store.append_blocked)
            self.assertIsNone(store._unreconciled_wal_offset)
            self.assertNotIn(b"b-ghost", store.wal_path.read_bytes())
            self.assertIn(b"b-real", store.wal_path.read_bytes())

            # Restart replay must see ONLY b-real, not b-ghost followed by b-real.
            restarted = Engine(state_path=primary)
            self.assertIsNone(restarted.recovery_error)
            self.assertIsNotNone(restarted.inflight)
            self.assertEqual(restarted.inflight["batch_id"], "b-real")

    def test_r10_02_checkpoint_truncates_ghost_before_compact_clear(self):
        """Ghost → durable checkpoint (compact + clear_append_block) → append → restart."""
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            primary = Path(tmp) / "core-state.json"
            engine = Engine(state_path=primary)
            engine.bind({
                "session_id": "s1",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            # Baseline snapshot + bak so compact has a retain floor and promote path is warm.
            # Stale-offset discriminating geometry lives in
            # test_r10_02_compact_drops_ghost_when_offset_would_go_stale.
            engine._durable_checkpoint(promote_bak=True)
            store = engine.store
            _plant_unreconciled_ghost(
                store, "b-ghost", bind_generation=engine.bind_generation
            )
            self.assertTrue(store.append_blocked)
            self.assertIn(b"b-ghost", store.wal_path.read_bytes())

            engine._durable_checkpoint(promote_bak=True)
            self.assertFalse(store.append_blocked)
            self.assertIsNone(store._unreconciled_wal_offset)
            self.assertNotIn(b"b-ghost", store.wal_path.read_bytes())

            store.append_transaction({
                "type": "batch_issued",
                "batch_id": "b-real",
                "session_id": "s1",
                "revision": 0,
                "bind_generation": engine.bind_generation,
                "operations": [{"op": "set", "pos": [1, 80, 0], "block": "minecraft:stone"}],
            })
            restarted = Engine(state_path=primary)
            self.assertIsNone(restarted.recovery_error)
            self.assertIsNotNone(restarted.inflight)
            self.assertEqual(restarted.inflight["batch_id"], "b-real")

    def test_r10_02_compact_drops_ghost_when_offset_would_go_stale(self):
        """R11-02: retain-floor compact must not keep a ghost under a stale large offset.

        Geometry that made the prior checkpoint test non-discriminating: after compact the
        rewritten WAL is smaller than the pre-compact unreconciled offset (size ≤ offset),
        so legacy clear_append_block would unlatch without truncating and leave the ghost.
        """
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            primary = Path(tmp) / "core-state.json"
            write_snapshot(primary, {"format": 1, "revision": 0, "checkpoint_lsn": 1})
            write_snapshot(
                primary,
                {"format": 1, "revision": 0, "checkpoint_lsn": 1},
            )  # creates bak
            store = Persistence(primary, repair=False)
            store.checkpoint_lsn = 1
            store.next_lsn = 2
            store._cached_primary_lsn = 1
            store._cached_bak_lsn = 1
            # Large applied prefix (lsn=1, ≤ retain) that compact will drop.
            applied = {
                "type": "batch_issued",
                "batch_id": "b-applied",
                "session_id": "s1",
                "revision": 0,
                "bind_generation": 1,
                "lsn": 1,
                "operations": [
                    {"op": "set", "pos": [i, 80, 0], "block": "minecraft:stone"}
                    for i in range(40)
                ],
            }
            applied["checksum"] = record_checksum(
                {k: v for k, v in applied.items() if k != "checksum"}
            )
            applied_line = (
                json.dumps(applied, ensure_ascii=False, separators=(",", ":")) + "\n"
            ).encode("utf-8")
            store.wal_path.write_bytes(applied_line)
            store.valid_end_offset = len(applied_line)
            store.next_lsn = 2
            # Legitimate post-retain row that must survive compact (R10-02 / R11-02).
            keep = {
                "type": "batch_issued",
                "batch_id": "b-keep",
                "session_id": "s1",
                "revision": 0,
                "bind_generation": 1,
                "lsn": 2,
                "operations": [
                    {"op": "set", "pos": [0, 81, 0], "block": "minecraft:stone"}
                ],
            }
            keep["checksum"] = record_checksum(
                {k: v for k, v in keep.items() if k != "checksum"}
            )
            keep_line = (
                json.dumps(keep, ensure_ascii=False, separators=(",", ":")) + "\n"
            ).encode("utf-8")
            with store.wal_path.open("ab") as stream:
                stream.write(keep_line)
            store.valid_end_offset = len(applied_line) + len(keep_line)
            store.next_lsn = 3
            ghost = _plant_unreconciled_ghost(store, "b-ghost", bind_generation=1)
            stale_offset = store._unreconciled_wal_offset
            self.assertGreater(stale_offset, 0)
            self.assertGreater(store.wal_path.stat().st_size, stale_offset)

            store.compact_wal(1)
            # Pre-compact repair must drop the ghost; applied prefix is also dropped by retain.
            wal = store.wal_path.read_bytes() if store.wal_path.exists() else b""
            self.assertNotIn(b"b-ghost", wal)
            self.assertNotIn(b"b-applied", wal)
            self.assertIn(b"b-keep", wal)
            self.assertIsNone(store._unreconciled_wal_offset)
            self.assertFalse(store.append_blocked)
            # Guard: rewritten size must be well below the old offset (stale geometry).
            self.assertLessEqual(len(wal), stale_offset)
            self.assertNotEqual(ghost, wal)

    def test_r10_05_voxelize_does_not_double_count_budget_on_flat_mesh(self):
        # 10x10 flat square (2 triangles) -> ~100 cells; budget should not be double-counted.
        mesh = {
            "vertices": [[0, 0, 0], [10, 0, 0], [10, 10, 0], [0, 10, 0]],
            "triangles": [[0, 1, 2], [0, 2, 3]],
        }
        budget = [250]
        cells = voxelize(
            mesh,
            [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1],
            1,
            [0, 0, 0],
            [0, 80, 0],
            budget=budget,
        )
        self.assertGreaterEqual(len(cells), 100)
        # Used budget is ~2 (triangles) + ~200 (z probes), well under 250 (old double-count used ~400+).
        self.assertGreaterEqual(budget[0], 0)


if __name__ == "__main__":
    unittest.main()
