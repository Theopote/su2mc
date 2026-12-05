"""Phase 2.2.4b scene timing baseline, material matrix, and cache/oracle checks."""
import copy
import json
import os
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.engine import Engine
from scene_fixtures import (
    ALL_FIXTURES,
    fixture_a_single_volume,
    fixture_c_repeated_parts,
    fixture_medium_campus,
    fixture_large_campus,
    full_scene_oracle,
    scene_payload,
    translated,
)


PERF_KEYS = (
    "scene_ms",
    "scene_validate_ms",
    "scene_diff_ms",
    "geometry_hash_ms",
    "voxelize_ms",
    "material_map_ms",
    "contribution_merge_ms",
    "requeue_ms",
    "scene_storage_ms",
)


def bind_engine(path=None, session="scene"):
    engine = Engine(state_path=path)
    engine.bind({
        "session_id": session,
        "world_id": "w",
        "dimension": "minecraft:overworld",
        "anchor": [0, 80, 0],
        "owned": [],
    })
    return engine


def capture_perf(engine):
    return {key: engine.perf.get(key, 0) for key in PERF_KEYS} | {
        "recomputed_instances": engine.perf.get("recomputed_instances", 0),
        "cached_instances": engine.perf.get("cached_instances", 0),
        "mesh_count": engine.perf.get("mesh_count", 0),
        "instance_count": engine.perf.get("instance_count", 0),
        "triangle_count": engine.perf.get("triangle_count", 0),
        "contribution_cells": engine.perf.get("contribution_cells", 0),
        "target_blocks": engine.perf.get("target_blocks", 0),
        "geometry_hash_misses": engine.perf.get("geometry_hash_misses", 0),
        "material_cache_hits": engine.perf.get("material_cache_hits", 0),
        "material_cache_misses": engine.perf.get("material_cache_misses", 0),
        "voxel_probe_cells": engine.perf.get("voxel_probe_cells", 0),
        "revision": engine.revision,
    }


def drain_acks(engine, session, limit=500):
    for _ in range(limit):
        batch = engine.batch(session)
        if batch.get("type") != "batch":
            return
        engine.ack({
            "session_id": session,
            "batch_id": batch["batch_id"],
            "results": ["ok"] * len(batch["operations"]),
        })
    raise AssertionError("ACK drain did not converge")


class ScenePerformanceTests(unittest.TestCase):
    def test_fixture_operation_matrix(self):
        rows = []
        for factory in ALL_FIXTURES:
            fixture = factory()
            with tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / "core-state.json"
                engine = bind_engine(path)
                session = "scene"
                req = 0

                def run(label, **overrides):
                    nonlocal req
                    req += 1
                    payload = scene_payload(
                        session, req, engine.revision, fixture, **overrides
                    )
                    started = time.perf_counter()
                    engine.scene(payload)
                    wall_ms = (time.perf_counter() - started) * 1000.0
                    sample = capture_perf(engine)
                    sample.update({
                        "fixture": fixture["name"],
                        "op": label,
                        "wall_ms": round(wall_ms, 3),
                    })
                    rows.append(sample)
                    return sample

                first = run("first_generate")
                original_desired = dict(engine.desired)
                self.assertGreater(first["recomputed_instances"], 0)
                self.assertEqual(first["cached_instances"], 0)

                repeat = run("noop_repeat")
                self.assertEqual(repeat["recomputed_instances"], 0)
                self.assertGreaterEqual(repeat["cached_instances"], first["instance_count"])
                self.assertEqual(repeat["geometry_hash_misses"], 0)

                moved = copy.deepcopy(fixture["instances"])
                first_key = next(iter(moved))
                matrix = list(moved[first_key]["transform"])
                matrix[3] = float(matrix[3]) + 2.0
                moved[first_key] = {**moved[first_key], "transform": matrix}
                move_sample = run("move_instance", instances=moved, replace=False, meshes={})
                self.assertEqual(move_sample["recomputed_instances"], 1)
                self.assertEqual(
                    engine.desired,
                    full_scene_oracle(
                        session,
                        {"meshes": engine.meshes, "instances": engine.instances},
                        scale=engine.settings[0],
                        origin=list(engine.settings[1]),
                        mode="single",
                    ),
                )

                rotated = copy.deepcopy(moved)
                rot = list(rotated[first_key]["transform"])
                rot[0], rot[2], rot[8], rot[10] = 0.0, 1.0, -1.0, 0.0
                rotated[first_key] = {**rotated[first_key], "transform": rot}
                run("rotate_instance", instances=rotated, replace=False, meshes={})

                added = copy.deepcopy(rotated)
                added["extra"] = translated(10, 0, 10, next(iter(fixture["meshes"])))
                run("add_instance", instances=added, replace=False, meshes={})

                deleted = {k: v for k, v in added.items() if k != "extra"}
                run("delete_instance", instances=deleted, deleted=["extra"], replace=False, meshes={})

                shared_id = next(iter(fixture["meshes"]))
                referenced = sum(1 for inst in deleted.values() if inst["mesh_id"] == shared_id)
                mutated = copy.deepcopy(engine.meshes[shared_id])
                mutated["vertices"] = [
                    [v[0] * 1.05, v[1], v[2]] for v in mutated["vertices"]
                ]
                mesh_sample = run(
                    "edit_shared_mesh",
                    meshes={shared_id: mutated},
                    instances=deleted,
                    replace=False,
                )
                self.assertEqual(mesh_sample["recomputed_instances"], referenced)

                # Pure material ops must keep current geometry (engine meshes), not fixture originals.
                stable_meshes = copy.deepcopy(engine.meshes)
                colored = copy.deepcopy(stable_meshes)
                colored[shared_id] = {
                    **colored[shared_id],
                    "colors": [[200, 40, 40]] * len(colored[shared_id]["triangles"]),
                }
                before_blocks = set(engine.desired.values())
                material = run(
                    "mesh_colors_material",
                    meshes=colored,
                    instances=deleted,
                    mode="color",
                    palette=["concrete", "terracotta", "wool"],
                    replace=True,
                )
                self.assertEqual(material["recomputed_instances"], 0)
                self.assertNotEqual(set(engine.desired.values()), before_blocks)

                palette_only = run(
                    "palette_change",
                    meshes=colored,
                    instances=deleted,
                    mode="color",
                    palette=["concrete", "terracotta", "wool", "glass"],
                    replace=True,
                )
                self.assertEqual(palette_only["recomputed_instances"], 0)

                block_only = run(
                    "default_block_change",
                    meshes=colored,
                    instances=deleted,
                    mode="color",
                    palette=["concrete", "terracotta", "wool"],
                    block="minecraft:orange_concrete",
                    replace=True,
                )
                self.assertEqual(block_only["recomputed_instances"], 0)

                mode_flip = run(
                    "mode_to_single",
                    meshes=colored,
                    instances=deleted,
                    mode="single",
                    block="minecraft:yellow_concrete",
                    replace=True,
                )
                self.assertEqual(mode_flip["recomputed_instances"], 0)
                self.assertTrue(all(v == "minecraft:yellow_concrete" for v in engine.desired.values()))

                inst_colored = copy.deepcopy(deleted)
                first_inst = next(iter(inst_colored))
                inst_colored[first_inst] = {
                    **inst_colored[first_inst],
                    "color": [40, 180, 80],
                }
                plain_meshes = {
                    mid: {k: v for k, v in mesh.items() if k != "colors"}
                    for mid, mesh in colored.items()
                }
                instance_color = run(
                    "instance_color",
                    meshes=plain_meshes,
                    instances=inst_colored,
                    mode="color",
                    palette=["concrete", "wool"],
                    replace=True,
                )
                self.assertEqual(instance_color["recomputed_instances"], 0)

                exclude_sample = run(
                    "exclude_list",
                    meshes=plain_meshes,
                    instances=inst_colored,
                    mode="color",
                    palette=["concrete", "wool"],
                    exclude=["falling"],
                    replace=True,
                )
                self.assertEqual(exclude_sample["recomputed_instances"], 0)

                scaled = run(
                    "change_scale",
                    meshes=plain_meshes,
                    instances=deleted,
                    scale=1.25,
                    mode="single",
                    replace=True,
                )
                self.assertGreater(scaled["recomputed_instances"], 0)

                restored = run(
                    "restore_original",
                    meshes=fixture["meshes"],
                    instances=fixture["instances"],
                    scale=1,
                    mode="single",
                    replace=True,
                )
                self.assertEqual(engine.desired, original_desired)
                self.assertEqual(restored["target_blocks"], first["target_blocks"])

        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        out_path = out_dir / "scene-baseline-latest.json"
        out_path.write_text(json.dumps(rows, indent=2), encoding="utf-8")
        self.assertTrue(out_path.is_file())
        if os.environ.get("SU2MC_SCENE_WRITE_DOCS") == "1":
            self._write_docs(rows, "phase224-scene-baseline.md", "2.2.4a/b small fixtures")

    def test_medium_campus_baseline(self):
        fixture = fixture_medium_campus()
        rows = []
        with tempfile.TemporaryDirectory() as tmp:
            engine = bind_engine(Path(tmp) / "core-state.json")
            req = 0

            def run(label, **overrides):
                nonlocal req
                req += 1
                started = time.perf_counter()
                engine.scene(scene_payload("scene", req, engine.revision, fixture, **overrides))
                sample = capture_perf(engine)
                sample.update({
                    "fixture": fixture["name"],
                    "op": label,
                    "wall_ms": round((time.perf_counter() - started) * 1000.0, 3),
                })
                rows.append(sample)
                return sample

            first = run("first_generate")
            self.assertGreaterEqual(first["target_blocks"], 10_000)
            noop = run("noop_repeat")
            self.assertEqual(noop["recomputed_instances"], 0)
            moved = copy.deepcopy(fixture["instances"])
            key = next(iter(moved))
            matrix = list(moved[key]["transform"])
            matrix[3] += 1.0
            moved[key] = {**moved[key], "transform": matrix}
            move = run("move_instance", instances=moved, replace=False, meshes={})
            self.assertEqual(move["recomputed_instances"], 1)

        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        (out_dir / "scene-medium-baseline-latest.json").write_text(
            json.dumps(rows, indent=2), encoding="utf-8"
        )
        if os.environ.get("SU2MC_SCENE_WRITE_DOCS") == "1":
            self._write_docs(rows, "phase224b-scene-baseline.md", "2.2.4b medium campus")

        if os.environ.get("SU2MC_SCENE_LARGE") == "1":
            large = fixture_large_campus()
            with tempfile.TemporaryDirectory() as tmp:
                engine = bind_engine(Path(tmp) / "core-state.json")
                engine.scene(scene_payload("scene", 1, 0, large))
                self.assertGreaterEqual(engine.perf.get("target_blocks", 0), 50_000)

    def _write_docs(self, rows, filename, title):
        report = Path(__file__).resolve().parents[2] / "docs" / filename
        lines = [
            f"# Phase {title} scene performance baseline\n\n",
            "Measured through real `Engine.scene()`.\n\n",
            "| fixture | op | wall_ms | scene_ms | validate | diff | hash | voxelize | "
            "material | merge | requeue | storage | recomputed | cached | hash_miss | "
            "mat_hit | mat_miss | probes | targets |\n",
            "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n",
        ]
        for row in rows:
            lines.append(
                f"| {row['fixture']} | {row['op']} | {row['wall_ms']} | {row.get('scene_ms', 0)} | "
                f"{row.get('scene_validate_ms', 0)} | {row.get('scene_diff_ms', 0)} | "
                f"{row.get('geometry_hash_ms', 0)} | {row.get('voxelize_ms', 0)} | "
                f"{row.get('material_map_ms', 0)} | {row.get('contribution_merge_ms', 0)} | "
                f"{row.get('requeue_ms', 0)} | {row.get('scene_storage_ms', 0)} | "
                f"{row.get('recomputed_instances', 0)} | {row.get('cached_instances', 0)} | "
                f"{row.get('geometry_hash_misses', 0)} | {row.get('material_cache_hits', 0)} | "
                f"{row.get('material_cache_misses', 0)} | {row.get('voxel_probe_cells', 0)} | "
                f"{row.get('target_blocks', 0)} |\n"
            )
        lines.append(
            "\nDefault unittest writes `.su2mc/*-baseline-latest.json` only. "
            "Set `SU2MC_SCENE_WRITE_DOCS=1` to refresh docs. "
            "`SU2MC_SCENE_LARGE=1` adds the large campus.\n"
        )
        report.write_text("".join(lines), encoding="utf-8")

    def test_scene_batch_ack_edit_flow(self):
        fixture = fixture_a_single_volume()
        with tempfile.TemporaryDirectory() as tmp:
            engine = bind_engine(Path(tmp) / "core-state.json")
            engine.scene(scene_payload("scene", 1, 0, fixture))
            drain_acks(engine, "scene")
            self.assertEqual(engine.desired, engine.acknowledged)
            moved = copy.deepcopy(fixture["instances"])
            matrix = list(moved["main"]["transform"])
            matrix[3] = 3.0
            moved["main"] = {**moved["main"], "transform": matrix}
            engine.scene(scene_payload(
                "scene", 2, engine.revision, fixture,
                instances=moved, replace=False, meshes={},
            ))
            ops = []
            while True:
                batch = engine.batch("scene")
                if batch.get("type") != "batch":
                    break
                ops.extend(batch["operations"])
                engine.ack({
                    "session_id": "scene",
                    "batch_id": batch["batch_id"],
                    "results": ["ok"] * len(batch["operations"]),
                })
            self.assertTrue(any(op.get("op") == "release" for op in ops))
            self.assertTrue(any(op.get("op") == "set" for op in ops))
            self.assertEqual(engine.desired, engine.acknowledged)

    def test_mesh_hash_cache_skips_unchanged(self):
        fixture = fixture_c_repeated_parts()
        engine = bind_engine()
        engine.scene(scene_payload("scene", 1, 0, fixture))
        first_misses = engine.perf.get("geometry_hash_misses", 0)
        self.assertGreater(first_misses, 0)
        engine.scene(scene_payload("scene", 2, engine.revision, fixture))
        self.assertEqual(engine.perf.get("geometry_hash_misses", 0), 0)
        self.assertEqual(engine.perf.get("recomputed_instances", 0), 0)

    def test_material_cache_invalidates_on_palette(self):
        fixture = fixture_a_single_volume()
        meshes = copy.deepcopy(fixture["meshes"])
        meshes["vol"] = {
            **meshes["vol"],
            "colors": [[210, 40, 40]] * len(meshes["vol"]["triangles"]),
        }
        engine = bind_engine()
        engine.scene(scene_payload(
            "scene", 1, 0, fixture, meshes=meshes, mode="color",
            palette=["concrete", "wool"],
        ))
        self.assertEqual(engine.perf.get("recomputed_instances"), 1)
        engine.scene(scene_payload(
            "scene", 2, engine.revision, fixture, meshes=meshes, mode="color",
            palette=["concrete", "wool"],
        ))
        self.assertEqual(engine.perf.get("recomputed_instances"), 0)
        self.assertGreater(engine.perf.get("material_cache_hits", 0), 0)
        before = dict(engine.desired)
        engine.scene(scene_payload(
            "scene", 3, engine.revision, fixture, meshes=meshes, mode="color",
            palette=["terracotta"],
        ))
        self.assertEqual(engine.perf.get("recomputed_instances"), 0)
        # Palette change must rematch; misses expected for new key space.
        self.assertGreater(engine.perf.get("material_cache_misses", 0), 0)
        self.assertNotEqual(engine.desired, before)

    def test_large_triangle_budget_and_mid_cancel(self):
        edge = 80
        mesh = {
            "vertices": [[0, 0, 0], [edge, 0, 0], [0, edge, 0]],
            "triangles": [[0, 1, 2]],
        }
        with tempfile.TemporaryDirectory() as tmp:
            engine = bind_engine(Path(tmp) / "core-state.json")
            with patch("su2mc_core.engine.MAX_VOXEL_WORK", 200):
                with self.assertRaisesRegex(ValueError, "work limit|contribution limit"):
                    engine.scene(scene_payload(
                        "scene", 1, 0,
                        {"meshes": {"big": mesh}, "instances": {"a": translated(0, 0, 0, "big")}},
                    ))

        cancel = threading.Event()
        errors = []

        def worker():
            try:
                engine = bind_engine()
                big = {
                    "meshes": {
                        "big": {
                            "vertices": [[0, 0, 0], [120, 0, 0], [0, 120, 0]],
                            "triangles": [[0, 1, 2]],
                        }
                    },
                    "instances": {"a": translated(0, 0, 0, "big")},
                }
                engine.scene(scene_payload("scene", 1, 0, big), cancel=cancel)
            except Exception as exc:
                errors.append(exc)

        thread = threading.Thread(target=worker)
        thread.start()
        time.sleep(0.01)
        cancel.set()
        thread.join(timeout=30)
        self.assertFalse(thread.is_alive())
        self.assertTrue(errors)
        self.assertRegex(str(errors[0]), "cancelled|work limit|timed out")

    def test_cache_hit_counts_on_noop(self):
        fixture = fixture_a_single_volume()
        engine = bind_engine()
        engine.scene(scene_payload("scene", 1, 0, fixture))
        engine.scene(scene_payload("scene", 2, engine.revision, fixture))
        self.assertEqual(engine.perf.get("recomputed_instances"), 0)
        self.assertGreaterEqual(engine.perf.get("cached_instances"), 1)


class AckBaselineGuardTests(unittest.TestCase):
    def test_ack_baseline_defaults_unchanged(self):
        source = (Path(__file__).resolve().parent / "test_perf_baseline.py").read_text(
            encoding="utf-8"
        )
        self.assertIn("counts = [10_000, 100_000]", source)
        self.assertIn('SU2MC_PERF_LARGE") == "1"', source)
        self.assertIn("counts.append(500_000)", source)

    def test_syncbridge_recovery_priority(self):
        bridge = (
            Path(__file__).resolve().parents[2]
            / "mc-mod"
            / "src"
            / "main"
            / "java"
            / "com"
            / "su2mc"
            / "SyncBridge.java"
        ).read_text(encoding="utf-8")
        self.assertIn("handleCoreRecoveryFailure", bridge)
        self.assertIn("RECOVERY_REQUIRED", bridge)
        self.assertLess(
            bridge.index("handleCoreRecoveryFailure(detail)"),
            bridge.index('path.equals("/v1/payload/part")'),
        )


if __name__ == "__main__":
    unittest.main()
