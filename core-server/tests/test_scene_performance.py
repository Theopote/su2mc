"""Phase 2.2.4c scene baselines, hash-commit safety, material LRU, and oracle checks."""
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
    estimate_scene_memory_bytes,
    fixture_a_single_volume,
    fixture_c_repeated_parts,
    fixture_high_triangle_shared,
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
        "geometry_hash_hits": engine.perf.get("geometry_hash_hits", 0),
        "geometry_hash_computes": engine.perf.get("geometry_hash_computes", 0),
        "geometry_hash_changed": engine.perf.get("geometry_hash_changed", 0),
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
                self.assertEqual(repeat["geometry_hash_changed"], 0)
                self.assertGreater(repeat["geometry_hash_hits"], 0)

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

    def _run_campus_matrix(self, fixture, include_color=True):
        rows = []
        memory = {}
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
            memory = estimate_scene_memory_bytes(engine)
            noop = run("noop_repeat")
            self.assertEqual(noop["recomputed_instances"], 0)

            moved = copy.deepcopy(fixture["instances"])
            key = next(iter(moved))
            matrix = list(moved[key]["transform"])
            matrix[3] += 1.0
            moved[key] = {**moved[key], "transform": matrix}
            move = run("move_instance", instances=moved, replace=False, meshes={})
            self.assertEqual(move["recomputed_instances"], 1)
            self.assertEqual(
                engine.desired,
                full_scene_oracle(
                    "scene",
                    {"meshes": engine.meshes, "instances": engine.instances},
                    scale=engine.settings[0],
                    origin=list(engine.settings[1]),
                ),
            )

            # Delete one overlapping wall/window-style instance if present.
            delete_key = next(
                (k for k in moved if k.startswith("wall-") or k.startswith("win-") or k == key),
                key,
            )
            after_delete = {k: v for k, v in moved.items() if k != delete_key}
            run("delete_instance", instances=after_delete, deleted=[delete_key], replace=False, meshes={})

            shared_id = next(iter(fixture["meshes"]))
            mutated = copy.deepcopy(engine.meshes[shared_id])
            mutated["vertices"] = [[v[0] * 1.02, v[1], v[2]] for v in mutated["vertices"]]
            refs = sum(1 for inst in after_delete.values() if inst["mesh_id"] == shared_id)
            shared = run(
                "edit_shared_mesh",
                meshes={shared_id: mutated},
                instances=after_delete,
                replace=False,
            )
            self.assertEqual(shared["recomputed_instances"], refs)
            self.assertEqual(
                engine.desired,
                full_scene_oracle(
                    "scene",
                    {"meshes": engine.meshes, "instances": engine.instances},
                    scale=engine.settings[0],
                    origin=list(engine.settings[1]),
                ),
            )

            if include_color:
                colored = copy.deepcopy(engine.meshes)
                for mid, mesh in colored.items():
                    colored[mid] = {
                        **mesh,
                        "colors": [[200, 60, 60]] * len(mesh["triangles"]),
                    }
                before = set(engine.desired.values())
                mat = run(
                    "pure_material",
                    meshes=colored,
                    instances=after_delete,
                    mode="color",
                    palette=["concrete", "terracotta", "wool"],
                    replace=True,
                )
                self.assertEqual(mat["recomputed_instances"], 0)
                self.assertNotEqual(set(engine.desired.values()), before)
                palette = run(
                    "palette_change",
                    meshes=colored,
                    instances=after_delete,
                    mode="color",
                    palette=["concrete", "glass"],
                    replace=True,
                )
                self.assertEqual(palette["recomputed_instances"], 0)
                global_mat = run(
                    "global_material",
                    meshes=colored,
                    instances=after_delete,
                    mode="single",
                    block="minecraft:orange_concrete",
                    replace=True,
                )
                self.assertEqual(global_mat["recomputed_instances"], 0)
        return rows, memory, first

    def test_medium_campus_baseline(self):
        fixture = fixture_medium_campus()
        rows, memory, first = self._run_campus_matrix(fixture, include_color=True)
        self.assertGreaterEqual(first["target_blocks"], 10_000)
        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        (out_dir / "scene-medium-baseline-latest.json").write_text(
            json.dumps({"rows": rows, "memory": memory}, indent=2), encoding="utf-8"
        )
        if os.environ.get("SU2MC_SCENE_WRITE_DOCS") == "1":
            out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
            large_path = out_dir / "scene-large-baseline-latest.json"
            large_rows = None
            large_mem = None
            if large_path.exists():
                payload = json.loads(large_path.read_text(encoding="utf-8"))
                large_rows = payload.get("rows")
                large_mem = payload.get("memory")
            self._write_phase224c_docs(rows, memory, large_rows, large_mem)

    def test_large_campus_baseline(self):
        if os.environ.get("SU2MC_SCENE_LARGE") != "1":
            self.skipTest("Set SU2MC_SCENE_LARGE=1 for large campus matrix")
        fixture = fixture_large_campus()
        rows, memory, first = self._run_campus_matrix(fixture, include_color=True)
        self.assertGreaterEqual(first["target_blocks"], 50_000)
        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        (out_dir / "scene-large-baseline-latest.json").write_text(
            json.dumps({"rows": rows, "memory": memory}, indent=2), encoding="utf-8"
        )
        if os.environ.get("SU2MC_SCENE_WRITE_DOCS") == "1":
            medium_path = out_dir / "scene-medium-baseline-latest.json"
            medium_rows = None
            medium_mem = None
            if medium_path.exists():
                payload = json.loads(medium_path.read_text(encoding="utf-8"))
                medium_rows = payload.get("rows", payload)
                medium_mem = payload.get("memory")
            self._write_phase224c_docs(medium_rows or [], medium_mem or {}, rows, memory)

    def _write_docs(self, rows, filename, title):
        report = Path(__file__).resolve().parents[2] / "docs" / filename
        lines = [
            f"# Phase {title} scene performance baseline\n\n",
            "Measured through real `Engine.scene()`.\n\n",
            "| fixture | op | wall_ms | scene_ms | validate | diff | hash | voxelize | "
            "material | merge | requeue | storage | recomputed | cached | hash_hit | "
            "hash_compute | hash_changed | mat_hit | mat_miss | probes | targets |\n",
            "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n",
        ]
        for row in rows:
            lines.append(
                f"| {row['fixture']} | {row['op']} | {row['wall_ms']} | {row.get('scene_ms', 0)} | "
                f"{row.get('scene_validate_ms', 0)} | {row.get('scene_diff_ms', 0)} | "
                f"{row.get('geometry_hash_ms', 0)} | {row.get('voxelize_ms', 0)} | "
                f"{row.get('material_map_ms', 0)} | {row.get('contribution_merge_ms', 0)} | "
                f"{row.get('requeue_ms', 0)} | {row.get('scene_storage_ms', 0)} | "
                f"{row.get('recomputed_instances', 0)} | {row.get('cached_instances', 0)} | "
                f"{row.get('geometry_hash_hits', 0)} | {row.get('geometry_hash_computes', 0)} | "
                f"{row.get('geometry_hash_changed', 0)} | {row.get('material_cache_hits', 0)} | "
                f"{row.get('material_cache_misses', 0)} | {row.get('voxel_probe_cells', 0)} | "
                f"{row.get('target_blocks', 0)} |\n"
            )
        lines.append(
            "\nDefault unittest writes `.su2mc/*-baseline-latest.json` only. "
            "Set `SU2MC_SCENE_WRITE_DOCS=1` to refresh docs. "
            "`SU2MC_SCENE_LARGE=1` adds the large campus.\n"
        )
        report.write_text("".join(lines), encoding="utf-8")

    def _write_phase224c_docs(self, medium_rows, medium_memory, large_rows=None, large_memory=None):
        report = Path(__file__).resolve().parents[2] / "docs" / "phase224c-scene-baseline.md"
        lines = [
            "# Phase 2.2.4c cache safety & large scene evaluation\n\n",
            "Geometry hashes commit only after successful `scene()`. "
            "Material cache is bounded LRU. Dirty Chunk is **not** implemented this round.\n\n",
        ]
        for label, rows in (("Medium", medium_rows or []), ("Large", large_rows or [])):
            if not rows:
                continue
            lines.append(f"## {label}\n\n")
            move = next((r for r in rows if r["op"] == "move_instance"), None)
            if move:
                merge = float(move.get("contribution_merge_ms", 0))
                requeue = float(move.get("requeue_ms", 0))
                storage = float(move.get("scene_storage_ms", 0))
                wall = float(move.get("wall_ms", 0)) or 1.0
                compute = float(move.get("scene_ms", 0))
                lines.append(
                    f"- Move wall={move['wall_ms']} ms, scene_ms={compute}, "
                    f"merge+requeue={round(merge + requeue, 3)} ms "
                    f"({round(100 * (merge + requeue) / wall, 1)}% of wall), "
                    f"storage={storage} ms ({round(100 * storage / wall, 1)}% of wall).\n"
                )
            lines.append(
                "| fixture | op | wall_ms | scene_ms | voxelize | merge | requeue | storage | "
                "recomputed | cached | hash_hit | hash_compute | hash_changed | mat_hit | targets |\n"
                "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n"
            )
            for row in rows:
                lines.append(
                    f"| {row['fixture']} | {row['op']} | {row['wall_ms']} | {row.get('scene_ms', 0)} | "
                    f"{row.get('voxelize_ms', 0)} | {row.get('contribution_merge_ms', 0)} | "
                    f"{row.get('requeue_ms', 0)} | {row.get('scene_storage_ms', 0)} | "
                    f"{row.get('recomputed_instances', 0)} | {row.get('cached_instances', 0)} | "
                    f"{row.get('geometry_hash_hits', 0)} | {row.get('geometry_hash_computes', 0)} | "
                    f"{row.get('geometry_hash_changed', 0)} | {row.get('material_cache_hits', 0)} | "
                    f"{row.get('target_blocks', 0)} |\n"
                )
            lines.append("\n")
        mem = large_memory or medium_memory or {}
        if mem:
            lines.append("## Approximate scene memory\n\n")
            for key, value in mem.items():
                lines.append(f"- `{key}`: {value:,} bytes\n")
            lines.append("\n")
        # Dirty Chunk decision from Medium/Large move samples.
        samples = [r for r in (medium_rows or []) + (large_rows or []) if r.get("op") == "move_instance"]
        lines.append("## Dirty Chunk decision\n\n")
        if samples:
            ratios = []
            for move in samples:
                wall = float(move.get("wall_ms", 0)) or 1.0
                merge_q = float(move.get("contribution_merge_ms", 0)) + float(move.get("requeue_ms", 0))
                ratios.append(merge_q / wall)
            max_ratio = max(ratios)
            if max_ratio < 0.25:
                lines.append(
                    f"Max (merge+requeue)/wall among move samples = {max_ratio:.1%}. "
                    "Full contribution merge is not the dominant cost versus persistence; "
                    "**Dirty Chunk is deferred**. Prefer Phase 2.3 Minecraft client performance next.\n"
                )
            else:
                lines.append(
                    f"Max (merge+requeue)/wall = {max_ratio:.1%}. "
                    "Revisit Dirty Chunk in a later phase if Large edits remain merge-bound.\n"
                )
        else:
            lines.append("No move samples available yet.\n")
        measure_path = (
            Path(__file__).resolve().parents[2] / ".su2mc" / "scene-mesh-map-measure-latest.json"
        )
        lines.append("\n## Mesh-level triangle map reuse (T09)\n\n")
        if measure_path.exists():
            measure = json.loads(measure_path.read_text(encoding="utf-8"))
            lines.append(
                f"- High-triangle shared panel: {measure.get('triangles')} tris × "
                f"{measure.get('instances')} instances.\n"
                f"- Color-level `material_map_ms`: first={measure.get('first_material_map_ms')} / "
                f"noop={measure.get('noop_material_map_ms')}.\n"
                f"- Experimental Mesh→`triangle_blocks` build/reuse: "
                f"{measure.get('experimental_mesh_level_build_ms')} / "
                f"{measure.get('experimental_mesh_level_reuse_ms')} ms.\n"
                "- **Decision: keep color-level LRU only**; do not ship Mesh-level mapping cache.\n"
            )
        else:
            lines.append(
                "Run `test_high_triangle_shared_material_map_measure` to refresh measure JSON.\n"
            )
        lines.append(
            "\nSet `SU2MC_SCENE_WRITE_DOCS=1` to refresh. "
            "`SU2MC_SCENE_LARGE=1` runs the large matrix.\n"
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
            self.assertFalse(any(op.get("op") == "release" for op in ops))
            self.assertTrue(any(op.get("op") == "set" for op in ops))
            for pos, block in engine.desired.items():
                self.assertEqual(engine.acknowledged.get(pos), block)

    def test_mesh_hash_cache_skips_unchanged(self):
        fixture = fixture_c_repeated_parts()
        engine = bind_engine()
        engine.scene(scene_payload("scene", 1, 0, fixture))
        self.assertGreater(engine.perf.get("geometry_hash_computes", 0), 0)
        self.assertGreater(engine.perf.get("geometry_hash_changed", 0), 0)
        engine.scene(scene_payload("scene", 2, engine.revision, fixture))
        self.assertEqual(engine.perf.get("geometry_hash_changed", 0), 0)
        self.assertGreater(engine.perf.get("geometry_hash_hits", 0), 0)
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

    def test_material_cache_is_lru(self):
        from su2mc_core import engine as engine_mod

        fixture = fixture_a_single_volume()
        engine = bind_engine()
        families = ("concrete", "terracotta", "wool")
        exclude = ()
        block = "minecraft:white_concrete"
        with patch.object(engine_mod, "MATERIAL_CACHE_LIMIT", 2):
            # A → B → A → C: LRU retains A,C; FIFO would retain B,C.
            a = (10, 10, 10)
            b = (20, 20, 20)
            c = (30, 30, 30)
            matches = {}
            engine._resolve_material_color(list(a), families, exclude, "color", block, matches)
            engine._resolve_material_color(list(b), families, exclude, "color", block, matches)
            engine._resolve_material_color(list(a), families, exclude, "color", block, matches)
            engine._resolve_material_color(list(c), families, exclude, "color", block, matches)
            self.assertEqual(len(engine._material_match_cache), 2)
            keys = list(engine._material_match_cache.keys())
            rgb_keys = {key[1] for key in keys if key[0] == "rgb"}
            self.assertIn(a, rgb_keys)
            self.assertIn(c, rgb_keys)
            self.assertNotIn(b, rgb_keys)

    def test_high_triangle_shared_material_map_measure(self):
        """T09: measure color-level cache; Mesh→triangle_blocks reuse stays experimental."""
        fixture = fixture_high_triangle_shared(instances=36, grid=10)
        engine = bind_engine()
        engine.scene(scene_payload(
            "scene", 1, 0, fixture, mode="color",
            palette=["concrete", "wool", "terracotta", "glass"],
        ))
        first_map = float(engine.perf.get("material_map_ms", 0))
        engine.scene(scene_payload(
            "scene", 2, engine.revision, fixture, mode="color",
            palette=["concrete", "wool", "terracotta", "glass"],
        ))
        noop_map = float(engine.perf.get("material_map_ms", 0))
        self.assertEqual(engine.perf.get("recomputed_instances"), 0)
        self.assertGreater(engine.perf.get("material_cache_hits", 0), 0)
        # Experimental local Mesh-level reuse timing (not wired into Engine).
        mesh = fixture["meshes"]["panel"]
        families = tuple(sorted({"concrete", "glass", "terracotta", "wool"}))
        exclude = ()
        started = time.perf_counter()
        triangle_blocks = []
        for color in mesh["colors"]:
            triangle_blocks.append(engine._resolve_material_color(
                color, families, exclude, "color", "minecraft:white_concrete", {}
            ))
        mesh_level_ms = (time.perf_counter() - started) * 1000.0
        # Replay instances as if Mesh cache hit: only index lookup cost.
        started = time.perf_counter()
        for _ in fixture["instances"]:
            _ = list(triangle_blocks)
        reuse_ms = (time.perf_counter() - started) * 1000.0
        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        (out_dir / "scene-mesh-map-measure-latest.json").write_text(
            json.dumps({
                "triangles": len(mesh["triangles"]),
                "instances": len(fixture["instances"]),
                "first_material_map_ms": round(first_map, 3),
                "noop_material_map_ms": round(noop_map, 3),
                "experimental_mesh_level_build_ms": round(mesh_level_ms, 3),
                "experimental_mesh_level_reuse_ms": round(reuse_ms, 3),
                "decision": "retain_color_level_cache",
            }, indent=2),
            encoding="utf-8",
        )
        self.assertFalse(hasattr(engine, "_mesh_triangle_block_cache"))


class HashCommitSafetyTests(unittest.TestCase):
    def _snap(self, engine):
        return {
            "hashes": dict(engine.mesh_geometry_hashes),
            "desired": dict(engine.desired),
            "contributions": copy.deepcopy(engine.contributions),
            "revision": engine.revision,
            "instances": copy.deepcopy(engine.instances),
            "meshes": copy.deepcopy(engine.meshes),
        }

    def _assert_unchanged(self, engine, before):
        self.assertEqual(engine.mesh_geometry_hashes, before["hashes"])
        self.assertEqual(engine.desired, before["desired"])
        self.assertEqual(engine.contributions, before["contributions"])
        self.assertEqual(engine.revision, before["revision"])
        self.assertEqual(engine.instances, before["instances"])
        self.assertEqual(engine.meshes, before["meshes"])

    def test_cancel_after_mesh_edit_keeps_committed_hashes(self):
        fixture = fixture_a_single_volume()
        engine = bind_engine()
        engine.scene(scene_payload("scene", 1, 0, fixture))
        before = self._snap(engine)
        big = copy.deepcopy(fixture["meshes"]["vol"])
        big["vertices"] = [[0, 0, 0], [90, 0, 0], [0, 90, 0], [0, 0, 90]]
        big["triangles"] = [[0, 1, 2], [0, 2, 3]]
        cancel = threading.Event()
        cancel.set()
        with self.assertRaisesRegex(ValueError, "cancelled|work limit|timed out"):
            engine.scene(
                scene_payload(
                    "scene", 2, engine.revision, fixture,
                    meshes={"vol": big}, replace=True,
                ),
                cancel=cancel,
            )
        self._assert_unchanged(engine, before)

    def test_mid_voxelize_cancel_after_hash_keeps_committed_hashes(self):
        fixture = fixture_a_single_volume()
        engine = bind_engine()
        engine.scene(scene_payload("scene", 1, 0, fixture))
        before = self._snap(engine)
        cancel = threading.Event()
        big = {
            "vertices": [[0, 0, 0], [100, 0, 0], [0, 100, 0]],
            "triangles": [[0, 1, 2]],
        }
        errors = []

        def worker():
            try:
                engine.scene(
                    scene_payload(
                        "scene", 2, engine.revision, fixture,
                        meshes={"vol": big},
                        instances={"main": translated(0, 0, 0, "vol")},
                        replace=True,
                    ),
                    cancel=cancel,
                )
            except Exception as exc:
                errors.append(exc)

        # Trigger cancel deterministically once geometry hashing finishes and voxelize starts.
        from unittest.mock import patch
        import su2mc_core.engine as engine_mod
        orig_voxelize = engine_mod.voxelize

        def cancelling_voxelize(*args, **kwargs):
            cancel.set()
            return orig_voxelize(*args, **kwargs)

        with patch.object(engine_mod, "voxelize", side_effect=cancelling_voxelize):
            thread = threading.Thread(target=worker)
            thread.start()
            thread.join(timeout=30)
        self.assertFalse(thread.is_alive())
        self.assertTrue(errors)
        self.assertRegex(str(errors[0]), "cancelled|work limit|timed out")
        self._assert_unchanged(engine, before)

    def test_scene_timeout_keeps_committed_hashes(self):
        fixture = fixture_a_single_volume()
        engine = bind_engine()
        engine.scene(scene_payload("scene", 1, 0, fixture))
        before = self._snap(engine)
        big = {
            "vertices": [[0, 0, 0], [80, 0, 0], [0, 80, 0]],
            "triangles": [[0, 1, 2]],
        }
        with patch("su2mc_core.engine.MAX_SCENE_SECONDS", 0):
            with self.assertRaisesRegex((TimeoutError, ValueError), "timed out|work limit|cancelled"):
                engine.scene(scene_payload(
                    "scene", 2, engine.revision, fixture,
                    meshes={"vol": big},
                    instances={"main": translated(0, 0, 0, "vol")},
                    replace=True,
                ))
        self._assert_unchanged(engine, before)

    def test_budget_after_mesh_edit_keeps_committed_hashes(self):
        fixture = fixture_a_single_volume()
        engine = bind_engine()
        engine.scene(scene_payload("scene", 1, 0, fixture))
        before = self._snap(engine)
        big = {
            "vertices": [[0, 0, 0], [80, 0, 0], [0, 80, 0]],
            "triangles": [[0, 1, 2]],
        }
        with patch("su2mc_core.engine.MAX_VOXEL_WORK", 50):
            with self.assertRaisesRegex(ValueError, "work limit|contribution limit"):
                engine.scene(scene_payload(
                    "scene", 2, engine.revision, fixture,
                    meshes={"vol": big},
                    instances={"main": translated(0, 0, 0, "vol")},
                    replace=True,
                ))
        self._assert_unchanged(engine, before)

    def test_material_validation_after_geometry_change_keeps_state(self):
        fixture = fixture_a_single_volume()
        engine = bind_engine()
        engine.scene(scene_payload("scene", 1, 0, fixture))
        before = self._snap(engine)
        mutated = copy.deepcopy(fixture["meshes"]["vol"])
        mutated["vertices"] = [[v[0] * 1.1, v[1], v[2]] for v in mutated["vertices"]]
        bad_instances = {
            "main": {**translated(0, 0, 0, "vol"), "color": "not-a-block"},
        }
        with self.assertRaises(ValueError):
            engine.scene(scene_payload(
                "scene", 2, engine.revision, fixture,
                meshes={"vol": mutated},
                instances=bad_instances,
                mode="color",
                palette=["concrete"],
                replace=True,
            ))
        self._assert_unchanged(engine, before)

    def test_failed_geometry_then_retry_must_recompute(self):
        fixture = fixture_a_single_volume()
        engine = bind_engine()
        engine.scene(scene_payload("scene", 1, 0, fixture))
        before = self._snap(engine)
        mutated = copy.deepcopy(fixture["meshes"]["vol"])
        mutated["vertices"] = [[v[0] * 1.25, v[1], v[2]] for v in mutated["vertices"]]
        with patch("su2mc_core.engine.MAX_VOXEL_WORK", 1):
            with self.assertRaisesRegex(ValueError, "work limit|contribution limit"):
                engine.scene(scene_payload(
                    "scene", 2, engine.revision, fixture,
                    meshes={"vol": mutated}, replace=True,
                ))
        self._assert_unchanged(engine, before)
        engine.scene(scene_payload(
            "scene", 3, engine.revision, fixture,
            meshes={"vol": mutated}, replace=True,
        ))
        self.assertGreater(engine.perf.get("recomputed_instances"), 0)
        self.assertNotEqual(engine.mesh_geometry_hashes, before["hashes"])
        self.assertEqual(
            engine.desired,
            full_scene_oracle(
                "scene",
                {"meshes": engine.meshes, "instances": engine.instances},
                scale=engine.settings[0],
                origin=list(engine.settings[1]),
            ),
        )

    def test_failed_geometry_then_pure_material_on_old_mesh(self):
        fixture = fixture_a_single_volume()
        engine = bind_engine()
        engine.scene(scene_payload("scene", 1, 0, fixture))
        before = self._snap(engine)
        mutated = copy.deepcopy(fixture["meshes"]["vol"])
        mutated["vertices"] = [[v[0] * 1.4, v[1], v[2]] for v in mutated["vertices"]]
        with patch("su2mc_core.engine.MAX_VOXEL_WORK", 1):
            with self.assertRaisesRegex(ValueError, "work limit|contribution limit"):
                engine.scene(scene_payload(
                    "scene", 2, engine.revision, fixture,
                    meshes={"vol": mutated}, replace=True,
                ))
        self._assert_unchanged(engine, before)
        colored = copy.deepcopy(before["meshes"])
        colored["vol"] = {
            **colored["vol"],
            "colors": [[220, 40, 40]] * len(colored["vol"]["triangles"]),
        }
        engine.scene(scene_payload(
            "scene", 3, engine.revision, fixture,
            meshes=colored,
            instances=before["instances"],
            mode="color",
            palette=["concrete", "terracotta"],
            replace=True,
        ))
        self.assertEqual(engine.perf.get("recomputed_instances"), 0)
        self.assertEqual(engine.mesh_geometry_hashes, before["hashes"])
        self.assertNotEqual(engine.desired, before["desired"])
        self.assertTrue(any(v != "minecraft:white_concrete" for v in engine.desired.values()))

    def test_triangle_edit_fail_then_success_matches_oracle(self):
        fixture = fixture_a_single_volume()
        engine = bind_engine()
        engine.scene(scene_payload("scene", 1, 0, fixture))
        before = self._snap(engine)
        edited = copy.deepcopy(fixture["meshes"]["vol"])
        # Drop half the triangles → different contribution topology.
        edited["triangles"] = edited["triangles"][:6]
        with patch("su2mc_core.engine.MAX_VOXEL_WORK", 1):
            with self.assertRaisesRegex(ValueError, "work limit|contribution limit"):
                engine.scene(scene_payload(
                    "scene", 2, engine.revision, fixture,
                    meshes={"vol": edited}, replace=True,
                ))
        self._assert_unchanged(engine, before)
        engine.scene(scene_payload(
            "scene", 3, engine.revision, fixture,
            meshes={"vol": edited}, replace=True,
        ))
        self.assertEqual(
            engine.desired,
            full_scene_oracle(
                "scene",
                {"meshes": {"vol": edited}, "instances": fixture["instances"]},
            ),
        )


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

    def test_syncbridge_lsn_ordered_ownership_replay(self):
        root = Path(__file__).resolve().parents[2]
        bridge = (root / "mc-mod/src/main/java/com/su2mc/SyncBridge.java").read_text(encoding="utf-8")
        batch = (root / "mc-mod/src/main/java/com/su2mc/BatchEngine.java").read_text(encoding="utf-8")
        recovery = (root / "mc-mod/src/main/java/com/su2mc/BatchRecovery.java").read_text(encoding="utf-8")
        compact = (root / "mc-mod/src/main/java/com/su2mc/persistence/WalCompactCompute.java").read_text(encoding="utf-8")
        self.assertIn("collectOwnedDeltasInWalOrder", recovery)
        self.assertIn("collectOwnedDeltasInWalOrder(rows,", batch)
        self.assertIn("sortRowsByLsnStable", recovery)
        # C03: compact keeps original WAL order via IdentityHashMap — no production re-sort.
        self.assertIn("IdentityHashMap", compact)
        self.assertNotIn("sortRowsByLsnStable(keepRows)", compact)
        self.assertIn("CommitWalPhase", bridge)
        self.assertIn("commit_appended", bridge)
        self.assertIn("flushPendingUndoOwnedWal", bridge)
        self.assertIn("terminalTypeForPending", recovery)

    def test_phase23c1_async_foundation_guards(self):
        """C01/C04/C12 source guards for async persistence foundation."""
        root = Path(__file__).resolve().parents[2]
        bridge = (root / "mc-mod/src/main/java/com/su2mc/SyncBridge.java").read_text(encoding="utf-8")
        batch = (root / "mc-mod/src/main/java/com/su2mc/BatchEngine.java").read_text(encoding="utf-8")
        # Implementation lives on BatchEngine after SyncBridge split; facade keeps a thin delegate.
        method_marker = "boolean isAckWaitingBatch(JsonObject pending)"
        self.assertIn(method_marker, batch)
        self.assertIn("isAckWaitingBatch", bridge)
        ack_fn = batch[batch.index(method_marker) : batch.index(method_marker) + 1200]
        self.assertIn("CommitWalPhase.APPENDED", ack_fn)
        self.assertIn("return false", ack_fn)
        # APPENDED must not be treated as ACK-ready (C01).
        self.assertNotRegex(
            ack_fn,
            r"commitWalPhase\s*==\s*CommitWalPhase\.APPENDED\s*\)\s*return\s*true",
        )
        self.assertIn("UndoPersistPhase", bridge)
        self.assertIn("READY_TO_SEND", bridge)
        self.assertIn("PersistenceWorker", bridge)
        self.assertIn("doForceBatchWal", bridge)
        self.assertIn("scheduleForceBatchWalAsync", bridge)
        self.assertIn("forceInFlight", bridge)
        persist_dir = root / "mc-mod/src/main/java/com/su2mc/persistence"
        for name in (
            "PersistenceContext.java",
            "PersistenceTask.java",
            "PersistenceResult.java",
            "PersistenceWorker.java",
            "PersistenceIoFault.java",
        ):
            self.assertTrue((persist_dir / name).is_file(), name)

    def test_phase23c2_batch_async_guards(self):
        """D01/D05/D07–D11 source guards for Batch hot-path async."""
        root = Path(__file__).resolve().parents[2]
        bridge = (root / "mc-mod/src/main/java/com/su2mc/SyncBridge.java").read_text(encoding="utf-8")
        batch = (root / "mc-mod/src/main/java/com/su2mc/BatchEngine.java").read_text(encoding="utf-8")
        life = (root / "mc-mod/src/main/java/com/su2mc/LifecycleController.java").read_text(
            encoding="utf-8"
        )
        worker = (root / "mc-mod/src/main/java/com/su2mc/persistence/PersistenceWorker.java").read_text(
            encoding="utf-8"
        )
        active = (root / "mc-mod/src/main/java/com/su2mc/persistence/ActivePersistenceTask.java").read_text(
            encoding="utf-8"
        )
        wal_disk = (root / "mc-mod/src/main/java/com/su2mc/persistence/WalDisk.java").read_text(encoding="utf-8")
        baseline = (root / "tools/panel-smoke/src/com/su2mc/smoke/McPerfBaseline.java").read_text(
            encoding="utf-8"
        )
        engine = (root / "core-server/src/su2mc_core/engine.py").read_text(encoding="utf-8")
        self.assertIn("ActivePersistenceTask", active)
        self.assertIn("BatchPersistPhase", bridge)
        self.assertIn("WORLD_APPLY_READY", batch)
        self.assertIn("ACK_READY", batch)
        self.assertIn("applyPreparedGroupWithRecheck", bridge)
        self.assertIn("drainPersistenceForTest", bridge)
        self.assertIn("finishBatchMetadataAndAck", batch)
        # D05: APPENDED force-fail must return before replay/recover/bind.
        self.assertIn("D05: do not continue replay/recover/bind until disk recovers.", life)
        connect_idx = life.index("D05: do not continue replay/recover/bind until disk recovers.")
        self.assertIn("return;", life[connect_idx : connect_idx + 200])
        self.assertIn("shutdownGracefully", worker)
        self.assertIn("completeExceptionally", worker)
        self.assertIn("truncate", wal_disk)
        self.assertIn("drainPersistenceForTest", baseline)
        self.assertIn("_enter_recovery_failure", engine)
        self.assertIn("Scene checkpoint failed after partial in-memory update", engine)
        self.assertIn("Bind checkpoint failed after partial in-memory update", engine)
        self.assertTrue((root / "mc-mod/src/main/java/com/su2mc/persistence/WalDisk.java").is_file())
        self.assertTrue(
            (root / "mc-mod/src/main/java/com/su2mc/persistence/ActivePersistenceTask.java").is_file()
        )

    def test_ownership_event_order_matrix(self):
        """Mirror T01 last-write-wins semantics for same-coordinate events."""

        def apply(events):
            owned = {}
            for kind, block in events:
                if kind == "remove":
                    owned.pop("A", None)
                else:
                    owned["A"] = block
            return owned.get("A")

        self.assertIsNone(apply([("set", "red"), ("remove", None)]))
        self.assertEqual(apply([("remove", None), ("set", "lime")]), "lime")
        self.assertEqual(apply([("set", "red"), ("remove", None), ("set", "lime")]), "lime")


if __name__ == "__main__":
    unittest.main()
