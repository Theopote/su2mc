"""Phase 2.2.4a scene timing baseline + edit/material operation matrix."""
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


def bind_engine(path, session="scene"):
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
        "revision": engine.revision,
    }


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
                self.assertGreater(first["recomputed_instances"], 0)
                self.assertEqual(first["cached_instances"], 0)
                self.assertGreater(first["scene_ms"], 0)

                repeat = run("noop_repeat")
                self.assertEqual(repeat["recomputed_instances"], 0)
                self.assertGreaterEqual(repeat["cached_instances"], first["instance_count"])
                self.assertLess(repeat["voxelize_ms"], first["voxelize_ms"] + 1.0)

                moved = copy.deepcopy(fixture["instances"])
                first_key = next(iter(moved))
                matrix = list(moved[first_key]["transform"])
                matrix[3] = float(matrix[3]) + 2.0
                moved[first_key] = {**moved[first_key], "transform": matrix}
                move_sample = run("move_instance", instances=moved, replace=False, meshes={})
                self.assertGreaterEqual(move_sample["recomputed_instances"], 1)

                rotated = copy.deepcopy(moved)
                rot = list(rotated[first_key]["transform"])
                # 90° around Y: swap X/Z basis.
                rot[0], rot[2], rot[8], rot[10] = 0.0, 1.0, -1.0, 0.0
                rotated[first_key] = {**rotated[first_key], "transform": rot}
                run("rotate_instance", instances=rotated, replace=False, meshes={})

                added = copy.deepcopy(rotated)
                added["extra"] = translated(10, 0, 10, next(iter(fixture["meshes"])))
                add_sample = run("add_instance", instances=added, replace=False, meshes={})
                self.assertGreaterEqual(add_sample["instance_count"], first["instance_count"])

                deleted = {k: v for k, v in added.items() if k != "extra"}
                run("delete_instance", instances=deleted, deleted=["extra"], replace=False, meshes={})

                shared_id = next(iter(fixture["meshes"]))
                mutated = copy.deepcopy(fixture["meshes"][shared_id])
                mutated["vertices"] = [
                    [v[0] * 1.05, v[1], v[2]] for v in mutated["vertices"]
                ]
                mesh_sample = run(
                    "edit_shared_mesh",
                    meshes={shared_id: mutated},
                    instances=deleted,
                    replace=False,
                )
                self.assertGreater(mesh_sample["recomputed_instances"], 0)

                colored_meshes = copy.deepcopy(fixture["meshes"])
                colored_meshes[shared_id] = {
                    **colored_meshes[shared_id],
                    "colors": [[200, 40, 40]] * len(colored_meshes[shared_id]["triangles"]),
                }
                material = run(
                    "single_component_material",
                    meshes=colored_meshes,
                    instances=deleted,
                    mode="color",
                    palette=["concrete", "terracotta", "wool"],
                    replace=True,
                )
                # Observe whether material-only change recomputed voxels (no algorithm change this phase).
                material["material_skipped_voxelize"] = material["recomputed_instances"] == 0

                global_mat = run(
                    "global_material",
                    meshes=colored_meshes,
                    instances=deleted,
                    mode="color",
                    palette=["concrete", "terracotta", "wool", "glass"],
                    block="minecraft:orange_concrete",
                    replace=True,
                )
                global_mat["material_skipped_voxelize"] = global_mat["recomputed_instances"] == 0

                scaled = run(
                    "change_scale",
                    meshes=colored_meshes,
                    instances=deleted,
                    scale=1.25,
                    mode="color",
                    palette=["concrete", "terracotta", "wool"],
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
                self.assertEqual(restored["target_blocks"], first["target_blocks"])

        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        out_path = out_dir / "scene-baseline-latest.json"
        out_path.write_text(json.dumps(rows, indent=2), encoding="utf-8")
        self.assertTrue(out_path.is_file())

        if os.environ.get("SU2MC_SCENE_WRITE_DOCS") == "1":
            self._write_docs(rows)

    def _write_docs(self, rows):
        report = Path(__file__).resolve().parents[2] / "docs" / "phase224-scene-baseline.md"
        lines = [
            "# Phase 2.2.4a scene performance baseline\n\n",
            "Measured through real `Engine.scene()` on fixtures A–D. "
            "Material ops record whether voxelization was skipped (`material_skipped_voxelize`); "
            "this phase observes current behavior only.\n\n",
            "| fixture | op | wall_ms | scene_ms | validate | diff | hash | voxelize | "
            "material | merge | requeue | storage | recomputed | cached | meshes | instances | "
            "triangles | contrib | targets |\n",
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
                f"{row.get('mesh_count', 0)} | {row.get('instance_count', 0)} | "
                f"{row.get('triangle_count', 0)} | {row.get('contribution_cells', 0)} | "
                f"{row.get('target_blocks', 0)} |\n"
            )
        material_notes = [
            row for row in rows
            if row["op"] in ("single_component_material", "global_material")
        ]
        lines.append("\n## Material voxelize observation\n\n")
        for row in material_notes:
            skipped = row.get("material_skipped_voxelize")
            lines.append(
                f"- `{row['fixture']}` / `{row['op']}`: "
                f"recomputed={row.get('recomputed_instances', 0)}, "
                f"skipped_voxelize={skipped}\n"
            )
        lines.append(
            "\nDefault unittest writes `.su2mc/scene-baseline-latest.json` only. "
            "Set `SU2MC_SCENE_WRITE_DOCS=1` to refresh this document.\n"
        )
        report.write_text("".join(lines), encoding="utf-8")

    def test_large_triangle_budget_and_cancel(self):
        # Coarse span product exceeds a lowered budget — assert scene refuses without hanging.
        edge = 80
        mesh = {
            "vertices": [[0, 0, 0], [edge, 0, 0], [0, edge, 0]],
            "triangles": [[0, 1, 2]],
        }
        span = edge * edge
        self.assertGreater(span, 200)
        with tempfile.TemporaryDirectory() as tmp:
            engine = bind_engine(Path(tmp) / "core-state.json")
            with patch("su2mc_core.engine.MAX_VOXEL_WORK", 200):
                with self.assertRaisesRegex(ValueError, "work limit|contribution limit"):
                    engine.scene(scene_payload(
                        "scene",
                        1,
                        0,
                        {"meshes": {"big": mesh}, "instances": {"a": translated(0, 0, 0, "big")}},
                        scale=1,
                    ))

        with tempfile.TemporaryDirectory() as tmp:
            engine = bind_engine(Path(tmp) / "core-state.json")
            cancel = threading.Event()
            cancel.set()
            with self.assertRaisesRegex(ValueError, "cancelled"):
                engine.scene(
                    scene_payload(
                        "scene",
                        1,
                        0,
                        fixture_a_single_volume(),
                    ),
                    cancel=cancel,
                )

    def test_cache_hit_counts_on_noop(self):
        fixture = fixture_a_single_volume()
        with tempfile.TemporaryDirectory() as tmp:
            engine = bind_engine(Path(tmp) / "core-state.json")
            engine.scene(scene_payload("scene", 1, 0, fixture))
            engine.scene(scene_payload("scene", 2, engine.revision, fixture))
            self.assertEqual(engine.perf.get("recomputed_instances"), 0)
            self.assertGreaterEqual(engine.perf.get("cached_instances"), 1)
            self.assertGreaterEqual(engine.metrics.get("cached_instances", 0), 1)


class AckBaselineGuardTests(unittest.TestCase):
    def test_ack_baseline_defaults_unchanged(self):
        # Guard T12: CI default still measures 10k/100k; 500k stays opt-in.
        source = (Path(__file__).resolve().parent / "test_perf_baseline.py").read_text(
            encoding="utf-8"
        )
        self.assertIn("counts = [10_000, 100_000]", source)
        self.assertIn('SU2MC_PERF_LARGE") == "1"', source)
        self.assertIn("counts.append(500_000)", source)

    def test_syncbridge_recovery_409_disables_automatic_connect(self):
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
        self.assertIn('detail.contains("Core recovery failed")', bridge)
        self.assertIn("automaticConnect=false", bridge)
        self.assertIn("Core 恢复失败，请通过面板重新绑定并同步选择", bridge)


if __name__ == "__main__":
    unittest.main()
