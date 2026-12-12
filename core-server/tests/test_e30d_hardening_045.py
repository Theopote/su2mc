"""E30-D 0.10.45: R07 rebind/inflight, R08 tombstone GC, R09 fresh SET."""

from __future__ import annotations

import copy
import tempfile
import unittest
from pathlib import Path

from su2mc_core.engine import Conflict, Engine, MAX_ACK_SEQ_TOMBSTONES

_TESTS = Path(__file__).resolve().parent
import sys

if str(_TESTS) not in sys.path:
    sys.path.insert(0, str(_TESTS))

from scene_fixtures import scene_payload, translated  # noqa: E402
from test_e29_incremental import unit_cube_mesh  # noqa: E402
from test_e30c_long_sync import SimWorld, COLOR  # noqa: E402


def _bind(path: Path, session="h45") -> Engine:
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


def _scene(engine, session, request_id, instances, meshes, *, replace=False):
    body = scene_payload(
        session,
        request_id,
        engine.revision,
        {"meshes": meshes if replace or meshes else {}, "instances": instances},
        replace=replace,
        **COLOR,
    )
    if replace:
        body["meshes"] = meshes
    engine.scene(body)


def _drain(engine, session, world, limit=32):
    for _ in range(limit):
        batch = engine.batch(session)
        if batch.get("type") != "batch":
            return
        ops = list(batch["operations"])
        results = world.execute(ops)
        engine.ack({
            "session_id": session,
            "batch_id": batch["batch_id"],
            "results": results,
        })


class RebindInflightAtomicTests(unittest.TestCase):
    """E30-D-R07: Owned rebind must not re-dispatch old inflight."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.session = "h45"
        self.meshes = {"cube": unit_cube_mesh()}
        self.instances = {"a": translated(0, 0, 0, "cube")}

    def tearDown(self):
        self.tmp.cleanup()

    def _owned_rebind(self, engine, world, owned=None):
        payload = owned if owned is not None else world.owned_payload()
        engine.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": payload,
        })

    def test_empty_owned_rebind_clears_inflight_and_rebuilds(self):
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch = engine.batch(self.session)
        self.assertEqual(batch.get("type"), "batch")
        old_id = batch["batch_id"]
        old_gen = batch.get("bind_generation", engine.bind_generation)
        pre_gen = engine.bind_generation
        # MC executed but ACK not sent — then Owned rebind with empty Owned.
        world.execute(list(batch["operations"]))
        self._owned_rebind(engine, world, owned=[])
        self.assertGreater(engine.bind_generation, pre_gen)
        self.assertIsNone(engine.inflight)
        nxt = engine.batch(self.session)
        self.assertEqual(nxt.get("type"), "batch")
        self.assertNotEqual(nxt["batch_id"], old_id)
        self.assertGreaterEqual(int(nxt.get("bind_generation", 0)), engine.bind_generation)
        self.assertGreater(int(nxt.get("bind_generation", 0)), int(old_gen or 0))
        # Old batch ACK must not resurrect ownership under empty Owned.
        with self.assertRaises(Conflict):
            engine.ack({
                "session_id": self.session,
                "batch_id": old_id,
                "results": ["ok"] * len(batch["operations"]),
            })
        _drain(engine, self.session, world)
        # Empty Owned + rebuild: after drain cells should match Desired again.
        for pos in engine.desired:
            self.assertIn(pos, engine.acknowledged)

    def test_partial_owned_rebind_preserves_confirmed_and_rebuilds_rest(self):
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch = engine.batch(self.session)
        ops = list(batch["operations"])
        results = world.execute(ops)
        # Keep only first cell as Owned after rebind.
        first = tuple(ops[0]["pos"])
        owned = [{"pos": list(first), "block": world.owned[first]}]
        self._owned_rebind(engine, world, owned=owned)
        self.assertIsNone(engine.inflight)
        self.assertEqual(engine.acknowledged.get(first), world.owned[first])
        nxt = engine.batch(self.session)
        if nxt.get("type") == "batch":
            self.assertNotEqual(nxt["batch_id"], batch["batch_id"])
            self.assertEqual(int(nxt["bind_generation"]), engine.bind_generation)
            _drain(engine, self.session, world)
        for pos, block in engine.desired.items():
            self.assertEqual(engine.acknowledged.get(pos), block)

    def test_full_owned_rebind_idles_without_old_batch(self):
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch = engine.batch(self.session)
        ops = list(batch["operations"])
        world.execute(ops)
        # Full Owned matches what MC built from the inflight ops.
        self._owned_rebind(engine, world, owned=world.owned_payload())
        self.assertIsNone(engine.inflight)
        nxt = engine.batch(self.session)
        self.assertNotEqual(nxt.get("type"), "batch")
        self.assertEqual(dict(engine.acknowledged), dict(world.owned))

    def test_rebind_survives_core_restart(self):
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch = engine.batch(self.session)
        world.execute(list(batch["operations"]))
        self._owned_rebind(engine, world, owned=[])
        gen = engine.bind_generation
        desired = dict(engine.desired)
        restored = Engine(state_path=self.path)
        self.assertEqual(restored.bind_generation, gen)
        self.assertIsNone(restored.inflight)
        self.assertEqual(restored.desired, desired)
        nxt = restored.batch(self.session)
        self.assertEqual(nxt.get("type"), "batch")
        self.assertEqual(int(nxt["bind_generation"]), gen)


class TombstoneGcTests(unittest.TestCase):
    """E30-D-R08: never evict floors still referenced by live batches."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.session = "tomb"
        self.engine = _bind(self.path, self.session)

    def tearDown(self):
        self.tmp.cleanup()

    def _tombs(self):
        return [p for p in self.engine.acknowledged_seq if p not in self.engine.acknowledged]

    def test_referenced_floors_survive_overflow(self):
        # Seed many unreferenced tombstones + one referenced by a synthetic retired batch.
        for i in range(MAX_ACK_SEQ_TOMBSTONES + 20):
            pos = (i, 0, 0)
            self.engine.acknowledged_seq[pos] = i + 1
        ref = (9000, 1, 1)
        self.engine.acknowledged_seq[ref] = 9999
        self.engine.retired["ret-ref"] = {
            "batch_id": "ret-ref",
            "sequence": 9999,
            "operations": [{"op": "set", "pos": list(ref), "block": "minecraft:stone"}],
        }
        before_ref = self.engine.acknowledged_seq[ref]
        self.engine._prune_ack_seq_tombstones()
        self.assertEqual(self.engine.acknowledged_seq.get(ref), before_ref)
        unreferenced = [
            p for p in self._tombs()
            if p not in self.engine._referenced_ack_positions()
        ]
        self.assertLessEqual(len(unreferenced), MAX_ACK_SEQ_TOMBSTONES)

    def test_sizes_64_65_512_513_unreferenced_bound(self):
        for n in (64, 65, 512, 513):
            with self.subTest(n=n):
                self.engine.acknowledged_seq.clear()
                self.engine.acknowledged.clear()
                self.engine.retired.clear()
                self.engine.inflight = None
                for i in range(n):
                    self.engine.acknowledged_seq[(i, 2, 2)] = i + 1
                self.engine._prune_ack_seq_tombstones()
                tombs = self._tombs()
                self.assertLessEqual(len(tombs), MAX_ACK_SEQ_TOMBSTONES)
                # Oldest floors pruned first when over soft bound.
                if n > MAX_ACK_SEQ_TOMBSTONES:
                    self.assertNotIn((0, 2, 2), self.engine.acknowledged_seq)
                    self.assertIn((n - 1, 2, 2), self.engine.acknowledged_seq)

    def test_multi_retired_referenced_protected(self):
        self.engine.acknowledged_seq.clear()
        for i in range(80):
            self.engine.acknowledged_seq[(i, 3, 3)] = i + 1
        for b in range(3):
            ops = []
            for j in range(10):
                pos = (1000 + b * 10 + j, 3, 3)
                self.engine.acknowledged_seq[pos] = 5000 + b * 10 + j
                ops.append({"op": "set", "pos": list(pos), "block": "minecraft:oak_planks"})
            self.engine.retired[f"r{b}"] = {
                "batch_id": f"r{b}",
                "sequence": 5000 + b,
                "operations": ops,
            }
        self.engine._prune_ack_seq_tombstones()
        for b in range(3):
            for j in range(10):
                pos = (1000 + b * 10 + j, 3, 3)
                self.assertIn(pos, self.engine.acknowledged_seq)
        unreferenced = [
            p for p in self._tombs()
            if p not in self.engine._referenced_ack_positions()
        ]
        self.assertLessEqual(len(unreferenced), MAX_ACK_SEQ_TOMBSTONES)

    def test_undo_prunes_unreferenced_overflow(self):
        world = SimWorld()
        meshes = {"cube": unit_cube_mesh()}
        instances = {"a": translated(0, 0, 0, "cube")}
        _scene(self.engine, self.session, "init", instances, meshes, replace=True)
        batch = self.engine.batch(self.session)
        ops = list(batch["operations"])
        results = world.execute(ops)
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        # Extra unreferenced floors then undo owned cells → prune path runs.
        for i in range(MAX_ACK_SEQ_TOMBSTONES + 5):
            self.engine.acknowledged_seq[(i, 9, 9)] = i + 1
        pos = next(iter(self.engine.acknowledged))
        self.engine.undo({
            "session_id": self.session,
            "positions": [list(pos)],
            "undo_id": "tomb-undo",
        })
        unreferenced = [
            p for p in self._tombs()
            if p not in self.engine._referenced_ack_positions()
        ]
        self.assertLessEqual(len(unreferenced), MAX_ACK_SEQ_TOMBSTONES)
        # Unreferenced undo floors may be soft-capped; bind a retired ref to prove retention.
        self.engine.acknowledged_seq[pos] = max(int(self.engine.acknowledged_seq.get(pos, 0)), 500)
        self.engine.retired["keep-undo"] = {
            "batch_id": "keep-undo",
            "sequence": 500,
            "operations": [{"op": "set", "pos": list(pos), "block": "minecraft:white_concrete"}],
        }
        # Re-seed overflow pressure.
        for i in range(MAX_ACK_SEQ_TOMBSTONES + 10):
            self.engine.acknowledged_seq[(2000 + i, 9, 9)] = i + 1
        self.engine._prune_ack_seq_tombstones()
        self.assertIn(pos, self.engine.acknowledged_seq)


class FreshSetOwnershipTests(unittest.TestCase):
    """E30-D-R09: Fresh SET respects revoked and seq floor."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.session = "fresh"
        self.engine = _bind(self.path, self.session)
        self.world = SimWorld()
        self.meshes = {"cube": unit_cube_mesh()}
        self.instances = {"a": translated(0, 0, 0, "cube")}

    def tearDown(self):
        self.tmp.cleanup()

    def test_inflight_set_undo_then_fresh_ack_ignored(self):
        _scene(self.engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch = self.engine.batch(self.session)
        self.assertEqual(batch.get("type"), "batch")
        ops = list(batch["operations"])
        results = self.world.execute(ops)
        pos = tuple(ops[0]["pos"])
        # Undo while batch still inflight (Fresh ACK path).
        self.engine.undo({
            "session_id": self.session,
            "positions": [list(pos)],
            "undo_id": "inflight-undo",
        })
        self.assertIn(pos, self.engine.revoked)
        self.assertNotIn(pos, self.engine.acknowledged)
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        self.assertNotIn(pos, self.engine.acknowledged)
        self.assertIn(pos, self.engine.revoked)

    def test_clear_revoked_allows_new_set_after_undo(self):
        _scene(self.engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch = self.engine.batch(self.session)
        results = self.world.execute(list(batch["operations"]))
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        pos = next(iter(self.engine.acknowledged))
        floor = self.engine.acknowledged_seq[pos]
        self.engine.undo({
            "session_id": self.session,
            "positions": [list(pos)],
            "undo_id": "fresh-clear-undo",
        })
        body = scene_payload(
            self.session,
            "rebuild",
            self.engine.revision,
            {"meshes": self.meshes, "instances": self.instances},
            replace=True,
            **COLOR,
        )
        body["clear_revoked"] = True
        self.engine.scene(body)
        self.assertNotIn(pos, self.engine.revoked)
        batch2 = self.engine.batch(self.session)
        self.assertEqual(batch2.get("type"), "batch")
        results2 = self.world.execute(list(batch2["operations"]))
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch2["batch_id"],
            "results": results2,
        })
        self.assertIn(pos, self.engine.acknowledged)
        self.assertGreater(self.engine.acknowledged_seq[pos], floor)


if __name__ == "__main__":
    unittest.main()
