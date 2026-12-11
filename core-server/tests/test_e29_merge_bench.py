"""E29-P03: wall-clock compare full sort vs ordered merge on a 100K dispatch queue."""

from __future__ import annotations

import json
import statistics
import sys
import time
import unittest
from collections import deque
from pathlib import Path

from su2mc_core.engine import Engine


def _queue_key_factory(unit_rank, desired_units):
    def key(p):
        unit = desired_units.get(p, "")
        rank = unit_rank.get(unit, 0)
        return (rank, p[0] // 16, p[2] // 16, p[1], p[0], p[2])

    return key


def full_sort_merge(existing, fresh, key):
    return deque(sorted(list(existing) + list(fresh), key=key))


def ordered_merge(existing, fresh, key):
    existing_list = list(existing)
    fresh_sorted = sorted(fresh, key=key)
    merged = []
    i = 0
    j = 0
    n_existing = len(existing_list)
    n_fresh = len(fresh_sorted)
    while i < n_existing and j < n_fresh:
        if key(fresh_sorted[j]) < key(existing_list[i]):
            merged.append(fresh_sorted[j])
            j += 1
        else:
            merged.append(existing_list[i])
            i += 1
    if i < n_existing:
        merged.extend(existing_list[i:])
    if j < n_fresh:
        merged.extend(fresh_sorted[j:])
    return deque(merged)


def timed(fn, repeats=5):
    samples = []
    for _ in range(repeats):
        t0 = time.perf_counter()
        fn()
        samples.append((time.perf_counter() - t0) * 1000.0)
    return {
        "ms_median": round(statistics.median(samples), 3),
        "ms_min": round(min(samples), 3),
        "ms_max": round(max(samples), 3),
        "samples": [round(s, 3) for s in samples],
    }


class MergeBenchTests(unittest.TestCase):
    def test_100k_merge_vs_full_sort(self):
        n = 100_000
        existing = [(i * 2, 80, 0) for i in range(n)]
        desired_units = {p: f"u{p[0] // 64}" for p in existing}
        unit_rank = {}
        for p in existing:
            unit = desired_units[p]
            if unit not in unit_rank:
                unit_rank[unit] = len(unit_rank)
        key = _queue_key_factory(unit_rank, desired_units)
        existing = deque(sorted(existing, key=key))

        rows = []
        for add_n in (1, 10, 100, 1000):
            fresh = [(i * 2 + 1, 80, 0) for i in range(add_n)]
            for p in fresh:
                desired_units[p] = f"u{p[0] // 64}"
                unit = desired_units[p]
                if unit not in unit_rank:
                    unit_rank[unit] = len(unit_rank)
            key = _queue_key_factory(unit_rank, desired_units)
            base = deque(existing)
            sort_stats = timed(lambda: full_sort_merge(base, fresh, key))
            merge_stats = timed(lambda: ordered_merge(base, fresh, key))
            # Correctness: same order.
            self.assertEqual(
                list(full_sort_merge(base, fresh, key)),
                list(ordered_merge(base, fresh, key)),
            )
            rows.append({
                "queue_n": n,
                "added": add_n,
                "full_sort": sort_stats,
                "ordered_merge": merge_stats,
                "merge_faster": merge_stats["ms_median"] < sort_stats["ms_median"],
            })

        # Unit cache memory coarse estimate after a tiny scene.
        engine = Engine()
        engine.bind({
            "session_id": "bench",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        from su2mc_core.engine import IDENTITY
        cube = {
            "vertices": [
                [0, 0, 0], [1, 0, 0], [1, 1, 0], [0, 1, 0],
                [0, 0, 1], [1, 0, 1], [1, 1, 1], [0, 1, 1],
            ],
            "triangles": [
                [0, 2, 1], [0, 3, 2], [4, 5, 6], [4, 6, 7], [0, 1, 5], [0, 5, 4],
                [1, 2, 6], [1, 6, 5], [2, 3, 7], [2, 7, 6], [3, 0, 4], [3, 4, 7],
            ],
        }
        engine.scene({
            "session_id": "bench",
            "request_id": "1",
            "base_revision": 0,
            "replace": True,
            "scale": 1,
            "origin": [0, 0, 0],
            "block": "minecraft:white_concrete",
            "meshes": {"cube": cube},
            "instances": {"a": {"mesh_id": "cube", "transform": list(IDENTITY)}},
            "deleted": [],
        })
        cache_entries = len(engine._instance_unit_maps)
        cache_cells = sum(len(v) for v in engine._instance_unit_maps.values())

        payload = {
            "ship": "0.10.36",
            "rows": rows,
            "unit_cache": {
                "entries": cache_entries,
                "cells": cache_cells,
                "approx_bytes": cache_cells * 64,
                "note": "coarse estimate; chunk-first vs unit-first switch NOT MEASURED",
            },
        }
        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        out = out_dir / "e29-merge-bench-latest.json"
        out.write_text(json.dumps(payload, indent=2), encoding="utf-8")
        print("E29_MERGE " + json.dumps({
            "rows": [
                {
                    "added": r["added"],
                    "sort_ms": r["full_sort"]["ms_median"],
                    "merge_ms": r["ordered_merge"]["ms_median"],
                    "merge_faster": r["merge_faster"],
                }
                for r in rows
            ],
            "unit_cache": payload["unit_cache"],
        }))
        # Do not assert merge is faster — Timsort may win for tiny adds.
        self.assertEqual(len(rows), 4)


if __name__ == "__main__":
    unittest.main()
