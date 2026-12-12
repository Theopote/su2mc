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

    def test_late_red_ack_updates_orphan_after_white(self):
        """E30-D1-01: white ACK → red deferred → delete → late red must win orphan."""
        # 1) White SET → ACK
        self._scene("init", {"a": self.instances["a"]}, meshes=self.meshes, replace=True)
        batch_white = self.engine.batch(self.session)
        ops_white = list(batch_white["operations"])
        results_white = self.world.execute(ops_white)
        self.assertTrue(all(r == "ok" for r in results_white))
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch_white["batch_id"],
            "results": results_white,
        })
        white_pos = {
            tuple(op["pos"]) for op in ops_white if op.get("op") == "set"
        }
        for p in white_pos:
            self.assertEqual(self.engine.acknowledged.get(p), "minecraft:white_concrete")
            self.assertEqual(self.engine.acknowledged_seq.get(p), batch_white["sequence"])

        # 2) Recolor red → batch → SimWorld builds red → defer ACK
        mesh = copy.deepcopy(self.meshes["cube"])
        mesh["colors"] = [[200, 40, 40]] * len(mesh["triangles"])
        self.meshes = {"cube": mesh}
        self._scene("recolor-red", {"a": self.instances["a"]}, meshes={"cube": mesh})
        batch_red = self.engine.batch(self.session)
        self.assertEqual(batch_red.get("type"), "batch")
        ops_red = list(batch_red["operations"])
        set_red = [op for op in ops_red if op.get("op") == "set"]
        self.assertTrue(set_red, "recolor should emit SET ops")
        red_blocks = {op["block"] for op in set_red}
        self.assertTrue(any("red" in b for b in red_blocks), red_blocks)
        results_red = self.world.execute(ops_red)
        self.assertTrue(all(r == "ok" for r in results_red))
        self.assertGreater(batch_red["sequence"], batch_white["sequence"])

        # 3) Delete instance → Desired empty at those cells; white still acknowledged
        self._scene("delete-a", {}, meshes={}, deleted=["a"])
        for p in white_pos:
            self.assertNotIn(p, self.engine.desired)
            self.assertEqual(self.engine.acknowledged.get(p), "minecraft:white_concrete")

        # 4) Late red ACK → orphan material must become red (MC Owned)
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch_red["batch_id"],
            "results": results_red,
        })
        for op in set_red:
            p = tuple(op["pos"])
            if p not in self.engine.desired and p not in self.engine.revoked:
                self.assertEqual(
                    self.engine.acknowledged.get(p),
                    op["block"],
                    f"orphan {p} should adopt late red material",
                )
                self.assertEqual(self.engine.acknowledged_seq.get(p), batch_red["sequence"])
                self.assertEqual(self.world.owned.get(p), op["block"])

        # 5) Reverse: older white late ACK must not clobber newer red
        # Re-inject white as a synthetic retired batch with lower sequence.
        older_id = "retired-older-white"
        sample = next(iter(set_red))
        sample_pos = tuple(sample["pos"])
        self.engine.retired[older_id] = {
            "batch_id": older_id,
            "sequence": batch_white["sequence"],
            "operations": [{
                "op": "set",
                "pos": list(sample_pos),
                "block": "minecraft:white_concrete",
            }],
        }
        before_block = self.engine.acknowledged[sample_pos]
        before_seq = self.engine.acknowledged_seq[sample_pos]
        self.engine.ack({
            "session_id": self.session,
            "batch_id": older_id,
            "results": ["ok"],
        })
        self.assertEqual(self.engine.acknowledged.get(sample_pos), before_block)
        self.assertEqual(self.engine.acknowledged_seq.get(sample_pos), before_seq)
        self.assertNotEqual(before_block, "minecraft:white_concrete")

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


class OwnershipConflictMatrixTests(unittest.TestCase):
    """E30-D1-02: small always-on ownership conflict matrix."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.session = "own"
        self.engine = _bind(self.path, self.session)
        self.world = SimWorld()
        self.meshes = {"cube": unit_cube_mesh()}
        self.instance = translated(0, 0, 0, "cube")

    def tearDown(self):
        self.tmp.cleanup()

    def _scene(self, request_id, instances, meshes=None, deleted=None, replace=False, **extra):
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
        body.update(extra)
        self.engine.scene(body)

    def _ack_all(self, batch):
        ops = list(batch["operations"])
        results = self.world.execute(ops)
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        return ops, results

    def test_stale_release_clears_orphan(self):
        self._scene("init", {"a": self.instance}, meshes=self.meshes, replace=True)
        batch = self.engine.batch(self.session)
        self._ack_all(batch)
        pos = next(iter(self.engine.acknowledged))
        seq = self.engine.acknowledged_seq[pos]
        # Delete → orphan remains owned.
        self._scene("delete", {}, meshes={}, deleted=["a"])
        self.assertNotIn(pos, self.engine.desired)
        self.assertIn(pos, self.engine.acknowledged)
        # Late RELEASE with higher seq clears ownership.
        release_id = "stale-release"
        self.engine.retired[release_id] = {
            "batch_id": release_id,
            "sequence": seq + 1,
            "operations": [{"op": "release", "pos": list(pos)}],
        }
        self.engine.ack({
            "session_id": self.session,
            "batch_id": release_id,
            "results": ["ok"],
        })
        self.assertNotIn(pos, self.engine.acknowledged)
        # Tombstone floor retained so older SET cannot resurrect ownership.
        self.assertEqual(self.engine.acknowledged_seq.get(pos), seq + 1)

    def test_old_release_does_not_clear_newer_set(self):
        """E30-D-R01: late RELEASE with lower seq must not clear newer SET."""
        self._scene("init", {"a": self.instance}, meshes=self.meshes, replace=True)
        batch = self.engine.batch(self.session)
        self._ack_all(batch)
        pos = next(iter(self.engine.acknowledged))
        # Recolor to red (newer SET).
        mesh = copy.deepcopy(self.meshes["cube"])
        mesh["colors"] = [[200, 40, 40]] * len(mesh["triangles"])
        self.meshes = {"cube": mesh}
        self._scene("red", {"a": self.instance}, meshes={"cube": mesh})
        batch_red = self.engine.batch(self.session)
        self._ack_all(batch_red)
        red = self.engine.acknowledged[pos]
        red_seq = self.engine.acknowledged_seq[pos]
        self.assertIn("red", red)
        older_id = "old-release"
        self.engine.retired[older_id] = {
            "batch_id": older_id,
            "sequence": red_seq - 1 if red_seq > 0 else 0,
            "operations": [{"op": "release", "pos": list(pos)}],
        }
        self.engine.ack({
            "session_id": self.session,
            "batch_id": older_id,
            "results": ["ok"],
        })
        self.assertEqual(self.engine.acknowledged.get(pos), red)
        self.assertEqual(self.engine.acknowledged_seq.get(pos), red_seq)

    def test_release_then_older_set_does_not_resurrect(self):
        """E30-D-R02: after RELEASE floor, older SET ACK must not re-own."""
        self._scene("init", {"a": self.instance}, meshes=self.meshes, replace=True)
        batch = self.engine.batch(self.session)
        self._ack_all(batch)
        pos = next(iter(self.engine.acknowledged))
        seq = self.engine.acknowledged_seq[pos]
        release_id = "release-newer"
        self.engine.retired[release_id] = {
            "batch_id": release_id,
            "sequence": seq + 1,
            "operations": [{"op": "release", "pos": list(pos)}],
        }
        self.engine.ack({
            "session_id": self.session,
            "batch_id": release_id,
            "results": ["ok"],
        })
        self.assertNotIn(pos, self.engine.acknowledged)
        self.assertEqual(self.engine.acknowledged_seq.get(pos), seq + 1)
        older_set = "older-set"
        self.engine.retired[older_set] = {
            "batch_id": older_set,
            "sequence": seq,
            "operations": [{
                "op": "set",
                "pos": list(pos),
                "block": "minecraft:white_concrete",
            }],
        }
        self.engine.ack({
            "session_id": self.session,
            "batch_id": older_set,
            "results": ["ok"],
        })
        self.assertNotIn(pos, self.engine.acknowledged)
        self.assertEqual(self.engine.acknowledged_seq.get(pos), seq + 1)

    def test_multi_material_seq_monotonic(self):
        self._scene("init", {"a": self.instance}, meshes=self.meshes, replace=True)
        batch_w = self.engine.batch(self.session)
        self._ack_all(batch_w)
        pos = next(p for p, b in self.engine.acknowledged.items() if b == "minecraft:white_concrete")
        mesh = copy.deepcopy(self.meshes["cube"])
        mesh["colors"] = [[200, 40, 40]] * len(mesh["triangles"])
        self.meshes = {"cube": mesh}
        self._scene("red", {"a": self.instance}, meshes={"cube": mesh})
        batch_r = self.engine.batch(self.session)
        self._ack_all(batch_r)
        self.assertIn("red", self.engine.acknowledged[pos])
        self.assertGreater(self.engine.acknowledged_seq[pos], batch_w["sequence"])
        red_block = self.engine.acknowledged[pos]
        red_seq = self.engine.acknowledged_seq[pos]
        mesh2 = copy.deepcopy(mesh)
        # Near-black → black_concrete (distinct from white/red).
        mesh2["colors"] = [[20, 20, 20]] * len(mesh2["triangles"])
        self.meshes = {"cube": mesh2}
        self._scene("dark", {"a": self.instance}, meshes={"cube": mesh2})
        batch_b = self.engine.batch(self.session)
        self._ack_all(batch_b)
        self.assertNotEqual(self.engine.acknowledged[pos], red_block)
        self.assertNotEqual(self.engine.acknowledged[pos], "minecraft:white_concrete")
        self.assertEqual(self.engine.acknowledged_seq[pos], batch_b["sequence"])
        self.assertGreater(self.engine.acknowledged_seq[pos], red_seq)

    def test_undo_then_late_ack_ignored(self):
        self._scene("init", {"a": self.instance}, meshes=self.meshes, replace=True)
        batch = self.engine.batch(self.session)
        ops = list(batch["operations"])
        results = self.world.execute(ops)
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        pos = next(iter(self.engine.acknowledged))
        block = self.engine.acknowledged[pos]
        self.engine.undo({
            "session_id": self.session,
            "positions": [list(pos)],
            "undo_id": "matrix-undo",
        })
        self.assertIn(pos, self.engine.revoked)
        self.assertNotIn(pos, self.engine.acknowledged)
        self.assertGreaterEqual(self.engine.acknowledged_seq.get(pos, 0), batch["sequence"])
        late_id = "late-after-undo"
        self.engine.retired[late_id] = {
            "batch_id": late_id,
            "sequence": batch["sequence"] + 5,
            "operations": [{"op": "set", "pos": list(pos), "block": block}],
        }
        self.engine.ack({
            "session_id": self.session,
            "batch_id": late_id,
            "results": ["ok"],
        })
        self.assertNotIn(pos, self.engine.acknowledged)
        self.assertIn(pos, self.engine.revoked)

    def test_clear_revoked_allows_rebuild(self):
        self._scene("init", {"a": self.instance}, meshes=self.meshes, replace=True)
        batch = self.engine.batch(self.session)
        self._ack_all(batch)
        pos = next(iter(self.engine.acknowledged))
        self.engine.undo({
            "session_id": self.session,
            "positions": [list(pos)],
            "undo_id": "matrix-clear-undo",
        })
        self.assertIn(pos, self.engine.revoked)
        # clear_revoked regenerates Desired including the cell.
        body = scene_payload(
            self.session,
            "rebuild",
            self.engine.revision,
            {"meshes": self.meshes, "instances": {"a": self.instance}},
            replace=True,
            **COLOR,
        )
        body["clear_revoked"] = True
        self.engine.scene(body)
        self.assertNotIn(pos, self.engine.revoked)
        self.assertIn(pos, self.engine.desired)
        batch2 = self.engine.batch(self.session)
        self.assertEqual(batch2.get("type"), "batch")
        self._ack_all(batch2)
        self.assertIn(pos, self.engine.acknowledged)

    def test_player_skipped_does_not_claim_ownership(self):
        self._scene("init", {"a": self.instance}, meshes=self.meshes, replace=True)
        batch = self.engine.batch(self.session)
        ops = list(batch["operations"])
        first = tuple(ops[0]["pos"])
        self.world.player_protect(first, "minecraft:dirt")
        results = self.world.execute(ops)
        self.assertEqual(results[0], "skipped")
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        self.assertNotIn(first, self.engine.acknowledged)
        self.assertNotIn(first, self.engine.acknowledged_seq)
        self.assertIn(first, self.engine.blocked)

    def test_height_clip_orphan_keeps_ack_seq(self):
        # Build at y=80, then shrink build_max_y so desired clips; orphan ack remains.
        self._scene("init", {"a": self.instance}, meshes=self.meshes, replace=True)
        batch = self.engine.batch(self.session)
        self._ack_all(batch)
        pos = next(iter(self.engine.acknowledged))
        seq = self.engine.acknowledged_seq[pos]
        block = self.engine.acknowledged[pos]
        self.engine.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 40,
            "owned": self.world.owned_payload(),
        })
        # Height change re-clips desired; owned bind keeps ack + raises seq floor.
        self.assertEqual(self.engine.acknowledged.get(pos), block)
        self.assertGreaterEqual(self.engine.acknowledged_seq.get(pos, 0), seq)
        self.assertNotIn(pos, self.engine.desired)

    def test_wal_restore_preserves_acknowledged_seq(self):
        self._scene("init", {"a": self.instance}, meshes=self.meshes, replace=True)
        batch = self.engine.batch(self.session)
        self._ack_all(batch)
        expected = dict(self.engine.acknowledged_seq)
        self.assertTrue(expected)
        restored = Engine(state_path=self.path)
        self.assertEqual(restored.acknowledged_seq, expected)
        # Older late SET must still lose after restore.
        pos = next(iter(expected))
        older_id = "wal-older"
        restored.retired[older_id] = {
            "batch_id": older_id,
            "sequence": expected[pos] - 1 if expected[pos] > 0 else 0,
            "operations": [{
                "op": "set",
                "pos": list(pos),
                "block": "minecraft:orange_concrete",
            }],
        }
        before = restored.acknowledged[pos]
        restored.ack({
            "session_id": self.session,
            "batch_id": older_id,
            "results": ["ok"],
        })
        self.assertEqual(restored.acknowledged.get(pos), before)



    def test_inflight_set_undo_then_fresh_ack_ignored(self):
        """E30-D-R09: Inflight SET → Undo → Fresh ACK must not resurrect ownership."""
        self._scene("init", {"a": self.instance}, meshes=self.meshes, replace=True)
        batch = self.engine.batch(self.session)
        self.assertEqual(batch.get("type"), "batch")
        ops = list(batch["operations"])
        results = self.world.execute(ops)
        pos = tuple(ops[0]["pos"])
        block = ops[0]["block"]
        # Undo while batch still inflight (no ACK yet).
        self.engine.undo({
            "session_id": self.session,
            "positions": [list(pos)],
            "undo_id": "inflight-undo",
        })
        self.assertIn(pos, self.engine.revoked)
        self.assertNotIn(pos, self.engine.acknowledged)
        floor = self.engine.acknowledged_seq.get(pos, 0)
        self.assertGreaterEqual(floor, batch["sequence"])
        # Fresh ACK of the original inflight batch.
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        self.assertNotIn(pos, self.engine.acknowledged)
        self.assertIn(pos, self.engine.revoked)
        self.assertGreaterEqual(self.engine.acknowledged_seq.get(pos, 0), floor)

    def test_tombstone_never_evicts_referenced_floors(self):
        """E30-D-R08: referenced seq floors survive prune even above soft cap."""
        from su2mc_core.engine import MAX_ACK_SEQ_TOMBSTONES
        # Seed many unreferenced tombstones plus one referenced by a retired batch.
        protected = (0, 80, 0)
        self.engine.acknowledged_seq[protected] = 100
        for i in range(MAX_ACK_SEQ_TOMBSTONES + 20):
            self.engine.acknowledged_seq[(i + 1, 80, 0)] = i + 1
        retired_id = "ref-batch"
        self.engine.retired[retired_id] = {
            "batch_id": retired_id,
            "sequence": 100,
            "operations": [{"op": "set", "pos": list(protected), "block": "minecraft:white_concrete"}],
        }
        self.engine._prune_ack_seq_tombstones()
        self.assertIn(protected, self.engine.acknowledged_seq)
        tombs = [p for p in self.engine.acknowledged_seq if p not in self.engine.acknowledged]
        refs = self.engine._referenced_ack_positions()
        unreferenced = [p for p in tombs if p not in refs]
        self.assertLessEqual(len(unreferenced), MAX_ACK_SEQ_TOMBSTONES)
        # Late ACK of referenced retired still respects floor / cannot lower.
        self.engine.ack({
            "session_id": self.session,
            "batch_id": retired_id,
            "results": ["ok"],
        })
        # With no Desired and not revoked, orphan SET may write if seq > floor.
        # Floor was 100 and batch seq 100 → _ack_write rejects (seq <= floor).
        self.assertNotIn(protected, self.engine.acknowledged)

    def test_undo_prunes_unreferenced_tombstone_overflow(self):
        """E30-D-R08: undo path invokes prune for unreferenced overflow."""
        from su2mc_core.engine import MAX_ACK_SEQ_TOMBSTONES
        self._scene("init", {"a": self.instance}, meshes=self.meshes, replace=True)
        batch = self.engine.batch(self.session)
        self._ack_all(batch)
        # Pre-seed unreferenced floors near the cap.
        for i in range(MAX_ACK_SEQ_TOMBSTONES):
            self.engine.acknowledged_seq[(1000 + i, 0, 0)] = i + 1
        pos = next(iter(self.engine.acknowledged))
        self.engine.undo({
            "session_id": self.session,
            "positions": [list(pos)],
            "undo_id": "prune-undo",
        })
        tombs = [p for p in self.engine.acknowledged_seq if p not in self.engine.acknowledged]
        refs = self.engine._referenced_ack_positions()
        unreferenced = [p for p in tombs if p not in refs]
        self.assertLessEqual(len(unreferenced), MAX_ACK_SEQ_TOMBSTONES)


if __name__ == "__main__":
    unittest.main()
