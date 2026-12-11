"""E29-B: Core-side incremental scene metrics on a ~100k target building.

Enable with SU2MC_E29_INCR=1 (not default CI).
Writes .su2mc/e29-incremental-latest.json. Does not invent Minecraft tick numbers.
"""

from __future__ import annotations

import copy
import json
import os
import tempfile
import time
import unittest
from pathlib import Path

from su2mc_core.engine import Engine

# tests/ is on sys.path when launched via `python -m unittest tests.test_*` from core-server
# with PYTHONPATH=src;tests (CI) or after inserting this directory.
import sys
from pathlib import Path as _Path
_TESTS = _Path(__file__).resolve().parent
if str(_TESTS) not in sys.path:
    sys.path.insert(0, str(_TESTS))

from scene_fixtures import generate_building_campus, scene_payload, translated  # noqa: E402
from test_scene_performance import bind_engine, capture_perf, drain_acks  # noqa: E402


def fixture_e29_100k():
    """Campus sized to land at/above 100k unique desired cells."""
    return generate_building_campus(
        "E29_100k",
        buildings_x=7,
        buildings_z=7,
        floors=10,
        width=12.0,
        depth=12.0,
        floor_height=3.2,
    )


def unit_cube_mesh(color=(220, 220, 220)):
    return {
        "vertices": [
            [0, 0, 0], [1, 0, 0], [1, 1, 0], [0, 1, 0],
            [0, 0, 1], [1, 0, 1], [1, 1, 1], [0, 1, 1],
        ],
        "triangles": [
            [0, 2, 1], [0, 3, 2], [4, 5, 6], [4, 6, 7], [0, 1, 5], [0, 5, 4],
            [1, 2, 6], [1, 6, 5], [2, 3, 7], [2, 7, 6], [3, 0, 4], [3, 4, 7],
        ],
        "colors": [list(color)] * 12,
    }


@unittest.skipUnless(os.environ.get("SU2MC_E29_INCR") == "1", "set SU2MC_E29_INCR=1")
class E29IncrementalTests(unittest.TestCase):
    def test_100k_incremental_matrix(self):
        fixture = fixture_e29_100k()
        rows = []
        with tempfile.TemporaryDirectory() as tmp:
            engine = bind_engine(Path(tmp) / "core-state.json", session="e29")
            req = 0

            def run(label, desired_before=None, **overrides):
                nonlocal req
                req += 1
                before_desired = len(engine.desired)
                before_set = set(engine.desired.items()) if desired_before is not None else None
                t0 = time.perf_counter()
                engine.scene(scene_payload("e29", req, engine.revision, fixture, **overrides))
                wall_ms = round((time.perf_counter() - t0) * 1000.0, 3)
                sample = capture_perf(engine)
                desired_delta = abs(len(engine.desired) - before_desired)
                changed_cells = 0
                if before_set is not None:
                    after_set = set(engine.desired.items())
                    changed_cells = len(before_set.symmetric_difference(after_set))
                # Drain one batch sample for construction-side op count (not full ACK).
                batch = engine.batch("e29")
                batch_ops = len(batch.get("operations") or []) if batch.get("type") == "batch" else 0
                if batch.get("type") == "batch":
                    engine.ack({
                        "session_id": "e29",
                        "batch_id": batch["batch_id"],
                        "results": ["ok"] * batch_ops,
                    })
                sample.update({
                    "op": label,
                    "wall_ms": wall_ms,
                    "desired_count": len(engine.desired),
                    "desired_delta": desired_delta,
                    "changed_cells": changed_cells,
                    "batch_ops_sample": batch_ops,
                    "remaining": engine.status().get("remaining"),
                })
                rows.append(sample)
                return sample

            first = run("first_generate")
            self.assertGreaterEqual(
                first["target_blocks"], 100_000,
                f"fixture too small: targets={first['target_blocks']}",
            )
            drain_acks(engine, "e29", limit=5000)

            noop = run("noop_repeat")
            self.assertEqual(noop["recomputed_instances"], 0)

            # Move one repeated component (shared mesh instance).
            moved = copy.deepcopy(engine.instances)
            key = next((k for k in moved if k.startswith("floor-")), next(iter(moved)))
            matrix = list(moved[key]["transform"])
            matrix[3] += 1.0
            moved[key] = {**moved[key], "transform": matrix}
            run(
                "move_one_instance",
                instances=moved,
                replace=False,
                meshes={},
                desired_before=True,
            )

            # Local material: recolor window mesh only (shared).
            window_id = "window"
            colored = {window_id: {
                **engine.meshes[window_id],
                "colors": [[40, 180, 220]] * len(engine.meshes[window_id]["triangles"]),
            }}
            run(
                "local_material_windows",
                meshes=colored,
                instances=moved,
                mode="color",
                palette=["concrete", "glass", "wool"],
                replace=False,
                desired_before=True,
            )

            # Add one building component (new roof-like cube beside campus).
            add_meshes = {"addon": unit_cube_mesh((80, 160, 80))}
            add_instances = {
                **moved,
                "addon-0": translated(200.0, 0.0, 200.0, "addon"),
            }
            run(
                "add_one_component",
                meshes=add_meshes,
                instances=add_instances,
                replace=False,
                desired_before=True,
            )

            # Modify N unique cells by placing N unit cubes at fresh coords.
            for n in (10, 100, 1000, 10_000):
                meshes = {f"edit-{n}": unit_cube_mesh((200, 80, 80))}
                instances = {
                    **add_instances,
                    **{
                        f"edit-{n}-{i}": translated(300.0 + (i % 100), i // 100, 300.0, f"edit-{n}")
                        for i in range(n)
                    },
                }
                # Keep mesh map growth bounded: only send the edit mesh + prior addon.
                run(
                    f"edit_add_{n}",
                    meshes={**add_meshes, **meshes},
                    instances=instances,
                    replace=False,
                    desired_before=True,
                )
                add_instances = instances

        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        payload = {
            "ship": "0.10.34",
            "fixture": fixture["name"],
            "rows": rows,
        }
        (out_dir / "e29-incremental-latest.json").write_text(
            json.dumps(payload, indent=2), encoding="utf-8"
        )
        print("E29_INCR " + json.dumps({
            "targets": rows[0]["target_blocks"],
            "ops": [r["op"] for r in rows],
            "wall_ms": [r["wall_ms"] for r in rows],
            "recomputed": [r["recomputed_instances"] for r in rows],
            "changed_cells": [r.get("changed_cells", 0) for r in rows],
        }))


if __name__ == "__main__":
    unittest.main()
