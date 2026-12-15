"""0.10.58: preserve ready_before across consecutive undo failures; rebind CP failure gate."""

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


class ReadyBeforePreserveTests(unittest.TestCase):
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

    def _undo(self, undo_id: str, positions=None):
        return self.engine.undo({
            "session_id": "session",
            "positions": positions or [[9, 90, 9]],
            "epoch": 0,
            "undo_id": undo_id,
        })

    def _fail_checkpoint(self, undo_id: str, times: int = 3) -> None:
        for _ in range(times):
            with patch.object(self.engine, "_durable_checkpoint", side_effect=OSError("disk full")):
                with self.assertRaises(Conflict) as ctx:
                    self._undo(undo_id)
            self.assertEqual(ctx.exception.code, RECOVERY_REQUIRED)

    def test_triple_fail_preserves_ready_before_true_then_recovers_dispatch(self):
        self.assertTrue(self.engine.ready)
        undo_id = "u-triple-true"
        self._fail_checkpoint(undo_id, times=3)
        self.assertFalse(self.engine.ready)
        self.assertEqual(self.engine.undo_recovery["ready_before"], True)
        self.assertEqual(self.engine.undo_recovery["undo_id"], undo_id)

        self._undo(undo_id)
        self.assertTrue(self.engine.ready)
        self.assertIsNone(self.engine.undo_recovery)
        self.assertIsNone(self.engine.recovery_error)

        self.engine.scene({
            "session_id": "session",
            "request_id": "s2",
            "base_revision": self.engine.revision,
            "replace": False,
            "scale": 1,
            "origin": [2, 0, 0],
            "block": "minecraft:white_concrete",
            "meshes": {"cube": cube()},
            "instances": {"b": {"mesh_id": "cube", "transform": list(IDENTITY)}},
            "deleted": [],
        })
        batch = self.engine.batch("session")
        self.assertTrue(batch.get("operations"), "remaining construction must dispatch after recovery")

    def test_triple_fail_preserves_ready_before_false(self):
        self.engine.ready = False
        self.engine.recovery_error = None
        self.engine.undo_recovery = None
        undo_id = "u-triple-false"
        self._fail_checkpoint(undo_id, times=3)
        self.assertEqual(self.engine.undo_recovery["ready_before"], False)

        self._undo(undo_id)
        self.assertFalse(self.engine.ready)
        self.assertIsNone(self.engine.undo_recovery)

    def test_ready_before_survives_core_restart(self):
        """R9-01: first undo durable failure still flushes the recovery gate."""
        undo_id = "u-restart"
        real = self.engine._durable_checkpoint
        calls = {"n": 0}

        def fail_undo_flush_allow_gate(**kwargs):
            calls["n"] += 1
            # Undo's own checkpoint fails; enter_recovery_failure best-effort flush succeeds.
            if calls["n"] == 1:
                raise OSError("disk full")
            return real(**kwargs)

        with patch.object(self.engine, "_durable_checkpoint", side_effect=fail_undo_flush_allow_gate):
            with self.assertRaises(Conflict) as ctx:
                self._undo(undo_id)
        self.assertEqual(ctx.exception.code, RECOVERY_REQUIRED)
        self.assertEqual(self.engine.undo_recovery["ready_before"], True)
        self.assertGreaterEqual(calls["n"], 2)

        again = Engine(state_path=self.path)
        self.assertIsNotNone(again.recovery_error)
        self.assertEqual(again.undo_recovery["ready_before"], True)
        self.assertEqual(again.undo_recovery["undo_id"], undo_id)
        again.undo({
            "session_id": "session",
            "positions": [[9, 90, 9]],
            "epoch": 0,
            "undo_id": undo_id,
        })
        self.assertTrue(again.ready)
        self.assertIsNone(again.undo_recovery)


class RebindCheckpointFailureTests(unittest.TestCase):
    def test_reset_checkpoint_failure_reenters_recovery_without_undo_grant(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            path = Path(tmp) / "core-state.json"
            engine = Engine(state_path=path)
            engine.bind({
                "session_id": "session",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            engine.scene({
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
                batch = engine.batch("session")
                if not batch or not batch.get("operations"):
                    break
                engine.ack_next({
                    "session_id": "session",
                    "batch_id": batch["batch_id"],
                    "results": ["ok"] * len(batch["operations"]),
                })

            with patch.object(engine, "_durable_checkpoint", side_effect=OSError("disk full")):
                with self.assertRaises(Conflict) as ctx:
                    engine.undo({
                        "session_id": "session",
                        "positions": [[9, 90, 9]],
                        "epoch": 0,
                        "undo_id": "u-rebind",
                    })
            self.assertEqual(ctx.exception.code, RECOVERY_REQUIRED)
            self.assertIsNotNone(engine.undo_recovery)

            # Rebind clears undo grant then durable checkpoint fails → Recovery Required, no undo grant.
            with patch.object(engine, "_durable_checkpoint", side_effect=OSError("disk full again")):
                with self.assertRaises(Conflict) as ctx2:
                    engine.bind({
                        "session_id": "fresh",
                        "world_id": "w",
                        "dimension": "minecraft:overworld",
                        "anchor": [0, 80, 0],
                    })
            self.assertEqual(ctx2.exception.code, RECOVERY_REQUIRED)
            self.assertIsNotNone(engine.recovery_error)
            self.assertIsNone(engine.undo_recovery)
            self.assertFalse(engine.ready)
            with self.assertRaises(Conflict) as batch_ctx:
                engine.batch("fresh")
            self.assertEqual(batch_ctx.exception.code, RECOVERY_REQUIRED)

            # Storage recovers; explicit rebind clears gate and allows dispatch.
            engine.bind({
                "session_id": "fresh2",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            self.assertIsNone(engine.recovery_error)
            self.assertIsNone(engine.undo_recovery)
            engine.scene({
                "session_id": "fresh2",
                "request_id": "s-after",
                "base_revision": engine.revision,
                "replace": True,
                "scale": 1,
                "origin": [0, 0, 0],
                "block": "minecraft:white_concrete",
                "meshes": {"cube": cube()},
                "instances": {"a": {"mesh_id": "cube", "transform": list(IDENTITY)}},
                "deleted": [],
            })
            batch = engine.batch("fresh2")
            self.assertTrue(batch.get("operations"), "construction must dispatch after recovery rebind")


if __name__ == "__main__":
    unittest.main()
