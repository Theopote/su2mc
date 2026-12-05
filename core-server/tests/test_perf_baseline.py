"""Phase 2.2 Core performance baseline helpers (measurement + convergence)."""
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


def metric_snapshot(engine):
    keys = (
        "requeue_ms", "requeue_calls", "queue_update_ms", "queue_update_calls",
        "persist_ms", "persist_calls", "persist_bytes",
        "snapshot_bytes", "snapshot_calls", "backup_bytes",
        "wal_bytes", "wal_calls", "wal_ms",
    )
    return {key: engine.metrics.get(key, 0) for key in keys}


def metric_delta(before, after):
    return {key: after.get(key, 0) - before.get(key, 0) for key in before}


def drain_ack(engine, session, count):
    before = metric_snapshot(engine)
    started = time.perf_counter()
    batches = 0
    while engine.remaining or engine.inflight:
        batch = engine.batch(session)
        if batch.get("type") != "batch":
            if engine.remaining:
                raise AssertionError("idle while remaining positions exist")
            break
        results = ["ok"] * len(batch["operations"])
        engine.ack({
            "session_id": session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        batches += 1
        if batches > (count // 512) + 5:
            raise AssertionError("batch loop did not converge")
    wall_ms = (time.perf_counter() - started) * 1000.0
    delta = metric_delta(before, metric_snapshot(engine))
    return batches, wall_ms, delta


class PerfBaselineTests(unittest.TestCase):
    def test_ack_drain_metrics_and_convergence(self):
        rows = []
        for count in (10_000, 100_000):
            with tempfile.TemporaryDirectory() as tmp:
                engine = Engine(state_path=Path(tmp) / "core-state.json")
                session = f"perf-{count}"
                engine.bind({
                    "session_id": session,
                    "world_id": "w",
                    "dimension": "minecraft:overworld",
                    "anchor": [0, 80, 0],
                    "owned": [],
                })
                fill_desired(engine, count)
                rebuilds_before_drain = engine.metrics.get("requeue_calls", 0)
                batches, wall_ms, delta = drain_ack(engine, session, count)
                self.assertEqual(engine.desired, engine.acknowledged)
                self.assertFalse(engine.remaining)
                self.assertIsNone(engine.inflight)
                # Normal ACK must not full-rebuild the queue.
                self.assertEqual(engine.metrics.get("requeue_calls", 0), rebuilds_before_drain)
                self.assertGreater(delta.get("queue_update_calls", 0), 0)
                self.assertLessEqual(delta.get("requeue_calls", 0), 0)
                # Accept goals (not guarantees): full snapshots ≪ batch count; wall much lower than 2.2.1.
                self.assertLessEqual(
                    delta.get("snapshot_calls", 0),
                    20,
                    f"expected ≤20 full snapshots during {count} ACK drain, got {delta.get('snapshot_calls')}",
                )
                self.assertGreater(delta.get("wal_calls", 0), 0)
                rows.append({
                    "n": count,
                    "batches": batches,
                    "wall_ms": round(wall_ms, 1),
                    "requeue_ms": round(delta.get("requeue_ms", 0), 3),
                    "requeue_calls": int(delta.get("requeue_calls", 0)),
                    "queue_update_ms": round(delta.get("queue_update_ms", 0), 3),
                    "queue_update_calls": int(delta.get("queue_update_calls", 0)),
                    "persist_ms": round(delta.get("persist_ms", 0), 3),
                    "persist_calls": int(delta.get("persist_calls", 0)),
                    "persist_bytes": int(delta.get("persist_bytes", 0)),
                    "snapshot_bytes": int(delta.get("snapshot_bytes", 0)),
                    "snapshot_calls": int(delta.get("snapshot_calls", 0)),
                    "backup_bytes": int(delta.get("backup_bytes", 0)),
                    "wal_bytes": int(delta.get("wal_bytes", 0)),
                    "wal_calls": int(delta.get("wal_calls", 0)),
                })

        # Optional larger scales when SU2MC_PERF_LARGE=1 (sample only).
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
                    engine.requeue()
                    engine.persist()
                    wall_ms = (time.perf_counter() - started) * 1000.0
                    rows.append({
                        "n": count,
                        "batches": "sample-only",
                        "wall_ms": round(wall_ms, 1),
                        "requeue_ms": engine.perf.get("requeue_ms", 0),
                        "requeue_calls": 1,
                        "queue_update_ms": 0,
                        "queue_update_calls": 0,
                        "persist_ms": engine.perf.get("persist_ms", 0),
                        "persist_calls": 1,
                        "persist_bytes": engine.perf.get("persist_bytes", 0),
                    })

        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        out_path = out_dir / "perf-baseline-latest.json"
        out_path.write_text(json.dumps(rows, indent=2), encoding="utf-8")
        self.assertTrue(out_path.is_file())

        # Explicit capture only — never rewrite frozen baselines from default unittest.
        if os.environ.get("SU2MC_PERF_WRITE_DOCS") == "1":
            report = Path(__file__).resolve().parents[2] / "docs" / "phase223-wal-baseline.md"
            lines = [
                "# Phase 2.2.3b Batch/ACK WAL baseline\n\n",
                "Synthetic bind + full ACK drain with production `batch_issued` / `batch_ack` WAL. "
                "`persist_bytes` here is snapshot+backup+wal (not apples-to-apples with Phase 2.2.1 "
                "full-snapshot-only `persist_bytes`). Prefer `snapshot_bytes` / `wal_bytes` deltas.\n\n",
                "| N | batches | wall_ms | requeue_ms | queue_update_ms | snapshot_calls | "
                "snapshot_bytes | wal_calls | wal_bytes | persist_ms | persist_bytes |\n",
                "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n",
            ]
            for row in rows:
                lines.append(
                    f"| {row['n']:,} | {row['batches']} | {row['wall_ms']} | {row['requeue_ms']} | "
                    f"{row['queue_update_ms']} | {row.get('snapshot_calls', 0)} | "
                    f"{row.get('snapshot_bytes', 0):,} | {row.get('wal_calls', 0)} | "
                    f"{row.get('wal_bytes', 0):,} | {row['persist_ms']} | {row['persist_bytes']:,} |\n"
                )
            lines.append(
                "\nDefault unittest writes `.su2mc/perf-baseline-latest.json` only. "
                "Set `SU2MC_PERF_WRITE_DOCS=1` to refresh this comparison document.\n"
            )
            report.write_text("".join(lines), encoding="utf-8")


if __name__ == "__main__":
    unittest.main()
