"""E29-P03: wall-clock compare full sort vs ordered merge / production _merge_into_dispatch."""

from __future__ import annotations

import json
import statistics
import time
import unittest
from collections import deque
from pathlib import Path

from su2mc_core.engine import Engine, IDENTITY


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


def make_fresh(existing_sorted, add_n, placement):
    """Build add_n positions relative to existing even-x lattice."""
    n = len(existing_sorted)
    if placement == "front":
        return [(i * 2 + 1, 80, 0) for i in range(add_n)]
    if placement == "tail":
        start = n
        return [((start + i) * 2 + 1, 80, 0) for i in range(add_n)]
    if placement == "middle":
        mid = n // 2
        return [((mid // 2 + i) * 2 + 1, 80, 0) for i in range(add_n)]
    # uniform: spread across the x span
    step = max(n // max(add_n, 1), 1)
    return [((i * step) * 2 + 1, 80, 0) for i in range(add_n)]


class MergeBenchTests(unittest.TestCase):
    def test_100k_merge_vs_full_sort_placements(self):
        n = 100_000
        existing_raw = [(i * 2, 80, 0) for i in range(n)]
        desired_units = {p: f"u{p[0] // 64}" for p in existing_raw}
        unit_rank = {}
        for p in existing_raw:
            unit = desired_units[p]
            if unit not in unit_rank:
                unit_rank[unit] = len(unit_rank)
        key = _queue_key_factory(unit_rank, desired_units)
        existing = deque(sorted(existing_raw, key=key))

        rows = []
        for placement in ("front", "middle", "tail", "uniform"):
            for add_n in (1, 10, 100, 1000):
                fresh = make_fresh(list(existing), add_n, placement)
                for p in fresh:
                    desired_units[p] = f"u{p[0] // 64}"
                    unit = desired_units[p]
                    if unit not in unit_rank:
                        unit_rank[unit] = len(unit_rank)
                key = _queue_key_factory(unit_rank, desired_units)
                base = deque(existing)
                sort_stats = timed(lambda b=base, f=fresh, k=key: full_sort_merge(b, f, k))
                merge_stats = timed(lambda b=base, f=fresh, k=key: ordered_merge(b, f, k))
                self.assertEqual(
                    list(full_sort_merge(base, fresh, key)),
                    list(ordered_merge(base, fresh, key)),
                )
                rows.append({
                    "queue_n": n,
                    "placement": placement,
                    "added": add_n,
                    "full_sort": sort_stats,
                    "ordered_merge": merge_stats,
                    "merge_faster": merge_stats["ms_median"] < sort_stats["ms_median"],
                })

        # Production _merge_into_dispatch on a live Engine (smaller n for speed).
        prod_rows = []
        engine = Engine()
        engine.bind({
            "session_id": "bench",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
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
        # Seed a dense desired/dispatch via direct structure for merge timing.
        prod_n = 20_000
        positions = [(i, 80, 0) for i in range(prod_n)]
        engine.desired = {p: "minecraft:white_concrete" for p in positions}
        engine.desired_units = {p: f"u{p[0] // 64}" for p in positions}
        engine._rebuild_unit_ranks(set(positions))
        engine.dispatch_order = deque(sorted(positions, key=engine._queue_key))
        engine._in_dispatch = set(engine.dispatch_order)
        for placement in ("front", "middle", "tail", "uniform"):
            add_n = 100
            if placement == "front":
                added = [(-i - 1, 80, 0) for i in range(add_n)]
            elif placement == "tail":
                added = [(prod_n + i, 80, 0) for i in range(add_n)]
            elif placement == "middle":
                added = [(prod_n // 2, 80, i + 1) for i in range(add_n)]
            else:
                added = [(i * (prod_n // add_n) + 1, 81, 0) for i in range(add_n)]
            for p in added:
                engine.desired[p] = "minecraft:orange_concrete"
                engine.desired_units[p] = f"u{p[0] // 64}"
            # Reset dispatch to base then merge.
            base_order = deque(sorted(positions, key=engine._queue_key))

            def run_prod(base=base_order, fresh=added):
                engine.dispatch_order = deque(base)
                engine._in_dispatch = set(base)
                engine._merge_into_dispatch(fresh)

            prod_stats = timed(run_prod, repeats=5)
            prod_rows.append({
                "placement": placement,
                "added": add_n,
                "queue_n": prod_n,
                "production_merge": prod_stats,
            })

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
            "ship": "0.10.37",
            "rows": rows,
            "production_merge_rows": prod_rows,
            "unit_cache": {
                "entries": cache_entries,
                "cells": cache_cells,
                "approx_bytes": cache_cells * 64,
                "note": "coarse estimate; chunk-first vs unit-first switch NOT MEASURED",
            },
        }
        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        (out_dir / "e29-merge-bench-latest.json").write_text(
            json.dumps(payload, indent=2), encoding="utf-8"
        )
        print("E29_MERGE " + json.dumps({
            "placements": sorted({r["placement"] for r in rows}),
            "sample": [
                {
                    "placement": r["placement"],
                    "added": r["added"],
                    "sort_ms": r["full_sort"]["ms_median"],
                    "merge_ms": r["ordered_merge"]["ms_median"],
                }
                for r in rows if r["added"] in (1, 1000) and r["placement"] in ("front", "tail")
            ],
            "production": prod_rows,
        }))
        self.assertEqual(len(rows), 16)
        self.assertEqual(len(prod_rows), 4)


if __name__ == "__main__":
    unittest.main()
