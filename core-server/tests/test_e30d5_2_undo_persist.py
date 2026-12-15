"""E30-D5.2 D5-R01 / D5-16/19: Undo checkpoint failure → Recovery Required."""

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


class UndoPersistFailureTests(unittest.TestCase):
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
            "instances": {
                "a": {"mesh_id": "cube", "transform": list(IDENTITY)},
            },
            "deleted": [],
        })
        # Drain one batch so position is acknowledged.
        while True:
            batch = self.engine.batch("session")
            if not batch or not batch.get("operations"):
                break
            results = ["ok"] * len(batch["operations"])
            self.engine.ack_next({
                "session_id": "session",
                "batch_id": batch["batch_id"],
                "results": results,
            })

    def tearDown(self):
        self.tmp.cleanup()

    def test_d5_16_snapshot_fail_enters_recovery_keeps_evidence(self):
        pos = (0, 80, -1)
        self.assertIn(pos, self.engine.acknowledged)
        with patch.object(self.engine, "_write_full_snapshot", side_effect=OSError("disk full")):
            with self.assertRaises(Conflict) as raised:
                self.engine.undo({
                    "session_id": "session",
                    "positions": [[0, 80, -1]],
                    "epoch": 0,
                    "undo_id": "u-snap-fail",
                })
        self.assertEqual(raised.exception.code, RECOVERY_REQUIRED)
        self.assertIsNotNone(self.engine.recovery_error)
        self.assertIn("u-snap-fail", self.engine.processed_undo_ids)
        self.assertIn(pos, self.engine.revoked)
        self.assertNotIn(pos, self.engine.acknowledged)
        # Construction blocked until recovery cleared / rebind.
        with self.assertRaises(Conflict) as blocked:
            self.engine.batch("session")
        self.assertEqual(blocked.exception.code, RECOVERY_REQUIRED)

    def test_d5_16_bak_promote_fail_enters_recovery(self):
        real_write = self.engine._write_full_snapshot

        def write_ok(*args, **kwargs):
            return real_write(*args, **kwargs)

        with patch.object(self.engine, "_write_full_snapshot", side_effect=write_ok):
            with patch.object(
                self.engine.store, "promote_primary_to_bak", side_effect=OSError("bak promote fail")
            ):
                with self.assertRaises(Conflict) as raised:
                    self.engine.undo({
                        "session_id": "session",
                        "positions": [[0, 80, -1]],
                        "epoch": 0,
                        "undo_id": "u-bak-fail",
                    })
        self.assertEqual(raised.exception.code, RECOVERY_REQUIRED)
        self.assertIn("u-bak-fail", self.engine.processed_undo_ids)

    def test_d5_19_lost_response_idempotent_retry_clears_recovery(self):
        with patch.object(self.engine, "_durable_checkpoint", side_effect=OSError("disk full")):
            with self.assertRaises(Conflict):
                self.engine.undo({
                    "session_id": "session",
                    "positions": [[0, 80, -1]],
                    "epoch": 0,
                    "undo_id": "u-lost",
                })
        self.assertIsNotNone(self.engine.recovery_error)
        self.assertEqual(self.engine.undo_recovery["undo_id"], "u-lost")
        self.assertFalse(self.engine.ready)
        # Lost HTTP → client retries same undo_id; durable flush must succeed and clear gate.
        status = self.engine.undo({
            "session_id": "session",
            "positions": [[0, 80, -1]],
            "epoch": 0,
            "undo_id": "u-lost",
        })
        self.assertIsNone(self.engine.recovery_error)
        self.assertIsNone(self.engine.undo_recovery)
        self.assertTrue(self.engine.ready)
        self.assertIn("pending", status)
        # D5-R06: construction must be able to continue (or idle with empty desired delta).
        batch = self.engine.batch("session")
        self.assertIn("type", batch)

    def test_d5_r06_other_undo_id_cannot_clear_gate(self):
        with patch.object(self.engine, "_durable_checkpoint", side_effect=OSError("disk full")):
            with self.assertRaises(Conflict):
                self.engine.undo({
                    "session_id": "session",
                    "positions": [[0, 80, -1]],
                    "epoch": 0,
                    "undo_id": "u-fail",
                })
        # Pre-seed a different processed undo without matching undo_recovery.
        self.engine.processed_undo_ids["u-other"] = self.engine._undo_fingerprint(
            {"session_id": "session", "positions": [[1, 80, 0]], "epoch": 0},
            {(1, 80, 0)},
        )
        with self.assertRaises(Conflict) as raised:
            self.engine.undo({
                "session_id": "session",
                "positions": [[1, 80, 0]],
                "epoch": 0,
                "undo_id": "u-other",
            })
        self.assertEqual(raised.exception.code, RECOVERY_REQUIRED)
        self.assertIsNotNone(self.engine.recovery_error)

    def test_d5_19_restart_after_durable_undo(self):
        self.engine.undo({
            "session_id": "session",
            "positions": [[0, 80, -1]],
            "epoch": 0,
            "undo_id": "u-restart",
        })
        restored = Engine(state_path=self.path)
        self.assertIn("u-restart", restored.processed_undo_ids)
        self.assertIn((0, 80, -1), restored.revoked)
        self.assertNotIn((0, 80, -1), restored.acknowledged)

    def test_d5_r13_ready_persisted_after_recovery_reload(self):
        """D5-R13: after undo recovery success, ready must survive Engine reload."""
        with patch.object(self.engine, "_durable_checkpoint", side_effect=OSError("disk full")):
            with self.assertRaises(Conflict):
                self.engine.undo({
                    "session_id": "session",
                    "positions": [[0, 80, -1]],
                    "epoch": 0,
                    "undo_id": "u-r13",
                })
        self.assertFalse(self.engine.ready)
        self.assertEqual(self.engine.undo_recovery["undo_id"], "u-r13")
        self.engine.undo({
            "session_id": "session",
            "positions": [[0, 80, -1]],
            "epoch": 0,
            "undo_id": "u-r13",
        })
        self.assertTrue(self.engine.ready)
        self.assertIsNone(self.engine.recovery_error)
        # No further writes — reload must see durable ready.
        restored = Engine(state_path=self.path)
        self.assertTrue(restored.ready)
        self.assertIsNone(restored.recovery_error)
        self.assertIsNone(restored.undo_recovery)
        self.assertIn((0, 80, -1), restored.revoked)
        self.assertNotIn((0, 80, -1), restored.acknowledged)
        batch = restored.batch("session")
        self.assertIn("type", batch)


if __name__ == "__main__":
    unittest.main()
