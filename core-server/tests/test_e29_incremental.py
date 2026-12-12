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


def drain_all_batch_ops(engine, session: str, limit: int = 20_000) -> tuple[int, dict]:
    """ACK every batch for this revision; return (ops, ack_perf_snapshot)."""
    total = 0
    ack_persist_ms = 0.0
    ack_persist_bytes = 0
    ack_wal_ms = 0.0
    for _ in range(limit):
        batch = engine.batch(session)
        if batch.get("type") != "batch":
            break
        ops = len(batch.get("operations") or [])
        total += ops
        before_persist = float(engine.metrics.get("persist_ms", 0.0))
        before_bytes = int(engine.metrics.get("persist_bytes", 0))
        before_wal = float(engine.metrics.get("wal_ms", 0.0))
        engine.ack({
            "session_id": session,
            "batch_id": batch["batch_id"],
            "results": ["ok"] * ops,
        })
        ack_persist_ms += float(engine.metrics.get("persist_ms", 0.0)) - before_persist
        ack_persist_bytes += int(engine.metrics.get("persist_bytes", 0)) - before_bytes
        ack_wal_ms += float(engine.metrics.get("wal_ms", 0.0)) - before_wal
    else:
        raise AssertionError("drain_all_batch_ops exceeded limit")
    return total, {
        "ack_persist_ms": round(ack_persist_ms, 3),
        "ack_persist_bytes": ack_persist_bytes,
        "ack_wal_ms": round(ack_wal_ms, 3),
    }


def freeze_scene_storage(perf: dict) -> dict:
    """Copy scene-phase storage fields; missing fsync is null, never silent 0."""
    keys = (
        "scene_storage_ms",
        "scene_storage_skipped",
        "scene_storage_build_ms",
        "scene_storage_encode_ms",
        "scene_storage_write_ms",
        "scene_storage_bak_ms",
        "scene_storage_compact_ms",
        "scene_storage_promote_ms",
        "scene_storage_promote_validate_ms",
        "scene_storage_promote_copy_ms",
    )
    out = {key: perf.get(key, 0.0) for key in keys}
    out["scene_storage_fsync_ms"] = perf.get("scene_storage_fsync_ms", None)
    return out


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

            color_settings = {
                "mode": "color",
                "palette": ["concrete", "glass", "wool"],
            }

            def run(label, track_desired=False, expect_cells=None, **overrides):
                nonlocal req
                ensure_queue_idle(engine, "e29")
                req += 1
                before_desired = len(engine.desired)
                before_map = dict(engine.desired) if track_desired else None
                payload = scene_payload("e29", req, engine.revision, fixture, **overrides)
                t0 = time.perf_counter()
                engine.scene(payload)
                wall_ms = round((time.perf_counter() - t0) * 1000.0, 3)
                # Freeze scene-phase storage before ACK can overwrite perf.
                scene_storage = freeze_scene_storage(engine.perf)
                sample = capture_perf(engine)
                sample.update(scene_storage)
                desired_delta = abs(len(engine.desired) - before_desired)
                cell_stats = {
                    "changed_cells": 0,
                    "added_cells": 0,
                    "removed_cells": 0,
                    "recolored_cells": 0,
                }
                if before_map is not None:
                    cell_stats = desired_cell_delta(before_map, engine.desired)
                if expect_cells is not None:
                    for key, want in expect_cells.items():
                        self.assertEqual(
                            cell_stats[key], want,
                            f"{label}: {key} expected {want}, got {cell_stats}",
                        )
                batch_ops_total, ack_stats = drain_all_batch_ops(engine, "e29")
                status = engine.status()
                target_encoded = Engine._encode_positions(engine.scene_target)
                target_units_encoded = Engine._encode_positions(engine.scene_target_units)
                target_bytes = len(json.dumps(target_encoded, separators=(",", ":")).encode())
                target_units_bytes = len(
                    json.dumps(target_units_encoded, separators=(",", ":")).encode()
                )
                delta, delta_units = engine._clipped_delta_maps()
                delta_encoded = Engine._encode_positions(delta)
                delta_units_encoded = Engine._encode_positions(delta_units)
                delta_bytes = len(json.dumps(delta_encoded, separators=(",", ":")).encode())
                delta_units_bytes = len(
                    json.dumps(delta_units_encoded, separators=(",", ":")).encode()
                )
                sample.update({
                    "op": label,
                    "wall_ms": wall_ms,
                    "desired_count": len(engine.desired),
                    "desired_delta": desired_delta,
                    "mode": payload.get("mode"),
                    **cell_stats,
                    "batch_ops_total": batch_ops_total,
                    "pending_after": status.get("pending"),
                    "inflight_after": status.get("inflight"),
                    "scene_target_count": len(engine.scene_target),
                    "scene_target_json_bytes": target_bytes,
                    "scene_target_units_json_bytes": target_units_bytes,
                    "scene_target_pair_json_bytes": target_bytes + target_units_bytes,
                    "clipped_delta_count": len(delta),
                    "clipped_delta_pair_json_bytes": delta_bytes + delta_units_bytes,
                    **ack_stats,
                })
                rows.append(sample)
                return sample

            first = run("first_generate", **color_settings)
            self.assertGreaterEqual(
                first["target_blocks"], 100_000,
                f"fixture too small: targets={first['target_blocks']}",
            )

            noop = run("noop_repeat", **color_settings)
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
                **color_settings,
            )

            # P00-B: local material change stays in Color Mode both before and after.
            # Use a far-red tint so nearest() leaves glass/cyan family (window default).
            window_id = "window"
            colored = {window_id: {
                **engine.meshes[window_id],
                "colors": [[220, 40, 40]] * len(engine.meshes[window_id]["triangles"]),
            }}
            local = run(
                "local_material_windows_color_mode",
                meshes=colored,
                instances=moved,
                replace=False,
                track_desired=True,
                **color_settings,
            )
            self.assertGreater(local["recolored_cells"], 0, local)

            # P00-B: invalid color change under Single Mode — mesh colors ignored.
            single_settings = {"mode": "single", "block": "minecraft:white_concrete"}
            run(
                "switch_to_single_white",
                meshes={},
                instances=moved,
                replace=False,
                track_desired=True,
                **single_settings,
            )
            noop_color = {window_id: {
                **engine.meshes[window_id],
                "colors": [[255, 0, 0]] * len(engine.meshes[window_id]["triangles"]),
            }}
            invalid = run(
                "invalid_color_change_single_mode",
                meshes=noop_color,
                instances=moved,
                replace=False,
                track_desired=True,
                expect_cells={"recolored_cells": 0, "added_cells": 0, "removed_cells": 0},
                **single_settings,
            )
            self.assertEqual(invalid["recolored_cells"], 0)

            # P00-B: single block replace (white → orange concrete), still Single Mode.
            run(
                "single_block_replace_orange",
                meshes={},
                instances=moved,
                replace=False,
                track_desired=True,
                mode="single",
                block="minecraft:orange_concrete",
            )

            # P00-B: separate global mode switch Single → Color.
            run(
                "global_mode_switch_to_color",
                meshes={},
                instances=moved,
                replace=False,
                track_desired=True,
                **color_settings,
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
                **color_settings,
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
                    **color_settings,
                )
                add_instances = instances

        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        payload = {
            "ship": "0.10.40",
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
