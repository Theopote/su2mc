"""0.10.57: segmented undo recovery crash boundary + ready_before semantics."""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.engine import Conflict, Engine, RECOVERY_REQUIRED, IDENTITY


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


class UndoRecoveryBoundaryTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.engine = Engine(state_path=self.path)
        self.engine.bind({
            "session_id": "session",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.engine.scene({
            "session_id": "session",
            "request_id": "s1",
            "base_revision": 0,
            "replace": True,
            "scale": 1,
            "origin": [0, 0, 0],
            "block": "minecraft:white_concrete",
            "meshes": {"cube": cube()},
            "instances": {"a": {"mesh_id": "cube", "transform": list(IDENTITY)}},
            "deleted": [],
        })
        while True:
            batch = self.engine.batch("session")
            if not batch or not batch.get("operations"):
                break
            self.engine.ack_next({
                "session_id": "session",
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })

    def tearDown(self):
        self.tmp.cleanup()

    def _undo(self, undo_id="u1"):
        return self.engine.undo({
            "session_id": "session",
            "positions": [[0, 80, -1]],
            "epoch": 0,
            "undo_id": undo_id,
        })

    def test_crash_after_first_recovery_checkpoint_reloads_gate(self):
        """First durable on idempotent retry, then crash before restore — reload keeps undo_recovery."""
        with patch.object(self.engine, "_durable_checkpoint", side_effect=OSError("disk full")):
            with self.assertRaises(Conflict):
                self._undo("u-mid")
        self.assertTrue(self.engine.ready is False)
        self.assertEqual(self.engine.undo_recovery["undo_id"], "u-mid")

        real = self.engine._durable_checkpoint

        def once_then_crash(**kwargs):
            real(**kwargs)
            raise SystemExit("simulated crash after first durable")

        with patch.object(self.engine, "_durable_checkpoint", side_effect=once_then_crash):
            with self.assertRaises(SystemExit):
                self._undo("u-mid")

        restored = Engine(state_path=self.path)
        self.assertIsNotNone(restored.recovery_error)
        self.assertEqual(restored.undo_recovery["undo_id"], "u-mid")
        self.assertFalse(restored.ready)
        self.assertIn("u-mid", restored.processed_undo_ids)
        # Same identity completes restore after reload.
        restored.undo({
            "session_id": "session",
            "positions": [[0, 80, -1]],
            "epoch": 0,
            "undo_id": "u-mid",
        })
        self.assertIsNone(restored.recovery_error)
        self.assertIsNone(restored.undo_recovery)
        self.assertTrue(restored.ready)

    def test_second_checkpoint_failure_keeps_undo_recovery(self):
        with patch.object(self.engine, "_durable_checkpoint", side_effect=OSError("disk full")):
            with self.assertRaises(Conflict):
                self._undo("u-2nd")
        calls = {"n": 0}
        real = self.engine._durable_checkpoint

        def first_ok_second_fail(**kwargs):
            calls["n"] += 1
            if calls["n"] == 1:
                return real(**kwargs)
            raise OSError("second durable failed")

        with patch.object(self.engine, "_durable_checkpoint", side_effect=first_ok_second_fail):
            with self.assertRaises(Conflict) as raised:
                self._undo("u-2nd")
        self.assertEqual(raised.exception.code, RECOVERY_REQUIRED)
        self.assertEqual(self.engine.undo_recovery["undo_id"], "u-2nd")
        self.assertFalse(self.engine.ready)

    def test_ready_before_false_not_invented(self):
        self.engine.ready = False
        with patch.object(self.engine, "_durable_checkpoint", side_effect=OSError("disk full")):
            with self.assertRaises(Conflict):
                self._undo("u-ready")
        self.assertEqual(self.engine.undo_recovery.get("ready_before"), False)
        self._undo("u-ready")
        self.assertIsNone(self.engine.recovery_error)
        self.assertFalse(self.engine.ready)

    def test_ordinary_recovery_clears_undo_recovery_grant(self):
        with patch.object(self.engine, "_durable_checkpoint", side_effect=OSError("disk full")):
            with self.assertRaises(Conflict):
                self._undo("u-ord")
        self.assertIsNotNone(self.engine.undo_recovery)
        self.engine._enter_recovery_failure("WAL mismatch unrelated")
        self.assertIsNone(self.engine.undo_recovery)
        self.assertIsNotNone(self.engine.recovery_error)
        with self.assertRaises(Conflict) as raised:
            self._undo("u-ord")
        self.assertEqual(raised.exception.code, RECOVERY_REQUIRED)


if __name__ == "__main__":
    unittest.main()
