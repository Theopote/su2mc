"""0.10.59: recheck-9 P1 follow-ups (R9-01/05, D9P-02, R7-14, R9-03, palette)."""

from __future__ import annotations

import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.engine import Conflict, Engine, RECOVERY_REQUIRED, IDENTITY
from su2mc_core.geometry import voxelize
from su2mc_core.palette import BLOCK_ALLOWLIST, CATALOG
from su2mc_core.payload_uploads import PayloadUploads
from su2mc_core.persistence import Persistence, PersistenceError


def cube():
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


class Recheck9RecoveryTests(unittest.TestCase):
    def test_missing_ready_before_fails_closed(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            path = Path(tmp) / "core-state.json"
            engine = Engine(state_path=path)
            engine.bind({
                "session_id": "session",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            engine.undo_recovery = {"session_id": "session", "undo_id": "u1"}
            engine.recovery_error = "Undo checkpoint failed: simulated"
            engine.ready = False
            engine._clear_undo_recovery_and_restore()
            self.assertFalse(engine.ready)

    def test_append_blocked_clears_after_repair(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            path = Path(tmp) / "core-state.json"
            store = Persistence(path, repair=False)
            store.append_blocked = True
            # Empty/missing WAL repair clears the latch.
            store.repair_wal_tail()
            self.assertFalse(store.append_blocked)
            body = {
                "type": "batch_issued",
                "batch_id": "b1",
                "session_id": "s",
                "revision": 0,
                "bind_generation": 1,
                "operations": [{"op": "set", "pos": [0, 80, 0], "block": "minecraft:stone"}],
            }
            store.append_transaction(body)

    def test_same_session_rebind_demotes_computing_and_clears_last_request(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            path = Path(tmp) / "core-state.json"
            engine = Engine(state_path=path)
            engine.bind({
                "session_id": "session",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            engine.scene_job = {
                "session_id": "session",
                "request_id": "old",
                "state": "computing",
            }
            engine._active_worker_token = "tok"
            engine.last_request = ("old", "fp")
            engine.bind({
                "session_id": "session",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
                "build_min_y": -64,
                "build_max_y": 319,
            })
            self.assertEqual(engine.scene_job["state"], "failed")
            self.assertIn("rebind", (engine.scene_job.get("error") or "").lower())
            self.assertIsNone(engine._active_worker_token)
            self.assertIsNone(engine.last_request)

    def test_undo_part_requires_matching_undo_id_under_recovery(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            path = Path(tmp) / "core-state.json"
            engine = Engine(state_path=path)
            engine.bind({
                "session_id": "session",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            engine.processed_undo_ids["u-keep"] = "fp"
            engine.undo_recovery = {
                "session_id": "session",
                "undo_id": "u-keep",
                "ready_before": True,
            }
            engine.recovery_error = "Undo checkpoint failed: simulated"
            engine.ready = False
            uploads = PayloadUploads(engine)
            with self.assertRaises(Conflict) as ctx:
                uploads.part({
                    "session_id": "session",
                    "request_id": "r1",
                    "kind": "undo",
                    "index": 0,
                    "text": "{}",
                    "undo_id": "u-other",
                })
            self.assertEqual(ctx.exception.code, RECOVERY_REQUIRED)
            # Matching undo_id is allowed through the recovery gate.
            reply = uploads.part({
                "session_id": "session",
                "request_id": "r2",
                "kind": "undo",
                "index": 0,
                "text": "{}",
                "undo_id": "u-keep",
            })
            self.assertEqual(reply["received"], 0)


class Recheck9VoxelAndPaletteTests(unittest.TestCase):
    def test_voxelize_honors_cancel_before_inner_loops(self):
        cancel = threading.Event()
        cancel.set()
        mesh = {
            "vertices": [[0, 0, 0], [100, 0, 0], [0, 100, 0]],
            "triangles": [[0, 1, 2]],
        }
        with self.assertRaises(ValueError) as ctx:
            voxelize(
                mesh,
                [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1],
                1,
                [0, 0, 0],
                [0, 80, 0],
                cancel=cancel,
            )
        self.assertIn("cancelled", str(ctx.exception).lower())

    def test_dynamic_blocks_excluded_from_allowlist(self):
        for block in (
            "minecraft:frosted_ice",
            "minecraft:suspicious_sand",
            "minecraft:suspicious_gravel",
        ):
            self.assertNotIn(block, BLOCK_ALLOWLIST)
        self.assertTrue(CATALOG["minecraft:frosted_ice"]["random_ticks"])
        self.assertTrue(CATALOG["minecraft:suspicious_sand"]["falling"])
        self.assertTrue(CATALOG["minecraft:suspicious_gravel"]["falling"])
        self.assertEqual(len(BLOCK_ALLOWLIST), 305)


if __name__ == "__main__":
    unittest.main()
