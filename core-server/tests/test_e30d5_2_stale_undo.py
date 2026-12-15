"""E30-D5.2 D5-R04 / D5-17: stale-epoch undo clears orphan ack without clobbering new SET."""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from su2mc_core.engine import Engine, IDENTITY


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


class StaleUndoOwnershipTests(unittest.TestCase):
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

    def tearDown(self):
        self.tmp.cleanup()

    def _scene(self, request_id, block="minecraft:white_concrete", base=0, clear_revoked=False):
        self.engine.scene({
            "session_id": "session",
            "request_id": request_id,
            "base_revision": base,
            "replace": True,
            "clear_revoked": clear_revoked,
            "scale": 1,
            "origin": [0, 0, 0],
            "block": block,
            "meshes": {"cube": cube()},
            "instances": {
                "a": {"mesh_id": "cube", "transform": list(IDENTITY)},
            },
            "deleted": [],
        })

    def _drain_all(self):
        ops = []
        while True:
            batch = self.engine.batch("session")
            if not batch or not batch.get("operations"):
                break
            ops.extend(batch["operations"])
            self.engine.ack_next({
                "session_id": "session",
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })
        return ops

    def test_d5_17_orphan_stale_undo_clears_ack(self):
        """Orphan: ack without desired; late stale-epoch undo must clear ack."""
        self._scene("s1")
        self._drain_all()
        pos = (0, 80, -1)
        self.assertEqual(self.engine.acknowledged.get(pos), "minecraft:white_concrete")
        # Simulate non-destructive model move: drop desired, keep orphan ack, bump epoch.
        self.engine.desired.pop(pos, None)
        self.engine.scene_target.pop(pos, None)
        self.engine.desired_units.pop(pos, None)
        self.engine.scene_target_units.pop(pos, None)
        self.engine.revoke_epoch = max(int(self.engine.revoke_epoch), 0) + 1
        self.assertNotIn(pos, self.engine.desired)
        self.assertIn(pos, self.engine.acknowledged)
        self.engine.undo({
            "session_id": "session",
            "positions": [[0, 80, -1]],
            "epoch": 0,
            "undo_id": "orphan-late",
        })
        self.assertNotIn(pos, self.engine.acknowledged)
        self.assertNotIn(pos, self.engine.revoked)

    def test_d5_17_stale_undo_preserves_desired_clears_ack(self):
        """D5-R14: late stale-epoch undo keeps desired, clears ack for redispath.

        Material equality does not prove a post-undo SET. MC UndoOutstanding
        isolates apply; Core must not stay converged while the world may be air.
        """
        self._scene("s1")
        self._drain_all()
        pos = (0, 80, -1)
        rev = self.engine.revision
        self._scene("s2", block="minecraft:orange_concrete", base=rev, clear_revoked=True)
        self._drain_all()
        self.assertEqual(self.engine.desired.get(pos), "minecraft:orange_concrete")
        self.assertEqual(self.engine.acknowledged.get(pos), "minecraft:orange_concrete")
        self.engine.undo({
            "session_id": "session",
            "positions": [[0, 80, -1]],
            "epoch": 0,
            "undo_id": "late-new-set",
        })
        self.assertEqual(self.engine.desired.get(pos), "minecraft:orange_concrete")
        self.assertNotIn(pos, self.engine.acknowledged)
        self.assertNotIn(pos, self.engine.revoked)
        ops = self._drain_all()
        self.assertTrue(any(
            op.get("op") == "set" and op.get("block") == "minecraft:orange_concrete"
            for op in ops
        ))
        self.assertEqual(self.engine.acknowledged.get(pos), "minecraft:orange_concrete")

    def test_d5_17_restart_after_orphan_clear(self):
        self._scene("s1")
        self._drain_all()
        pos = (0, 80, -1)
        self.engine.desired.pop(pos, None)
        self.engine.scene_target.pop(pos, None)
        self.engine.desired_units.pop(pos, None)
        self.engine.scene_target_units.pop(pos, None)
        self.engine.revoke_epoch += 1
        self.assertIn(pos, self.engine.acknowledged)
        self.engine.undo({
            "session_id": "session",
            "positions": [[0, 80, -1]],
            "epoch": 0,
            "undo_id": "orphan-restart",
        })
        restored = Engine(state_path=self.path)
        self.assertNotIn(pos, restored.acknowledged)


if __name__ == "__main__":
    unittest.main()
