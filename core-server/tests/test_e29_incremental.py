"""E29-B: Core-side incremental scene metrics on a ~100k target building.

Enable with SU2MC_E29_INCR=1 (not default CI).
Writes .su2mc/e29-incremental-latest.json. Does not invent Minecraft tick numbers.
"""

from __future__ import annotations

import copy
import json
import os
import subprocess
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


def desired_cell_delta(before: dict, after: dict) -> dict:
    """P00: count unique positions — recolor is one change, not two set entries."""
    positions = set(before) | set(after)
    added = removed = recolored = 0
    for pos in positions:
        old = before.get(pos)
        new = after.get(pos)
        if old is None and new is not None:
            added += 1
        elif old is not None and new is None:
            removed += 1
        elif old != new:
            recolored += 1
    return {
        "changed_cells": added + removed + recolored,
        "added_cells": added,
        "removed_cells": removed,
        "recolored_cells": recolored,
    }


def ensure_queue_idle(engine, session: str, limit: int = 20_000) -> None:
    """Drain until pending and inflight are both empty."""
    drain_acks(engine, session, limit=limit)
    status = engine.status()
    if status.get("pending", 0) or status.get("inflight", 0):
        raise AssertionError(
            f"queue not idle after drain: pending={status.get('pending')} "
            f"inflight={status.get('inflight')}"
        )


def drain_all_batch_ops(engine, session: str, limit: int = 20_000) -> int:
    """ACK every batch for this revision; return total operation count."""
    total = 0
    for _ in range(limit):
        batch = engine.batch(session)
        if batch.get("type") != "batch":
            break
        ops = len(batch.get("operations") or [])
        total += ops
        engine.ack({
            "session_id": session,
            "batch_id": batch["batch_id"],
            "results": ["ok"] * ops,
        })
    else:
        raise AssertionError("drain_all_batch_ops exceeded limit")
    return total


def git_sha_short() -> str:
    try:
        root = Path(__file__).resolve().parents[2]
        out = subprocess.check_output(
            ["git", "rev-parse", "--short", "HEAD"],
            cwd=root,
            stderr=subprocess.DEVNULL,
            text=True,
        ).strip()
        return out or "unknown"
    except (OSError, subprocess.CalledProcessError):
        return "unknown"


class DesiredCellDeltaUnitTests(unittest.TestCase):
    """Always-on P00 helpers (no SU2MC_E29_INCR required)."""

    def test_recolor_counts_as_one_changed_cell(self):
        before = {(0, 80, 0): "minecraft:white_concrete"}
        after = {(0, 80, 0): "minecraft:blue_concrete"}
        delta = desired_cell_delta(before, after)
        self.assertEqual(delta["changed_cells"], 1)
        self.assertEqual(delta["recolored_cells"], 1)
        self.assertEqual(delta["added_cells"], 0)
        self.assertEqual(delta["removed_cells"], 0)

    def test_add_and_remove(self):
        before = {(0, 80, 0): "minecraft:stone"}
        after = {(1, 80, 0): "minecraft:stone"}
        delta = desired_cell_delta(before, after)
        self.assertEqual(delta["changed_cells"], 2)
        self.assertEqual(delta["added_cells"], 1)
        self.assertEqual(delta["removed_cells"], 1)


@unittest.skipUnless(os.environ.get("SU2MC_E29_INCR") == "1", "set SU2MC_E29_INCR=1")
class E29IncrementalTests(unittest.TestCase):
    def test_100k_incremental_matrix(self):
        fixture = fixture_e29_100k()
        rows = []
        with tempfile.TemporaryDirectory() as tmp:
            engine = bind_engine(Path(tmp) / "core-state.json", session="e29")
            req = 0

            def run(label, track_desired=False, **overrides):
                nonlocal req
                ensure_queue_idle(engine, "e29")
                req += 1
                before_desired = len(engine.desired)
                before_map = dict(engine.desired) if track_desired else None
                t0 = time.perf_counter()
                engine.scene(scene_payload("e29", req, engine.revision, fixture, **overrides))
                wall_ms = round((time.perf_counter() - t0) * 1000.0, 3)
                sample = capture_perf(engine)
                desired_delta = abs(len(engine.desired) - before_desired)
                cell_stats = {
                    "changed_cells": 0,
                    "added_cells": 0,
                    "removed_cells": 0,
                    "recolored_cells": 0,
                }
                if before_map is not None:
                    cell_stats = desired_cell_delta(before_map, engine.desired)
                batch_ops_total = drain_all_batch_ops(engine, "e29")
                status = engine.status()
                sample.update({
                    "op": label,
                    "wall_ms": wall_ms,
                    "desired_count": len(engine.desired),
                    "desired_delta": desired_delta,
                    **cell_stats,
                    "batch_ops_total": batch_ops_total,
                    "pending_after": status.get("pending"),
                    "inflight_after": status.get("inflight"),
                    "scene_storage_encode_ms": engine.perf.get("scene_storage_encode_ms", 0),
                    "scene_storage_write_ms": engine.perf.get("scene_storage_write_ms", 0),
                    "scene_storage_fsync_ms": engine.perf.get("scene_storage_fsync_ms", 0),
                })
                rows.append(sample)
                return sample

            first = run("first_generate")
            self.assertGreaterEqual(
                first["target_blocks"], 100_000,
                f"fixture too small: targets={first['target_blocks']}",
            )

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
                track_desired=True,
            )

            # P00: local material in fixed single mode (no global palette/mode switch).
            window_id = "window"
            colored = {window_id: {
                **engine.meshes[window_id],
                "colors": [[40, 180, 220]] * len(engine.meshes[window_id]["triangles"]),
            }}
            run(
                "local_material_windows_fixed_mode",
                meshes=colored,
                instances=moved,
                mode="single",
                replace=False,
                track_desired=True,
            )

            # P00: separate global mode switch experiment.
            run(
                "global_mode_switch_to_color",
                meshes={},
                instances=moved,
                mode="color",
                palette=["concrete", "glass", "wool"],
                replace=False,
                track_desired=True,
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
                track_desired=True,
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
                run(
                    f"edit_add_{n}",
                    meshes={**add_meshes, **meshes},
                    instances=instances,
                    replace=False,
                    track_desired=True,
                )
                add_instances = instances

        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        payload = {
            "ship": "0.10.35",
            "git_sha": git_sha_short(),
            "fixture": fixture["name"],
            "env": {
                "SU2MC_E29_INCR": os.environ.get("SU2MC_E29_INCR"),
                "python": sys.version.split()[0],
            },
            "rows": rows,
        }
        (out_dir / "e29-incremental-latest.json").write_text(
            json.dumps(payload, indent=2), encoding="utf-8"
        )
        print("E29_INCR " + json.dumps({
            "sha": payload["git_sha"],
            "targets": rows[0]["target_blocks"],
            "ops": [r["op"] for r in rows],
            "wall_ms": [r["wall_ms"] for r in rows],
            "recomputed": [r["recomputed_instances"] for r in rows],
            "changed_cells": [r.get("changed_cells", 0) for r in rows],
            "batch_ops_total": [r.get("batch_ops_total", 0) for r in rows],
        }))


if __name__ == "__main__":
    unittest.main()
