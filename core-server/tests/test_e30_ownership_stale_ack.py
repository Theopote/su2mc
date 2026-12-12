"""E30-C-R07: late SET ACK must record orphan ownership without resurrecting Desired."""

from __future__ import annotations

import copy
import tempfile
import unittest
from pathlib import Path

from su2mc_core.engine import Engine, IDENTITY

_TESTS = Path(__file__).resolve().parent
import sys

if str(_TESTS) not in sys.path:
    sys.path.insert(0, str(_TESTS))

from scene_fixtures import scene_payload, translated  # noqa: E402
from test_e29_incremental import unit_cube_mesh  # noqa: E402
from test_e30c_long_sync import SimWorld, COLOR  # noqa: E402


def _bind(path: Path, session="own") -> Engine:
    engine = Engine(state_path=path)
    engine.bind({
        "session_id": session,
        "world_id": "w",
        "dimension": "minecraft:overworld",
        "anchor": [0, 80, 0],
        "build_min_y": -64,
        "build_max_y": 319,
        "owned": [],
    })
    return engine


class StaleAckOrphanOwnershipTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.session = "own"
        self.engine = _bind(self.path, self.session)
        self.world = SimWorld()
        self.meshes = {"cube": unit_cube_mesh()}
        self.instances = {
            "a": translated(0, 0, 0, "cube"),
            "b": translated(3, 0, 0, "cube"),
        }

    def tearDown(self):
        self.tmp.cleanup()

    def _scene(self, request_id, instances, meshes=None, deleted=None, replace=False):
        body = scene_payload(
            self.session,
            request_id,
            self.engine.revision,
            {
                "meshes": meshes if meshes is not None else ({} if not replace else self.meshes),
                "instances": instances,
            },
            replace=replace,
            **COLOR,
        )
        if meshes == {}:
            body["meshes"] = {}
        if deleted is not None:
            body["deleted"] = deleted
        if replace:
            body["meshes"] = self.meshes if meshes is None else meshes
        self.engine.scene(body)

    def test_late_set_ack_records_orphan_ownership(self):
        """Scene A batch executed in MC, Scene B deletes A, then late ACK A."""
        self._scene("init", self.instances, meshes=self.meshes, replace=True)
        batch_a = self.engine.batch(self.session)
        self.assertEqual(batch_a.get("type"), "batch")
        ops_a = list(batch_a["operations"])
        # Minecraft executes first; ACK deferred.
        results = self.world.execute(ops_a)
        self.assertTrue(all(r == "ok" for r in results))
        before_desired = set(self.engine.desired)

        # Delete instance a → some cells leave Desired (non-destructive leftovers).
        instances = {k: v for k, v in self.instances.items() if k != "a"}
        self._scene("delete-a", instances, meshes={}, deleted=["a"])
        left_desired = before_desired - set(self.engine.desired)
        self.assertTrue(left_desired, "delete should leave leftover cells outside Desired")

        # Late ACK of batch A
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch_a["batch_id"],
            "results": results,
        })
        for pos in left_desired:
            self.assertIn(pos, self.engine.acknowledged, f"missing orphan ack {pos}")
            self.assertEqual(self.engine.acknowledged[pos], self.world.owned[pos])
            self.assertNotIn(pos, self.engine.desired)
        orphan_blocks, _matched, owned_total = self.engine._ownership_stats_tuple()
        self.assertGreaterEqual(orphan_blocks, len(left_desired))
        self.assertGreaterEqual(owned_total, len(left_desired))

    def test_late_set_ack_does_not_resurrect_revoked(self):
        self._scene("init", self.instances, meshes=self.meshes, replace=True)
        batch_a = self.engine.batch(self.session)
        ops_a = list(batch_a["operations"])
        results = self.world.execute(ops_a)
        # ACK first so undo targets owned cells, then re-issue for stale path:
        # Use a second batch for another instance, then undo, then late-ack retired.
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch_a["batch_id"],
            "results": results,
        })
        # Fresh batch while we move a away, retire prior? Simpler: undo a built cell,
        # then craft a retired late SET for that cell via forced retire path.
        pos = next(iter(self.engine.acknowledged))
        block = self.engine.acknowledged[pos]
        self.engine.undo({
            "session_id": self.session,
            "positions": [list(pos)],
            "undo_id": "u-revoked",
        })
        self.assertIn(pos, self.engine.revoked)
        self.assertNotIn(pos, self.engine.desired)
        # Inject a synthetic retired batch for the revoked cell and late-ack it.
        batch_id = "retired-late-set"
        self.engine.retired[batch_id] = {
            "batch_id": batch_id,
            "operations": [{"op": "set", "pos": list(pos), "block": block}],
            "sequence": 1,
        }
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch_id,
            "results": ["ok"],
        })
        self.assertNotIn(pos, self.engine.acknowledged)
        self.assertIn(pos, self.engine.revoked)

    def test_late_set_ack_does_not_overwrite_newer_ack(self):
        self._scene("init", self.instances, meshes=self.meshes, replace=True)
        batch_a = self.engine.batch(self.session)
        ops_a = list(batch_a["operations"])
        results_a = self.world.execute(ops_a)
        # New scene recolors / moves overlapping area by full replace of remaining.
        instances = copy.deepcopy(self.instances)
        m = list(instances["a"]["transform"])
        m[3] += 0.0  # same place — force new revision via mesh color
        mesh = copy.deepcopy(self.meshes["cube"])
        mesh["colors"] = [[200, 40, 40]] * len(mesh["triangles"])
        self.meshes = {**self.meshes, "cube": mesh}
        instances["a"] = {**instances["a"], "transform": m}
        self._scene("recolor", instances, meshes={"cube": mesh})
        batch_b = self.engine.batch(self.session)
        self.assertEqual(batch_b.get("type"), "batch")
        ops_b = list(batch_b["operations"])
        results_b = self.world.execute(ops_b)
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch_b["batch_id"],
            "results": results_b,
        })
        # Capture acknowledged for overlapping set ops
        overlapping = []
        for op in ops_a:
            if op.get("op") != "set":
                continue
            p = tuple(op["pos"])
            if p in self.engine.acknowledged and self.engine.acknowledged[p] != op["block"]:
                overlapping.append(p)
        # Late ACK A must not clobber newer materials
        before = dict(self.engine.acknowledged)
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch_a["batch_id"],
            "results": results_a,
        })
        for p, block in before.items():
            self.assertEqual(self.engine.acknowledged.get(p), block)

    def test_orphan_survives_restart_and_bind(self):
        self._scene("init", self.instances, meshes=self.meshes, replace=True)
        batch_a = self.engine.batch(self.session)
        ops_a = list(batch_a["operations"])
        results = self.world.execute(ops_a)
        instances = {k: v for k, v in self.instances.items() if k != "a"}
        self._scene("delete-a", instances, meshes={}, deleted=["a"])
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch_a["batch_id"],
            "results": results,
        })
        orphans = {p: b for p, b in self.engine.acknowledged.items() if p not in self.engine.desired}
        self.assertTrue(orphans)
        restored = Engine(state_path=self.path)
        for p, b in orphans.items():
            self.assertEqual(restored.acknowledged.get(p), b)
        restored.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": self.world.owned_payload(),
        })
        for p, b in self.world.owned.items():
            self.assertEqual(restored.acknowledged.get(p), b)


class SimWorldPlayerProtectTests(unittest.TestCase):
    def test_execute_returns_skipped_for_player_protected(self):
        world = SimWorld()
        pos = (1, 80, 1)
        world.player_protect(pos, "minecraft:dirt")
        ops = [{"op": "set", "pos": list(pos), "block": "minecraft:white_concrete"}]
        results = world.execute(ops)
        self.assertEqual(results, ["skipped"])
        self.assertEqual(world.blocks[pos], "minecraft:dirt")

    def test_late_ack_after_player_protect_uses_skipped(self):
        tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        try:
            path = Path(tmp.name) / "core-state.json"
            engine = _bind(path)
            world = SimWorld()
            meshes = {"cube": unit_cube_mesh()}
            instances = {"a": translated(0, 0, 0, "cube")}
            engine.scene(scene_payload(
                "own", "init", 0,
                {"meshes": meshes, "instances": instances},
                replace=True, **COLOR,
            ))
            batch = engine.batch("own")
            ops = list(batch["operations"])
            # Player occupies first set cell before MC applies the batch.
            first = tuple(ops[0]["pos"])
            world.player_protect(first, "minecraft:dirt")
            results = world.execute(ops)
            self.assertEqual(results[0], "skipped")
            engine.ack({
                "session_id": "own",
                "batch_id": batch["batch_id"],
                "results": results,
            })
            self.assertEqual(world.blocks[first], "minecraft:dirt")
        finally:
            tmp.cleanup()


class E30DPrepTests(unittest.TestCase):
    """Lightweight E30-D front-door paths (not full lifecycle)."""

    def test_ack_not_sent_then_core_restart_preserves_authority(self):
        tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        try:
            path = Path(tmp.name) / "core-state.json"
            engine = _bind(path)
            world = SimWorld()
            meshes = {"cube": unit_cube_mesh()}
            instances = {
                "a": translated(0, 0, 0, "cube"),
                "b": translated(3, 0, 0, "cube"),
            }
            engine.scene(scene_payload(
                "own", "init", 0,
                {"meshes": meshes, "instances": instances},
                replace=True, **COLOR,
            ))
            batch = engine.batch("own")
            ops = list(batch["operations"])
            results = world.execute(ops)  # MC built; ACK not yet sent
            desired = dict(engine.desired)
            restored = Engine(state_path=path)
            self.assertEqual(restored.desired, desired)
            # After restart, late ACK of pre-crash inflight/retired still works if durable.
            restored.bind({
                "session_id": "own",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
                "build_min_y": -64,
                "build_max_y": 319,
                "owned": world.owned_payload(),
            })
            self.assertEqual(dict(restored.acknowledged), dict(world.owned))
        finally:
            tmp.cleanup()


if __name__ == "__main__":
    unittest.main()
