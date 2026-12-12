"""E30-B: clipped_delta snapshot serialization and restore safety."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.engine import IDENTITY, Conflict, Engine, RECOVERY_REQUIRED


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


def scene_payload(**overrides):
    body = {
        "session_id": "s",
        "request_id": "r1",
        "base_revision": 0,
        "replace": True,
        "scale": 1,
        "origin": [0, 0, 0],
        "block": "minecraft:white_concrete",
        "meshes": {"cube": cube()},
        "instances": {"one": {"mesh_id": "cube", "transform": list(IDENTITY)}},
        "deleted": [],
    }
    body.update(overrides)
    return body


class E30BClippedDeltaTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.engine = Engine(state_path=self.path)
        self.binding = {
            "session_id": "s",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
        }
        self.engine.bind(self.binding)

    def tearDown(self):
        self.tmp.cleanup()

    def _snap(self):
        raw = json.loads(self.path.read_text(encoding="utf-8"))
        return raw

    def test_no_clip_writes_empty_delta_not_full_target(self):
        self.engine.scene(scene_payload())
        snap = self._snap()
        self.assertNotIn("scene_target", snap)
        self.assertNotIn("scene_target_units", snap)
        self.assertIn("clipped_delta", snap)
        self.assertEqual(snap["clipped_delta"], [])
        self.assertEqual(snap["clipped_delta_units"], [])
        self.assertTrue(snap["desired"])
        # Runtime still has full target.
        self.assertEqual(self.engine.scene_target, self.engine.desired)

    def test_full_clip_persists_sparse_delta_and_restores(self):
        # Unit cube at Y≈80; clip max_y=50 → all clipped into delta, desired empty.
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 50})
        self.engine.scene(scene_payload(request_id="tall"))
        self.assertEqual(self.engine.desired, {})
        self.assertGreater(self.engine.clipped_out_of_world, 0)
        delta, _ = self.engine._clipped_delta_maps()
        self.assertTrue(delta)
        restored = Engine(state_path=self.path)
        restored.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.assertEqual(restored.desired, restored.scene_target)
        self.assertTrue(restored.desired)

    def test_partial_clip_persists_sparse_delta_and_restores(self):
        """True partial clip: Desired and Delta both non-empty and disjoint.

        Axis map: SU +Z → MC +Y, so raise ``translated(..., z=…)`` for height.
        """
        from scene_fixtures import translated

        low = translated(0, 0, 0, "cube")  # MC Y≈80
        high = translated(0, 0, 40, "cube")  # MC Y≈120
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 100})
        self.engine.scene(scene_payload(
            request_id="partial",
            instances={"low": low, "high": high},
        ))
        self.assertTrue(self.engine.desired, "low cells should remain in Desired")
        delta, delta_units = self.engine._clipped_delta_maps()
        self.assertTrue(delta, "high cells should land in Clipped Delta")
        self.assertTrue(set(delta).isdisjoint(self.engine.desired))
        self.assertTrue(set(delta_units).issubset(set(delta)))
        self.assertGreater(self.engine.clipped_out_of_world, 0)
        snap = self._snap()
        self.assertTrue(snap["desired"])
        self.assertTrue(snap["clipped_delta"])
        self.assertNotIn("scene_target", snap)
        restored = Engine(state_path=self.path)
        self.assertTrue(restored.desired)
        rdelta, _ = restored._clipped_delta_maps()
        self.assertTrue(rdelta)
        self.assertTrue(set(rdelta).isdisjoint(restored.desired))
        restored.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.assertEqual(len(restored.desired), len(restored.scene_target))

    def test_partial_clip_undo_restart_expand_keeps_revoked(self):
        """Height shrink → Undo → restart → expand: clipped restores; revoked does not."""
        from scene_fixtures import translated

        low = translated(0, 0, 0, "cube")
        high = translated(0, 0, 40, "cube")
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.engine.scene(scene_payload(
            request_id="mix",
            instances={"low": low, "high": high},
        ))
        low_pos = next(p for p in self.engine.desired if p[1] < 100)
        high_pos = next(p for p in self.engine.scene_target if p[1] >= 100)
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 100})
        self.assertIn(low_pos, self.engine.desired)
        self.assertNotIn(high_pos, self.engine.desired)
        self.assertIn(high_pos, self.engine.scene_target)
        self.engine.undo({
            "session_id": "s",
            "positions": [list(low_pos)],
            "undo_id": "u-mix",
        })
        self.assertIn(low_pos, self.engine.revoked)
        self.assertNotIn(low_pos, self.engine.desired)
        restored = Engine(state_path=self.path)
        self.assertIn(low_pos, restored.revoked)
        self.assertIn(high_pos, restored.scene_target)
        restored.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.assertNotIn(low_pos, restored.desired)
        self.assertIn(high_pos, restored.desired)

    def test_overlap_delta_desired_sanitized_on_load(self):
        path = Path(self.tmp.name) / "overlap.json"
        path.write_text(
            json.dumps({
                "format": 1,
                "binding": {
                    "session_id": "s",
                    "world_id": "w",
                    "dimension": "minecraft:overworld",
                    "anchor": [0, 80, 0],
                },
                "desired": [[[0, 80, 0], "minecraft:stone"]],
                "clipped_delta": [
                    [[0, 80, 0], "minecraft:orange_concrete"],
                    [[0, 200, 0], "minecraft:white_concrete"],
                ],
                "revoked": [[0, 200, 0]],
                "build_min_y": -64,
                "build_max_y": 100,
            }),
            encoding="utf-8",
        )
        engine = Engine(state_path=path)
        self.assertEqual(engine.desired.get((0, 80, 0)), "minecraft:stone")
        self.assertNotIn((0, 200, 0), engine.scene_target)
        self.assertIn((0, 200, 0), engine.revoked)

    def test_height_shrink_expand_roundtrip_via_delta(self):
        self.engine.scene(scene_payload(request_id="h1"))
        full_target = dict(self.engine.scene_target)
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 50})
        self.assertEqual(self.engine.desired, {})
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.assertEqual(self.engine.desired, full_target)
        restored = Engine(state_path=self.path)
        restored.bind({**self.binding, "build_min_y": -64, "build_max_y": 50})
        restored.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.assertEqual(restored.desired, full_target)

    def test_legacy_scene_target_snapshot_still_loads(self):
        path = Path(self.tmp.name) / "legacy.json"
        path.write_text(
            json.dumps({
                "format": 1,
                "binding": {
                    "session_id": "s",
                    "world_id": "w",
                    "dimension": "minecraft:overworld",
                    "anchor": [0, 80, 0],
                },
                "desired": [[[1, 80, 0], "minecraft:stone"]],
                "desired_units": [[[1, 80, 0], "u0"]],
                "scene_target": [
                    [[1, 80, 0], "minecraft:stone"],
                    [[1, 200, 0], "minecraft:orange_concrete"],
                ],
                "scene_target_units": [
                    [[1, 80, 0], "u0"],
                    [[1, 200, 0], "u1"],
                ],
                "build_min_y": -64,
                "build_max_y": 100,
                "clipped_out_of_world": 1,
            }),
            encoding="utf-8",
        )
        engine = Engine(state_path=path)
        self.assertEqual(engine.desired, {(1, 80, 0): "minecraft:stone"})
        self.assertEqual(
            engine.scene_target,
            {
                (1, 80, 0): "minecraft:stone",
                (1, 200, 0): "minecraft:orange_concrete",
            },
        )
        # Next durable write upgrades to clipped_delta form.
        engine.bind({
            "session_id": "s",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 100,
            "owned": [],
        })
        snap = json.loads(path.read_text(encoding="utf-8"))
        self.assertNotIn("scene_target", snap)
        self.assertTrue(snap.get("clipped_delta"))

    def test_undo_revoked_not_in_delta_after_restart(self):
        self.engine.scene(scene_payload(request_id="u1"))
        pos = next(iter(self.engine.desired))
        self.engine.undo({
            "session_id": "s",
            "positions": [list(pos)],
            "undo_id": "undo-1",
        })
        self.assertIn(pos, self.engine.revoked)
        self.assertNotIn(pos, self.engine.desired)
        self.assertNotIn(pos, self.engine.scene_target)
        restored = Engine(state_path=self.path)
        self.assertIn(pos, restored.revoked)
        self.assertNotIn(pos, restored.desired)
        self.assertNotIn(pos, restored.scene_target)
        delta, _ = restored._clipped_delta_maps()
        self.assertNotIn(pos, delta)

    def test_clear_revoked_and_illegal_material_sanitize(self):
        path = Path(self.tmp.name) / "bad.json"
        path.write_text(
            json.dumps({
                "format": 1,
                "binding": {
                    "session_id": "s",
                    "world_id": "w",
                    "dimension": "minecraft:overworld",
                    "anchor": [0, 80, 0],
                },
                "desired": [[[0, 80, 0], "minecraft:stone"]],
                "clipped_delta": [[[0, 200, 0], "minecraft:tnt"]],
                "build_min_y": -64,
                "build_max_y": 100,
            }),
            encoding="utf-8",
        )
        engine = Engine(state_path=path)
        self.assertNotIn((0, 200, 0), engine.scene_target)
        self.assertEqual(engine.desired.get((0, 80, 0)), "minecraft:stone")

    def test_bak_promote_preserves_clipped_delta(self):
        self.engine.bind({**self.binding, "build_max_y": 50})
        self.engine.scene(scene_payload(request_id="bak"))
        self.assertTrue(self.engine.scene_target)
        bak = self.path.with_name(self.path.name + ".bak")
        self.assertTrue(bak.exists())
        self.path.write_text("{not-json", encoding="utf-8")
        restored = Engine(state_path=self.path)
        self.assertTrue(restored.scene_target)
        self.assertGreater(restored.clipped_out_of_world, 0)

    def test_receipt_recovery_preserves_owned_revoked_revision(self):
        """History with Owned/Revoked survives receipt recovery + rebind."""
        self.engine.scene(scene_payload(request_id="hist"))
        pos = next(iter(self.engine.desired))
        self.engine.acknowledged[pos] = self.engine.desired[pos]
        self.engine.revoked.add((9, 80, 9))
        rev = self.engine.revision
        owned = dict(self.engine.acknowledged)
        revoked = set(self.engine.revoked)
        real = Engine.persist_scene_job.__get__(self.engine, Engine)

        def boom(job=None):
            if job is not None and job.get("state") in ("complete", "failed"):
                raise OSError("injected append failure")
            return real(job)

        with patch.object(self.engine, "persist_scene_job", side_effect=boom):
            with self.assertRaises(Conflict) as ctx:
                self.engine.scene_direct(scene_payload(
                    request_id="boom",
                    base_revision=self.engine.revision,
                    replace=False,
                    block="minecraft:orange_concrete",
                ))
        self.assertEqual(ctx.exception.code, RECOVERY_REQUIRED)
        self.assertGreaterEqual(self.engine.revision, rev)
        for p, block in owned.items():
            self.assertEqual(self.engine.acknowledged.get(p), block)
        self.assertTrue(revoked <= self.engine.revoked)
        self.engine.bind({**self.binding, "owned": [
            {"pos": list(p), "block": b} for p, b in owned.items()
        ]})
        self.assertIsNone(self.engine.recovery_error)
        self.assertTrue(self.engine.desired)

    def test_append_blocked_status_and_rebind_after_repair(self):
        self.engine.scene(scene_payload(request_id="ab"))
        self.engine.store.append_blocked = True
        status = self.engine.status()
        self.assertTrue(status["wal_append_blocked"])
        self.engine.store.repair_wal_tail()
        self.assertFalse(self.engine.store.append_blocked)
        self.engine.bind({**self.binding, "owned": []})
        self.engine.scene_direct(scene_payload(
            request_id="ab2",
            base_revision=self.engine.revision,
            replace=False,
        ))
        self.assertEqual(self.engine.scene_job["state"], "complete")
        self.assertFalse(self.engine.status()["wal_append_blocked"])


if __name__ == "__main__":
    unittest.main()
