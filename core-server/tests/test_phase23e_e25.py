"""Phase 2.3e E25 Core twins — continuous revision workflow (not MC serial drains)."""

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


def instance(x=0, z=0):
    matrix = list(IDENTITY)
    matrix[3] = x
    matrix[11] = z
    return {"mesh_id": "cube", "transform": matrix}


class Phase23eE25CoreTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state = Path(self.tmp.name) / "core-state.json"
        self.engine = Engine(state_path=self.state)
        self.engine.bind({
            "world_id": "world",
            "session_id": "session",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.serial = 0

    def tearDown(self):
        self.tmp.cleanup()

    def scene(self, **kwargs):
        self.serial += 1
        data = {
            "session_id": "session",
            "request_id": f"e25-{self.serial}",
            "base_revision": self.engine.revision,
            "replace": False,
            "meshes": {"cube": cube()},
            "instances": {"a": instance()},
            "deleted": [],
            "scale": 1,
            "origin": [0, 0, 0],
            "block": "minecraft:white_concrete",
        }
        data.update(kwargs)
        return data

    def drain(self, session="session", limit=200):
        ops = []
        for _ in range(limit):
            batch = self.engine.batch(session)
            if batch["type"] == "idle":
                return ops
            ops += batch["operations"]
            self.engine.ack({
                "session_id": session,
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })
        self.fail("queue did not converge")

    def test_e25_02_identical_scene_no_extra_batch(self):
        """E25-02: identical scene resubmit must not create new construction work."""
        self.engine.scene(self.scene(replace=True, base_revision=0))
        first = self.drain()
        self.assertTrue(first)
        remaining_before = set(self.engine.remaining)
        desired_before = dict(self.engine.desired)
        idle = self.engine.batch("session")
        self.assertEqual(idle["type"], "idle")
        self.engine.scene(self.scene(
            base_revision=self.engine.revision,
            replace=False,
            meshes={"cube": cube()},
            instances={"a": instance()},
            block="minecraft:white_concrete",
        ))
        # Revision may advance; construction work must not.
        self.assertEqual(dict(self.engine.desired), desired_before)
        self.assertEqual(set(self.engine.remaining), remaining_before)
        idle2 = self.engine.batch("session")
        self.assertEqual(idle2["type"], "idle", "E25-02: identical scene issued a batch")

    def test_e25_06_overlapping_revisions_converge_latest(self):
        """E25-06: new scenes while inflight; latest material is authoritative."""
        self.engine.scene(self.scene(
            replace=True,
            base_revision=0,
            block="minecraft:white_concrete",
            instances={"a": instance(0), "b": instance(2)},
        ))
        batch1 = self.engine.batch("session")
        self.assertEqual(batch1["type"], "batch")
        # Overlap: push orange then blue before ack of first batch.
        self.engine.scene(self.scene(
            block="minecraft:orange_concrete",
            instances={"a": instance(0), "b": instance(2)},
        ))
        self.engine.scene(self.scene(
            block="minecraft:blue_concrete",
            instances={"a": instance(0), "b": instance(2)},
        ))
        # Ack the stale inflight with ok — engine must still requeue for latest desired.
        self.engine.ack({
            "session_id": "session",
            "batch_id": batch1["batch_id"],
            "results": ["ok"] * len(batch1["operations"]),
        })
        ops = self.drain()
        for op in ops:
            if op.get("op") == "set":
                self.assertEqual(op["block"], "minecraft:blue_concrete")
        for pos, block in self.engine.desired.items():
            self.assertEqual(block, "minecraft:blue_concrete", f"desired {pos}")
        self.assertFalse(self.engine.remaining)
        self.assertIsNone(self.engine.inflight)
        self.assertEqual(
            self.engine.acknowledged,
            self.engine.desired,
            "E25-06: acknowledged must match desired after converge",
        )

    def test_e25_07_mid_inflight_newer_revision_without_fake_drain(self):
        """E25-07 Core twin: newer revision while inflight; normal ack-next converges."""
        self.engine.scene(self.scene(
            replace=True,
            base_revision=0,
            block="minecraft:white_concrete",
            instances={str(i): instance(i) for i in range(8)},
        ))
        batch1 = self.engine.batch("session")
        self.assertEqual(batch1["type"], "batch")
        self.assertIsNotNone(self.engine.inflight)
        self.engine.scene(self.scene(
            block="minecraft:orange_concrete",
            instances={str(i): instance(i) for i in range(8)},
        ))
        # Do not clear inflight manually — ack then continue via batch/ack only.
        self.engine.ack({
            "session_id": "session",
            "batch_id": batch1["batch_id"],
            "results": ["ok"] * len(batch1["operations"]),
        })
        ops = self.drain()
        orange_sets = [o for o in ops if o.get("op") == "set"
                       and o.get("block") == "minecraft:orange_concrete"]
        self.assertTrue(orange_sets, "E25-07: expected orange sets after newer revision")
        for pos, block in self.engine.desired.items():
            self.assertEqual(block, "minecraft:orange_concrete", f"desired {pos}")
        self.assertFalse(self.engine.remaining)
        self.assertIsNone(self.engine.inflight)


if __name__ == "__main__":
    unittest.main()
