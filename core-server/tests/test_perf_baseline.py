"""Phase 2.2.1 offline Core performance baseline (measurement only)."""
import json
import os
import tempfile
import time
import unittest
from pathlib import Path

from su2mc_core.engine import Engine


def fill_desired(engine, count, block="minecraft:white_concrete"):
    engine.desired = {(i, 80, 0): block for i in range(count)}
    engine.acknowledged = {}
    engine.ready = True
    engine.requeue()


class PerfBaselineTests(unittest.TestCase):
    def test_metrics_hooks_and_write_baseline_report(self):
        rows = []
        for count in (10_000, 100_000):
            with tempfile.TemporaryDirectory() as tmp:
                engine = Engine(state_path=Path(tmp) / "core-state.json")
                engine.bind({
                    "session_id": f"perf-{count}",
                    "world_id": "w",
                    "dimension": "minecraft:overworld",
                    "anchor": [0, 80, 0],
                    "owned": [],
                })
                fill_desired(engine, count)
                started = time.perf_counter()
                batches = 0
                while engine.remaining:
                    batch = engine.batch(f"perf-{count}")
                    if batch.get("type") != "batch":
                        break
                    results = ["ok"] * len(batch["operations"])
                    engine.ack({
                        "session_id": f"perf-{count}",
                        "batch_id": batch["batch_id"],
                        "results": results,
                    })
                    batches += 1
                    if batches > (count // 512) + 5:
                        self.fail("batch loop did not converge")
                wall_ms = (time.perf_counter() - started) * 1000.0
                metrics = engine.metrics
                self.assertGreater(metrics.get("requeue_calls", 0), 0)
                self.assertGreater(metrics.get("persist_calls", 0), 0)
                rows.append({
                    "n": count,
                    "batches": batches,
                    "wall_ms": round(wall_ms, 1),
                    "requeue_ms": metrics.get("requeue_ms", 0),
                    "requeue_calls": metrics.get("requeue_calls", 0),
                    "persist_ms": metrics.get("persist_ms", 0),
                    "persist_calls": metrics.get("persist_calls", 0),
                    "persist_bytes": metrics.get("persist_bytes", 0),
                })

        # Optional larger scales when SU2MC_PERF_LARGE=1
        if os.environ.get("SU2MC_PERF_LARGE") == "1":
            for count in (500_000, 1_000_000):
                with tempfile.TemporaryDirectory() as tmp:
                    engine = Engine(state_path=Path(tmp) / "core-state.json")
                    engine.bind({
                        "session_id": f"perf-{count}",
                        "world_id": "w",
                        "dimension": "minecraft:overworld",
                        "anchor": [0, 80, 0],
                        "owned": [],
                    })
                    fill_desired(engine, count)
                    started = time.perf_counter()
                    # Measure one requeue + one persist only for large N (full ACK loop is too slow for CI).
                    engine.requeue()
                    engine.persist()
                    wall_ms = (time.perf_counter() - started) * 1000.0
                    rows.append({
                        "n": count,
                        "batches": "sample-only",
                        "wall_ms": round(wall_ms, 1),
                        "requeue_ms": engine.perf.get("requeue_ms", 0),
                        "requeue_calls": 1,
                        "persist_ms": engine.perf.get("persist_ms", 0),
                        "persist_calls": 1,
                        "persist_bytes": engine.perf.get("persist_bytes", 0),
                    })

        report = Path(__file__).resolve().parents[2] / "docs" / "phase22-perf-baseline.md"
        lines = [
            "# Phase 2.2.1 Core performance baseline\n\n",
            "Synthetic bind + full ACK drain (batch size 512). Measurement only — no latency SLO.\n\n",
            "| N | batches | wall_ms | requeue_ms | requeue_calls | persist_ms | persist_calls | persist_bytes |\n",
            "|---|---:|---:|---:|---:|---:|---:|---:|\n",
        ]
        for row in rows:
            lines.append(
                f"| {row['n']:,} | {row['batches']} | {row['wall_ms']} | {row['requeue_ms']} | "
                f"{row['requeue_calls']} | {row['persist_ms']} | {row['persist_calls']} | {row['persist_bytes']:,} |\n"
            )
        lines.append("\nRun with `SU2MC_PERF_LARGE=1` to include 500k/1M single requeue+persist samples.\n")
        report.write_text("".join(lines), encoding="utf-8")
        self.assertTrue(report.is_file())


if __name__ == "__main__":
    unittest.main()
