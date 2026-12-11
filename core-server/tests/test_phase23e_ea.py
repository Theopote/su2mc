"""Phase 2.3e Wave E-A — Core-side acceptance for E04–E08.

Standalone cases (do not subclass EngineTests — that would re-run the whole suite).
Do not confuse with Phase 2.3c.3 WAL checkpoint E01–E09.
"""

from __future__ import annotations

import unittest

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


class Phase23eEaCoreTests(unittest.TestCase):
    def setUp(self):
        self.engine = Engine()
        self.binding = {
            "world_id": "world",
            "session_id": "session",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        }
        self.engine.bind(self.binding)
        self.serial = 0

    def scene(self, **kwargs):
        self.serial += 1
        data = {
            "session_id": "session",
            "request_id": str(self.serial),
            "base_revision": self.engine.revision,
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

    def initial(self, **kwargs):
        data = self.scene(meshes={"cube": cube()}, instances={"a": instance()}, **kwargs)
        self.engine.scene(data)
        return data

    def drain(self):
        all_ops = []
        for _ in range(100):
            batch = self.engine.batch("session")
            if batch["type"] == "idle":
                return all_ops
            all_ops += batch["operations"]
            self.engine.ack({
                "session_id": "session",
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })
        self.fail("Queue did not converge")

    def test_e04_no_change_resync_is_idle(self):
        self.initial()
        self.drain()
        before = dict(self.engine.metrics)
        self.engine.scene(self.scene())
        ops = self.drain()
        self.assertEqual(ops, [], "E04: no-change scene must not emit batch ops")
        self.assertEqual(
            self.engine.metrics["recomputed_instances"],
            before["recomputed_instances"],
            "E04: no-change must not recompute instances",
        )

    def test_e05_local_add_only_new_cells(self):
        self.initial()
        self.drain()
        self.engine.scene(self.scene(instances={"a": instance(), "b": instance(5)}))
        ops = self.drain()
        self.assertEqual(
            {(o["op"], tuple(o["pos"])) for o in ops},
            {("set", (5, 80, -1))},
            "E05: only newly desired cells enqueue set",
        )
        self.assertIn((0, 80, -1), self.engine.acknowledged)
        self.assertIn((5, 80, -1), self.engine.acknowledged)
        self.assertTrue(all(o["op"] == "set" for o in ops), "E05: no release on add")

    def test_e06_material_change_only_resubmits_block(self):
        self.initial()
        self.drain()
        before = self.engine.metrics["recomputed_instances"]
        self.engine.scene(self.scene(block="minecraft:orange_concrete"))
        ops = self.drain()
        self.assertEqual(len(ops), 1, "E06: material change is one set")
        self.assertEqual(ops[0]["op"], "set")
        self.assertEqual(ops[0]["block"], "minecraft:orange_concrete")
        self.assertEqual(
            self.engine.metrics["recomputed_instances"],
            before,
            "E06: material change reuses geometry",
        )

    def test_e07_delete_shrink_does_not_release(self):
        self.engine.scene(
            self.scene(meshes={"cube": cube()}, instances={"a": instance(), "b": instance(5)})
        )
        self.drain()
        self.assertEqual(len(self.engine.acknowledged), 2)
        self.engine.scene(self.scene(deleted=["b"]))
        ops = self.drain()
        self.assertEqual(ops, [], "E07: shrink/delete must not enqueue release")
        self.assertIn((0, 80, -1), self.engine.acknowledged)
        self.assertIn((5, 80, -1), self.engine.acknowledged)
        self.assertNotIn((5, 80, -1), self.engine.desired)
        status = self.engine.status()
        # R7-02: retain ownership; expose matched vs orphan without auto-release.
        self.assertEqual(status["orphan_blocks"], 1)
        self.assertEqual(status["matched_blocks"], 1)
        self.assertEqual(status["owned_blocks"], 2)
        self.assertEqual(status["target_blocks"], 1)
        self.assertEqual(status["pending"], 0)

    def test_e08_move_sets_new_retains_old_ack(self):
        self.initial()
        self.drain()
        self.engine.scene(self.scene(instances={"a": instance(5)}))
        ops = self.drain()
        self.assertEqual(
            {(o["op"], tuple(o["pos"])) for o in ops},
            {("set", (5, 80, -1))},
            "E08: move emits set only at new footprint",
        )
        self.assertTrue(all(o["op"] == "set" for o in ops), "E08: no release on move")
        self.assertIn((0, 80, -1), self.engine.acknowledged)
        self.assertIn((5, 80, -1), self.engine.acknowledged)


if __name__ == "__main__":
    unittest.main()
