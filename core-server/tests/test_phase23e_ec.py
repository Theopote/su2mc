"""Phase 2.3e Wave E-C — Core lifecycle pieces (E19/E20).

Standalone cases (do not subclass EngineTests).
"""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from su2mc_core.engine import IDENTITY, Engine


def cube(size=1):
    return {
        "vertices": [
            [0, 0, 0], [size, 0, 0], [size, size, 0], [0, size, 0],
            [0, 0, size], [size, 0, size], [size, size, size], [0, size, size],
        ],
        "triangles": [
            [0, 2, 1], [0, 3, 2], [4, 5, 6], [4, 6, 7], [0, 1, 5], [0, 5, 4],
            [1, 2, 6], [1, 6, 5], [2, 3, 7], [2, 7, 6], [3, 0, 4], [3, 4, 7],
        ],
    }


def instance(x=0):
    matrix = list(IDENTITY)
    matrix[3] = x
    return {"mesh_id": "cube", "transform": matrix}


class Phase23eEcCoreTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state = Path(self.tmp.name) / "core-state.json"
        self.engine = Engine(state_path=self.state)
        self.binding = {
            "world_id": "world",
            "session_id": "session",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        }
        self.engine.bind(self.binding)
        self.serial = 0

    def tearDown(self):
        self.tmp.cleanup()

    def scene(self, engine=None, session="session", **kwargs):
        engine = engine or self.engine
        self.serial += 1
        data = {
            "session_id": session,
            "request_id": str(self.serial),
            "base_revision": engine.revision,
            "replace": False,
            "meshes": {},
            "instances": {},
            "deleted": [],
            "scale": 1,
            "origin": [0, 0, 0],
            "block": "minecraft:white_concrete",
        }
        data.update(kwargs)
        return data

    def initial(self, engine=None, session="session"):
        engine = engine or self.engine
        engine.scene(self.scene(
            engine=engine,
            session=session,
            meshes={"cube": cube()},
            instances={"a": instance()},
        ))

    def drain(self, engine=None, session="session"):
        engine = engine or self.engine
        all_ops = []
        for _ in range(100):
            batch = engine.batch(session)
            if batch["type"] == "idle":
                return all_ops
            all_ops += batch["operations"]
            engine.ack({
                "session_id": session,
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })
        self.fail("Queue did not converge")

    def test_e19_abnormal_close_preserves_revoked_on_reload(self):
        """E19: mid-session undo + process restart keeps revoked tombstones."""
        self.initial()
        self.drain()
        pos = (0, 80, -1)
        self.engine.undo({
            "session_id": "session",
            "positions": [list(pos)],
            "epoch": self.engine.revoke_epoch,
            "undo_id": "ec-e19-1",
        })
        self.assertIn(pos, self.engine.revoked)
        restored = Engine(state_path=self.state)
        self.assertIn(pos, restored.revoked)
        self.assertEqual(restored.binding["world_id"], "world")
        restored.bind(self.binding)
        restored.scene(self.scene(
            engine=restored,
            meshes={"cube": cube()},
            instances={"a": instance()},
        ))
        ops = self.drain(engine=restored)
        self.assertEqual(ops, [], "E19: reload must not auto-refill revoked")

    def test_e20_rebind_same_target_keeps_revoked(self):
        """E20: rebind same world/dimension/anchor retains revoked; clear_revoked regenerates."""
        self.initial()
        self.drain()
        pos = (0, 80, -1)
        self.engine.undo({
            "session_id": "session",
            "positions": [list(pos)],
            "epoch": self.engine.revoke_epoch,
            "undo_id": "ec-e20-1",
        })
        self.assertIn(pos, self.engine.revoked)
        self.engine.bind({**self.binding, "session_id": "session-2"})
        self.assertIn(pos, self.engine.revoked, "E20: same-target rebind dropped revoked")
        self.engine.scene(self.scene(
            session="session-2",
            meshes={"cube": cube()},
            instances={"a": instance()},
            base_revision=0,
            replace=True,
            clear_revoked=True,
        ))
        ops = self.drain(session="session-2")
        self.assertIn(
            {"pos": [0, 80, -1], "op": "set", "block": "minecraft:white_concrete"},
            ops,
            "E20: clear_revoked after rebind must allow regen",
        )
        self.assertEqual(self.engine.revoked, set())


if __name__ == "__main__":
    unittest.main()
