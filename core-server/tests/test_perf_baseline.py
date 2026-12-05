"""Phase 2.2 Core performance baseline helpers (measurement + convergence)."""
import json
import os
import tempfile
import time
import unittest
from pathlib import Path

from su2mc_core.engine import Engine
from test_persistence import assert_engine_state_equal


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
        "wal_scan_calls", "wal_scan_ms", "wal_fsync_ms", "wal_encode_ms", "wal_write_ms",
        "compact_ms", "compact_bytes",
    )
    return {key: engine.metrics.get(key, 0) for key in keys}


def metric_delta(before, after):
    return {key: after.get(key, 0) - before.get(key, 0) for key in before}


def drain_ack(engine, session, count):
    before = metric_snapshot(engine)
    # Hot-path repair scans should stay flat across the drain.
    scans_before = engine.store.metrics.get("wal_scan_calls", 0) if engine.store else 0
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
    scans_after = engine.store.metrics.get("wal_scan_calls", 0) if engine.store else 0
    delta["wal_scan_calls_drain"] = scans_after - scans_before
    return batches, wall_ms, delta


class PerfBaselineTests(unittest.TestCase):
    def test_ack_drain_metrics_and_convergence(self):
        rows = []
        counts = [10_000, 100_000]
        if os.environ.get("SU2MC_PERF_LARGE") == "1":
            counts.append(500_000)
        for count in counts:
            with tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / "core-state.json"
                engine = Engine(state_path=path)
                session = f"perf-{count}"
                engine.bind({
                    "session_id": session,
                    "world_id": "w",
                    "dimension": "minecraft:overworld",
                    "anchor": [0, 80, 0],
                    "owned": [],
                })
                fill_desired(engine, count)
                # Scene-equivalent durable base before timing.
                engine._durable_checkpoint(promote_bak=True)
                rebuilds_before_drain = engine.metrics.get("requeue_calls", 0)
                batches, wall_ms, delta = drain_ack(engine, session, count)
                self.assertEqual(engine.desired, engine.acknowledged)
                self.assertFalse(engine.remaining)
                self.assertIsNone(engine.inflight)
                self.assertEqual(engine.metrics.get("requeue_calls", 0), rebuilds_before_drain)
                self.assertGreater(delta.get("queue_update_calls", 0), 0)
                self.assertLessEqual(delta.get("requeue_calls", 0), 0)
                self.assertLessEqual(
                    delta.get("snapshot_calls", 0),
                    20,
                    f"expected ≤20 full snapshots during {count} ACK drain, got {delta.get('snapshot_calls')}",
                )
                self.assertGreater(delta.get("wal_calls", 0), 0)
                # Hot append must not full-rescan WAL history.
                self.assertEqual(
                    delta.get("wal_scan_calls_drain", 0),
                    0,
                    f"hot-path WAL repair scans during {count} drain: {delta.get('wal_scan_calls_drain')}",
                )
                # Restart must restore identical business state.
                restored = Engine(state_path=path)
                assert_engine_state_equal(self, engine, restored, f"perf-{count}")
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
                    "wal_scan_calls": int(delta.get("wal_scan_calls_drain", 0)),
                    "wal_fsync_ms": round(delta.get("wal_fsync_ms", 0), 3),
                    "wal_encode_ms": round(delta.get("wal_encode_ms", 0), 3),
                    "wal_write_ms": round(delta.get("wal_write_ms", 0), 3),
                    "compact_ms": round(delta.get("compact_ms", 0), 3),
                    "storage_ms": round(
                        delta.get("persist_ms", 0) + delta.get("compact_ms", 0), 3
                    ),
                    "storage_bytes": int(delta.get("persist_bytes", 0))
                    + int(delta.get("compact_bytes", 0)),
                })

        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        out_path = out_dir / "perf-baseline-latest.json"
        out_path.write_text(json.dumps(rows, indent=2), encoding="utf-8")
        self.assertTrue(out_path.is_file())

        if os.environ.get("SU2MC_PERF_WRITE_DOCS") == "1":
            report = Path(__file__).resolve().parents[2] / "docs" / "phase223-wal-baseline.md"
            lines = [
                "# Phase 2.2.3c WAL performance baseline\n\n",
                "Synthetic bind + scene checkpoint + full ACK drain. "
                "`persist_bytes` = snapshot+backup+wal. "
                "`storage_ms`/`storage_bytes` = persist + compact. "
                "Hot-path `wal_scan_calls` must stay 0 during drain.\n\n",
                "| N | batches | wall_ms | snapshot_calls | wal_calls | wal_scan_calls | "
                "wal_fsync_ms | wal_encode_ms | wal_write_ms | compact_ms | persist_ms | "
                "storage_ms | persist_bytes | storage_bytes |\n",
                "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n",
            ]
            for row in rows:
                lines.append(
                    f"| {row['n']:,} | {row['batches']} | {row['wall_ms']} | "
                    f"{row.get('snapshot_calls', 0)} | {row.get('wal_calls', 0)} | "
                    f"{row.get('wal_scan_calls', 0)} | {row.get('wal_fsync_ms', 0)} | "
                    f"{row.get('wal_encode_ms', 0)} | {row.get('wal_write_ms', 0)} | "
                    f"{row.get('compact_ms', 0)} | {row['persist_ms']} | "
                    f"{row.get('storage_ms', 0)} | {row['persist_bytes']:,} | "
                    f"{row.get('storage_bytes', 0):,} |\n"
                )
            lines.append(
                "\nDefault unittest writes `.su2mc/perf-baseline-latest.json` only. "
                "Set `SU2MC_PERF_WRITE_DOCS=1` to refresh this document. "
                "`SU2MC_PERF_LARGE=1` adds a 500k full ACK drain.\n"
            )
            report.write_text("".join(lines), encoding="utf-8")


if __name__ == "__main__":
    unittest.main()
