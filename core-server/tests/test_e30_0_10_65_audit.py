"""Regression tests for deep-audit fixes across core-server."""

from __future__ import annotations

import json
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.engine import Conflict, Engine
from su2mc_core.payload_uploads import PayloadUploads
from su2mc_core.persistence import Persistence, record_checksum
from su2mc_core.uploads import SCENE_UPLOAD_RESTARTED, SceneUploads


def _cube():
    return {
        "vertices": [
            [0, 0, 0], [1, 0, 0], [1, 1, 0], [0, 1, 0],
            [0, 0, 1], [1, 0, 1], [1, 1, 1], [0, 1, 1],
        ],
        "triangles": [
            [0, 2, 1], [0, 3, 2], [4, 5, 6], [4, 6, 7], [0, 1, 5], [0, 5, 4],
            [1, 2, 6], [1, 6, 5], [2, 3, 7], [2, 7, 6], [3, 0, 4], [3, 4, 7],
        ],
    }


class DeepAuditCoreTests(unittest.TestCase):
    def test_payload_receipt_replay_does_not_hash_foreign_staging(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            engine.bind({
                "session_id": "s1",
                "world_id": "w1",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            payloads = PayloadUploads(engine)
            try:
                # Commit R1 undo successfully so receipt is cached and staging cleared.
                payloads.part({
                    "session_id": "s1",
                    "request_id": "r1",
                    "kind": "undo",
                    "index": 0,
                    "text": json.dumps([[0, 80, 0]]),
                    "undo_id": "u1",
                })
                payloads.commit_undo({
                    "session_id": "s1",
                    "request_id": "r1",
                    "parts": 1,
                    "undo_id": "u1",
                    "epoch": 0,
                    "world_id": "w1",
                    "dimension": "minecraft:overworld",
                })
                # Start uploading R2 into self.path.
                payloads.part({
                    "session_id": "s1",
                    "request_id": "r2",
                    "kind": "undo",
                    "index": 0,
                    "text": json.dumps([[5, 80, 5]]),
                    "undo_id": "u2",
                })
                # Delayed idempotent retry of R1 must NOT hash R2's staging bytes.
                replayed = payloads.commit_undo({
                    "session_id": "s1",
                    "request_id": "r1",
                    "parts": 1,
                    "undo_id": "u1",
                    "epoch": 0,
                    "world_id": "w1",
                    "dimension": "minecraft:overworld",
                })
                self.assertEqual(replayed["binding"]["session_id"], "s1")
            finally:
                payloads.close()

    def test_compact_wal_and_promote_bak_recover_from_corrupt_bak(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            primary = Path(tmp) / "core-state.json"
            bak = Path(tmp) / "core-state.json.bak"
            engine = Engine(state_path=primary)
            engine.bind({
                "session_id": "s1",
                "world_id": "w1",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            # Advance WAL past LSN 1 and compact so WAL starts at LSN > 1.
            engine.store.append_transaction({
                "type": "scene_job",
                "session_id": "s1",
                "request_id": "req-0",
                "state": "complete",
            })
            engine._mark_applied(engine.store.next_lsn - 1)
            engine._durable_checkpoint(promote_bak=True)
            engine.store.append_transaction({
                "type": "scene_job",
                "session_id": "s1",
                "request_id": "req-1",
                "state": "complete",
            })
            engine._mark_applied(engine.store.next_lsn - 1)

            # Corrupt .bak and clear cached bak_lsn (simulating restart or disk glitch).
            bak.write_text("{corrupt-bak", encoding="utf-8")
            engine.store._cached_bak_lsn = None

            # Checkpoint + promote_bak must succeed without WAL LSN gap and repair .bak.
            engine._durable_checkpoint(promote_bak=True)
            reloaded_bak = json.loads(bak.read_text(encoding="utf-8"))
            self.assertEqual(reloaded_bak["binding"]["session_id"], "s1")

    def test_scene_commit_rejects_when_superseded_by_scene_direct(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            uploads = SceneUploads(engine)
            try:
                engine.bind({
                    "session_id": "s1",
                    "world_id": "w1",
                    "dimension": "minecraft:overworld",
                    "anchor": [0, 80, 0],
                })
                body = {
                    "session_id": "s1",
                    "request_id": "req-seg",
                    "base_revision": 0,
                    "scale": 1,
                    "origin": [0, 0, 0],
                    "block": "minecraft:stone",
                    "meshes": {"m": _cube()},
                    "instances": {
                        "i": {
                            "mesh_id": "m",
                            "transform": [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1],
                        }
                    },
                }
                uploads.part({"session_id": "s1", "request_id": "req-seg", "index": 0, "text": json.dumps(body)})
                uploads.commit({"session_id": "s1", "request_id": "req-seg", "parts": 1})
                deadline = time.monotonic() + 10
                while time.monotonic() < deadline:
                    if engine.scene_job and engine.scene_job.get("state") == "complete":
                        break
                    time.sleep(0.02)
                self.assertEqual(engine.scene_job["state"], "complete")

                # Direct scene replaces engine.scene_job (and bumps revision).
                direct = {**body, "request_id": "req-direct", "base_revision": engine.revision}
                engine.scene_direct(direct)
                # Delayed commit for req-seg must raise SCENE_UPLOAD_RESTARTED, not 200 OK.
                with self.assertRaises(Conflict) as ctx:
                    uploads.commit({"session_id": "s1", "request_id": "req-seg", "parts": 1})
                self.assertEqual(ctx.exception.code, SCENE_UPLOAD_RESTARTED)
            finally:
                uploads.close()

    def test_ack_survives_periodic_checkpoint_failure(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            engine.bind({
                "session_id": "s1",
                "world_id": "w1",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            engine.scene_direct({
                "session_id": "s1",
                "request_id": "req-1",
                "base_revision": 0,
                "scale": 1,
                "origin": [0, 0, 0],
                "block": "minecraft:stone",
                "meshes": {"m": _cube()},
                "instances": {
                    "i": {
                        "mesh_id": "m",
                        "transform": [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1],
                    }
                },
            })
            batch = engine.batch("s1")
            # PERF-03: ACK only marks checkpoint pending; failure must not fail ACK.
            status = engine.ack({
                "session_id": "s1",
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })
            self.assertEqual(status["inflight"], 0)
            self.assertTrue(engine._periodic_checkpoint_pending)
            # Sync path soft-fails and keeps the flag for a later retry (R-3).
            job = {
                "value": {"format": 1, "checkpoint_lsn": 1},
                "up_to": 1,
                "state_path": engine.state_path,
            }
            with patch.object(engine, "_prepare_periodic_checkpoint_job", return_value=job):
                with patch(
                    "su2mc_core.engine.write_snapshot",
                    side_effect=OSError("transient lock"),
                ):
                    with engine.lock:
                        engine._run_deferred_periodic_checkpoint()
            self.assertTrue(engine._periodic_checkpoint_pending)

    def test_ack_next_defers_checkpoint_off_hot_path(self):
        """R-3: ack-next must return the next batch before paying periodic checkpoint."""
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            engine.bind({
                "session_id": "s1",
                "world_id": "w1",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            engine.scene_direct({
                "session_id": "s1",
                "request_id": "req-1",
                "base_revision": 0,
                "scale": 1,
                "origin": [0, 0, 0],
                "block": "minecraft:stone",
                "meshes": {"m": _cube()},
                "instances": {
                    "i": {
                        "mesh_id": "m",
                        "transform": [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1],
                    }
                },
            })
            batch = engine.batch("s1")
            ran = {"checkpoint": False}

            def mark_checkpoint():
                ran["checkpoint"] = True

            started = []

            class ImmediateThread:
                def __init__(self, target=None, name=None, daemon=None):
                    self._target = target

                def start(self):
                    started.append(True)
                    # Do not run target here — proves ack_next returned without waiting.

            with patch.object(engine, "_safe_background_checkpoint", side_effect=mark_checkpoint):
                with patch("su2mc_core.engine.threading.Thread", ImmediateThread):
                    reply = engine.ack_next({
                        "session_id": "s1",
                        "batch_id": batch["batch_id"],
                        "results": ["ok"] * len(batch["operations"]),
                    })
            self.assertIn("next", reply)
            self.assertTrue(started)
            self.assertFalse(ran["checkpoint"])
            self.assertTrue(engine._periodic_checkpoint_pending)

    def test_repair_wal_tail_advances_next_lsn_past_trailing_dead_record(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            primary = Path(tmp) / "core-state.json"
            wal = Path(tmp) / "core-runtime.wal"
            store = Persistence(primary, repair=False)
            live = {
                "lsn": 1,
                "type": "scene_job",
                "session_id": "s1",
                "request_id": "r1",
                "state": "complete",
            }
            live["checksum"] = record_checksum(live)
            dead = {
                "lsn": 2,
                "type": "undo_applied",
                "session_id": "s1",
                "positions": [[0, 80, 0]],
            }
            dead["checksum"] = record_checksum(dead)
            wal.write_text(
                json.dumps(live, separators=(",", ":")) + "\n"
                + json.dumps(dead, separators=(",", ":")) + "\n",
                encoding="utf-8",
            )
            store.repair_wal_tail()
            self.assertEqual(store.next_lsn, 3)

    def test_stale_epoch_undo_sets_seq_floor_for_unacked_inflight_position(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            engine.bind({
                "session_id": "s1",
                "world_id": "w1",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            engine.scene_direct({
                "session_id": "s1",
                "request_id": "req-1",
                "base_revision": 0,
                "scale": 1,
                "origin": [0, 0, 0],
                "block": "minecraft:stone",
                "meshes": {"m": _cube()},
                "instances": {
                    "i": {
                        "mesh_id": "m",
                        "transform": [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1],
                    }
                },
            })
            batch = engine.batch("s1")
            pos = tuple(batch["operations"][0]["pos"])
            self.assertNotIn(pos, engine.acknowledged)
            # Advance revoke_epoch so the undo below is stale-epoch.
            engine.revoke_epoch = 2
            engine.undo({
                "session_id": "s1",
                "positions": [list(pos)],
                "undo_id": "u-stale",
                "epoch": 1,
                "world_id": "w1",
                "dimension": "minecraft:overworld",
            })
            # Delayed ACK for the earlier batch must NOT resurrect ownership at `pos`.
            engine.ack({
                "session_id": "s1",
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })
            self.assertNotIn(pos, engine.acknowledged)

    def test_r17_02_unbind_clears_binding_and_is_idempotent(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            engine.bind({
                "session_id": "s1",
                "world_id": "w1",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            gen_before = engine.bind_generation
            status = engine.unbind({"session_id": "s1"})
            self.assertIsNone(status["binding"])
            self.assertFalse(status["ready"])
            self.assertGreater(engine.bind_generation, gen_before)
            # Idempotent on repeat or foreign session.
            again = engine.unbind({"session_id": "s1"})
            self.assertIsNone(again["binding"])

    def test_d14_01_content_sha256_rejects_cleared_staging_content_swap(self):
        import hashlib
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            payloads = PayloadUploads(engine)
            try:
                body_a = json.dumps([{"pos": [0, 80, 0], "block": "minecraft:stone"}], separators=(",", ":"))
                sha_a = hashlib.sha256(body_a.encode("utf-8")).hexdigest()
                sha_b = hashlib.sha256(b"different-body").hexdigest()
                payloads.part({
                    "session_id": "s1", "request_id": "r-sha", "kind": "bind", "index": 0, "text": body_a,
                })
                commit_a = {
                    "session_id": "s1", "request_id": "r-sha", "parts": 1,
                    "world_id": "w1", "dimension": "minecraft:overworld", "anchor": [0, 80, 0],
                    "content_sha256": sha_a,
                }
                payloads.commit_bind(commit_a)
                # Staging is now cleared; replay with same content_sha256 succeeds, different rejects.
                self.assertEqual(payloads.commit_bind(commit_a)["binding"]["session_id"], "s1")
                with self.assertRaises(Conflict) as ctx:
                    payloads.commit_bind({**commit_a, "content_sha256": sha_b})
                self.assertEqual(ctx.exception.code, "PAYLOAD_COMMIT_CHANGED")
            finally:
                payloads.close()

    def test_d17_01_reverse_upload_emits_structured_conflict_codes(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            engine.bind({
                "session_id": "s1",
                "world_id": "w1",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            base_payload = {
                "session_id": "s1",
                "job_id": "rev-1",
                "radius": 1,
                "blocks": [{"pos": [0, 0, 0], "block": "minecraft:stone", "opaque": True}],
            }
            engine.reverse_upload(base_payload)
            with self.assertRaises(Conflict) as ctx:
                engine.reverse_upload({**base_payload, "job_id": "rev-2"})
            self.assertEqual(ctx.exception.code, "REVERSE_AWAITING_RECEIPT")

            # Simulate concurrent reverse_computing lock held.
            engine.reverse_job = None
            engine.reverse_receipt = None
            engine.reverse_computing.acquire()
            try:
                with self.assertRaises(Conflict) as ctx2:
                    engine.reverse_upload({**base_payload, "job_id": "rev-3"})
                self.assertEqual(ctx2.exception.code, "REVERSE_COMPUTING")
            finally:
                engine.reverse_computing.release()

    def test_r18_01_unbind_rejects_under_recovery_error(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            engine.bind({
                "session_id": "s1",
                "world_id": "w1",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            engine.recovery_error = "simulated recovery fault"
            with self.assertRaises(Conflict) as ctx:
                engine.unbind({"session_id": "s1"})
            self.assertEqual(ctx.exception.code, "RECOVERY_REQUIRED")

    def test_d18_02_staging_append_detects_external_truncation_immediately(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            engine.bind({
                "session_id": "s1",
                "world_id": "w1",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            uploads = SceneUploads(engine)
            payloads = PayloadUploads(engine)
            try:
                uploads.part({"session_id": "s1", "request_id": "r-trunc", "index": 0, "text": '{"a":1'})
                # Externally truncate staging file before part 1 arrives.
                uploads.path.write_bytes(b"")
                with self.assertRaises(Conflict) as ctx:
                    uploads.part({"session_id": "s1", "request_id": "r-trunc", "index": 1, "text": "}"})
                self.assertEqual(ctx.exception.code, "SCENE_STAGING_CORRUPT")
                self.assertTrue(uploads.staging_corrupt)

                payloads.part({"session_id": "s1", "request_id": "p-trunc", "kind": "bind", "index": 0, "text": "[1,"})
                payloads.path.write_bytes(b"")
                with self.assertRaises(Conflict) as ctx2:
                    payloads.part({"session_id": "s1", "request_id": "p-trunc", "kind": "bind", "index": 1, "text": "2]"})
                self.assertEqual(ctx2.exception.code, "PAYLOAD_STAGING_CORRUPT")
                self.assertTrue(payloads.staging_corrupt)
            finally:
                uploads.close()
                payloads.close()


if __name__ == "__main__":
    unittest.main()
