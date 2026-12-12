"""Phase 2.3e Wave E-B — Core revoked / clear_revoked / EA-R03 / EA-R04.

Standalone cases (do not subclass EngineTests — that would re-run the whole suite).
Do not confuse with Phase 2.3c.3 WAL checkpoint IDs.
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


def instance(x=0, mesh_id="cube"):
    matrix = list(IDENTITY)
    matrix[3] = x
    return {"mesh_id": mesh_id, "transform": matrix}


class Phase23eEbCoreTests(unittest.TestCase):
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

    # --- E13 ---

    def test_e13_post_undo_revoked_blocks_auto_scene(self):
        self.initial()
        self.drain()
        pos = (0, 80, -1)
        self.engine.undo({
            "session_id": "session",
            "positions": [list(pos)],
            "epoch": self.engine.revoke_epoch,
            "undo_id": "eb-e13-1",
        })
        self.assertIn(pos, self.engine.revoked)
        self.assertNotIn(pos, self.engine.desired)
        # Same geometry without clear_revoked — must not redispatch revoked cell.
        self.engine.scene(self.scene(meshes={"cube": cube()}, instances={"a": instance()}))
        ops = self.drain()
        self.assertEqual(ops, [], "E13: auto scene must not refill revoked")
        self.assertIn(pos, self.engine.revoked)
        self.assertNotIn(pos, self.engine.desired)

    def test_e13_clear_revoked_allows_explicit_regen(self):
        self.initial()
        self.drain()
        pos = (0, 80, -1)
        self.engine.undo({
            "session_id": "session",
            "positions": [list(pos)],
            "epoch": self.engine.revoke_epoch,
            "undo_id": "eb-e13-2",
        })
        self.engine.scene(self.scene(
            meshes={"cube": cube()},
            instances={"a": instance()},
            replace=True,
            clear_revoked=True,
        ))
        ops = self.drain()
        self.assertIn(
            {"pos": [0, 80, -1], "op": "set", "block": "minecraft:white_concrete"},
            ops,
            "E13: clear_revoked must allow explicit regen",
        )
        self.assertEqual(self.engine.revoked, set())
        self.assertEqual(self.engine.acknowledged.get(pos), "minecraft:white_concrete")

    def test_e15_undo_notice_fingerprint_idempotent(self):
        """E15: identical undo_id + fingerprint is idempotent (ACK path)."""
        self.initial()
        self.drain()
        payload = {
            "session_id": "session",
            "positions": [[0, 80, -1]],
            "epoch": self.engine.revoke_epoch,
            "undo_id": "eb-e15-fp",
        }
        self.engine.undo(payload)
        # Second identical notice must not raise / must not mutate fingerprint store.
        self.engine.undo(payload)
        self.assertIn((0, 80, -1), self.engine.revoked)
        self.assertIn("eb-e15-fp", self.engine.processed_undo_ids)

    # --- EA-R03 ---

    def test_ea_r03_geometry_shrink_no_release(self):
        """Mesh trim / delete shrink must not enqueue release."""
        self.engine.scene(self.scene(
            meshes={"cube": cube(), "big": cube(2)},
            instances={"a": instance(0, "cube"), "b": instance(5, "big")},
        ))
        self.drain()
        before_ack = set(self.engine.acknowledged)
        # Drop big instance + unused mesh — vacated cells stay acknowledged.
        self.engine.scene(self.scene(
            meshes={"cube": cube()},
            instances={"a": instance(0, "cube")},
            deleted=["b"],
        ))
        ops = self.drain()
        self.assertEqual(ops, [], "EA-R03: geometry shrink must not emit ops")
        self.assertTrue(all(o.get("op") != "release" for o in ops))
        self.assertEqual(self.engine.acknowledged.keys(), before_ack)
        self.assertFalse(self.engine._position_needs_dispatch((5, 80, -1), set()))

    def test_ea_r03_replace_selection_swap_no_release(self):
        self.initial()
        self.drain()
        old = (0, 80, -1)
        self.engine.scene(self.scene(
            meshes={"cube": cube()},
            instances={"b": instance(5)},
            replace=True,
        ))
        ops = self.drain()
        self.assertEqual(
            {(o["op"], tuple(o["pos"])) for o in ops},
            {("set", (5, 80, -1))},
            "EA-R03: replace swap sets only new footprint",
        )
        self.assertTrue(all(o["op"] == "set" for o in ops))
        self.assertIn(old, self.engine.acknowledged)
        self.assertNotIn(old, self.engine.desired)
        self.assertFalse(self.engine._position_needs_dispatch(old, set()))

    def test_ea_r03_overlapping_move_sets_non_overlap_only(self):
        # Two adjacent unit cubes; move both +1 in X so one cell overlaps prior footprint.
        self.engine.scene(self.scene(
            meshes={"cube": cube()},
            instances={"a": instance(0), "b": instance(1)},
        ))
        self.drain()
        self.assertIn((0, 80, -1), self.engine.acknowledged)
        self.assertIn((1, 80, -1), self.engine.acknowledged)
        # Shift: a→1, b→2. Overlap at x=1 already acknowledged white.
        self.engine.scene(self.scene(
            meshes={"cube": cube()},
            instances={"a": instance(1), "b": instance(2)},
        ))
        ops = self.drain()
        positions = {(o["op"], tuple(o["pos"])) for o in ops}
        self.assertEqual(
            positions,
            {("set", (2, 80, -1))},
            "EA-R03: overlapping move must set only non-overlap cells",
        )
        self.assertTrue(all(o["op"] == "set" for o in ops))
        self.assertIn((0, 80, -1), self.engine.acknowledged)
        self.assertIn((1, 80, -1), self.engine.acknowledged)
        self.assertIn((2, 80, -1), self.engine.acknowledged)

    # --- EA-R04 ---

    def test_ea_r04_mid_inflight_scene_retires_batch_late_ack_safe(self):
        self.initial()
        batch = self.engine.batch("session")
        self.assertEqual(batch["type"], "batch")
        retired_id = batch["batch_id"]
        rev_before = self.engine.revision
        # Mid-inflight new scene retires the open batch.
        self.engine.scene(self.scene(
            meshes={"cube": cube()},
            instances={"a": instance(5)},
        ))
        self.assertIsNone(self.engine.inflight)
        self.assertIn(retired_id, self.engine.retired)
        self.assertEqual(self.engine.revision, rev_before + 1)
        # Late ACK of retired batch must not corrupt current revision / ownership.
        self.engine.ack({
            "session_id": "session",
            "batch_id": retired_id,
            "results": ["ok"] * len(batch["operations"]),
        })
        self.assertEqual(self.engine.revision, rev_before + 1)
        # E30-C-R07: leftover at old pos becomes orphan ownership; Desired not resurrected.
        self.assertEqual(
            self.engine.acknowledged.get((0, 80, -1)), "minecraft:white_concrete"
        )
        self.assertNotIn((0, 80, -1), self.engine.desired)
        # Current desired at x=5 still needs dispatch (not corrupted by late ACK).
        ops = self.drain()
        self.assertIn(
            {"pos": [5, 80, -1], "op": "set", "block": "minecraft:white_concrete"},
            ops,
        )

    def test_ea_r04_forced_orphan_stays_non_dispatch(self):
        self.initial()
        self.drain()
        orphan = (0, 80, -1)
        # Shrink desired away from orphan; forced must not create release dispatch.
        self.engine.scene(self.scene(meshes={}, instances={}, deleted=["a"], replace=True))
        self.engine.forced.add(orphan)
        self.assertNotIn(orphan, self.engine.desired)
        self.assertFalse(
            self.engine._position_needs_dispatch(orphan, set()),
            "EA-R04: forced orphan without desired must stay non-dispatch",
        )
        ops = self.drain()
        self.assertEqual(ops, [])
        self.assertNotIn(orphan, self.engine.desired)


if __name__ == "__main__":
    unittest.main()
