#!/usr/bin/env python3
"""Summarize existing E30-C long-run JSON artifacts (no re-run required)."""

from __future__ import annotations

import json
import statistics
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ARTIFACT = ROOT / ".su2mc"


def load(name: str) -> dict | None:
    path = ARTIFACT / name
    if not path.exists():
        return None
    return json.loads(path.read_text(encoding="utf-8"))


def series(samples: list, key: str) -> list:
    out = []
    for s in samples:
        v = s.get(key)
        if v is not None:
            out.append(v)
    return out


def head_tail_scene_ms(samples: list, head_n: int = 100, tail_n: int = 100) -> dict:
    timed = [(s.get("op", 0), s.get("scene_ms")) for s in samples if s.get("scene_ms")]
    timed.sort(key=lambda x: x[0])
    vals = [v for _, v in timed if v is not None]
    if not vals:
        return {"head_p95": None, "tail_p95": None, "n": 0}
    # samples are sparse; use first/last thirds of timed samples as proxy
    n = len(vals)
    head = vals[: max(1, n // 3)]
    tail = vals[-max(1, n // 3) :]
    def p95(xs):
        if not xs:
            return None
        ordered = sorted(xs)
        idx = min(len(ordered) - 1, int(round(0.95 * (len(ordered) - 1))))
        return ordered[idx]
    return {
        "head_p95": p95(head),
        "tail_p95": p95(tail),
        "head_n": len(head),
        "tail_n": len(tail),
        "note": "sparse samples; head/tail = first/last third of sampled scene_ms",
    }


def summarize_report(label: str, report: dict | None) -> dict:
    if not report:
        return {"label": label, "status": "NOT_FOUND"}
    samples = report.get("samples") or []
    rss = series(samples, "rss_current_bytes")
    heap = series(samples, "heap_current_bytes")
    unit = series(samples, "unit_cache")
    mesh_h = series(samples, "mesh_geometry_hashes")
    snap = series(samples, "snapshot_bytes")
    bak = series(samples, "bak_bytes")
    wal = series(samples, "wal_bytes")
    retired = series(samples, "retired")
    retired_acks = series(samples, "retired_acks")
    undo = series(samples, "processed_undo_ids")
    scene = report.get("scene_ms") or {}
    return {
        "label": label,
        "status": "OK",
        "sha": report.get("sha"),
        "ship": report.get("ship"),
        "ops": report.get("ops"),
        "wall_ms": report.get("wall_ms"),
        "final_desired": report.get("final_desired"),
        "rss_current_bytes": {
            "min": min(rss) if rss else None,
            "max": max(rss) if rss else None,
            "status": "unavailable" if not rss else "ok",
            "note": None if rss else "SU2MC_E30C_MEM not enabled / psutil missing",
        },
        "heap_current_bytes": {
            "min": min(heap) if heap else None,
            "max": max(heap) if heap else None,
            "status": "unavailable" if not heap else "ok",
        },
        "unit_cache": {"start": unit[0] if unit else None, "end": unit[-1] if unit else None},
        "mesh_geometry_hashes": {
            "start": mesh_h[0] if mesh_h else None,
            "end": mesh_h[-1] if mesh_h else None,
        },
        "snapshot_bytes": {"start": snap[0] if snap else None, "end": snap[-1] if snap else None},
        "bak_bytes": {"start": bak[0] if bak else None, "end": bak[-1] if bak else None},
        "wal_bytes": {
            "start": wal[0] if wal else None,
            "end": wal[-1] if wal else None,
            "max": max(wal) if wal else None,
            "min": min(wal) if wal else None,
        },
        "retired": {"max": max(retired) if retired else None, "end": retired[-1] if retired else None},
        "retired_acks": {
            "max": max(retired_acks) if retired_acks else None,
            "end": retired_acks[-1] if retired_acks else None,
        },
        "processed_undo_ids": {
            "max": max(undo) if undo else None,
            "end": undo[-1] if undo else None,
        },
        "scene_ms": scene,
        "head_vs_tail": head_tail_scene_ms(samples),
        "sample_count": len(samples),
    }


def main() -> None:
    rows = [
        summarize_report("mid-A", load("e30c-mode-a-mid-latest.json")),
        summarize_report("100-A", load("e30c-mode-a-100-latest.json")),
        summarize_report("500-A", load("e30c-mode-a-500-latest.json")),
        summarize_report("mid-B", load("e30c-mode-b-mid-latest.json")),
        summarize_report("100-B", load("e30c-mode-b-100-latest.json")),
        summarize_report("500-B", load("e30c-mode-b-500-latest.json")),
    ]
    out = {
        "ship": "0.10.42",
        "source": "existing .su2mc/*-latest.json (no re-run)",
        "rows": rows,
    }
    path = ARTIFACT / "e30c-resource-summary-0.10.42.json"
    path.write_text(json.dumps(out, indent=2), encoding="utf-8")
    print(json.dumps({"wrote": str(path), "rows": len(rows)}, indent=2))
    # Brief console table for 500-A
    a500 = next((r for r in rows if r["label"] == "500-A"), None)
    if a500 and a500.get("status") == "OK":
        print("500-A scene_ms", a500.get("scene_ms"))
        print("500-A wal", a500.get("wal_bytes"))
        print("500-A head_vs_tail", a500.get("head_vs_tail"))
        print("500-A unit_cache", a500.get("unit_cache"))
        print("500-A rss", a500.get("rss_current_bytes"))


if __name__ == "__main__":
    main()
