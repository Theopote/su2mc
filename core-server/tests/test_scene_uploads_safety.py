"""E26-R01/R02: SceneUploads append rollback + TTL vs compute protection."""

from __future__ import annotations

import json
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.engine import Conflict, Engine, IDENTITY
from su2mc_core.uploads import (
    SceneUploads, UPLOAD_TTL_SECONDS, SCENE_STAGING_CORRUPT, SCENE_WRITE_FAILED, SCENE_BUSY,
    SCENE_UPLOAD_RESTARTED, SCENE_SEGMENT_OUT_OF_ORDER, SCENE_UPLOAD_EXPIRED,
    SCENE_UPLOAD_INCOMPLETE,
)
import su2mc_core.uploads as uploads_mod


def cube():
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


def scene_body(request_id="s1"):
    matrix = list(IDENTITY)
    return {
        "session_id": "s",
        "request_id": request_id,
        "base_revision": 0,
        "replace": True,
        "scale": 1,
        "origin": [0, 0, 0],
        "block": "minecraft:white_concrete",
        "meshes": {"cube": cube()},
        "instances": {"one": {"mesh_id": "cube", "transform": matrix}},
        "deleted": [],
    }


class SceneUploadsSafetyTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.engine = Engine(state_path=Path(self.tmp.name) / "core-state.json")
        self.engine.bind({
            "session_id": "s",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.upload = SceneUploads(self.engine)

    def tearDown(self):
        try:
            deadline = time.monotonic() + 5
            while self.engine.scene_job and self.engine.scene_job.get("state") == "computing":
                if time.monotonic() > deadline:
                    break
                time.sleep(0.01)
        except Exception:
            pass
        try:
            self.upload.close()
        except Exception:
            pass
        self.tmp.cleanup()

    def test_append_failure_rolls_back_without_updating_hashes(self):
        text = json.dumps(scene_body("r1"))
        mid = max(1, len(text) // 2)
        self.upload.part({
            "session_id": "s", "request_id": "r1", "index": 0, "text": text[:mid],
        })
        size_before = self.upload.path.stat().st_size
        hashes_before = list(self.upload.hashes)
        bytes_before = self.upload.total_bytes
        self.upload._fail_next_append = True
        with self.assertRaises(Conflict) as raised:
            self.upload.part({
                "session_id": "s", "request_id": "r1", "index": 1, "text": text[mid:],
            })
        self.assertEqual(raised.exception.code, SCENE_WRITE_FAILED)
        self.assertEqual(self.upload.path.stat().st_size, size_before)
        self.assertEqual(self.upload.hashes, hashes_before)
        self.assertEqual(self.upload.total_bytes, bytes_before)
        # Retry same segment succeeds (idempotent after rollback).
        self.upload.part({
            "session_id": "s", "request_id": "r1", "index": 1, "text": text[mid:],
        })
        self.assertEqual(len(self.upload.hashes), 2)

    def test_mid_append_partial_bytes_truncated(self):
        text = json.dumps(scene_body("r2"))
        self.upload._fail_mid_append_after = 8
        with self.assertRaises(Conflict) as raised:
            self.upload.part({
                "session_id": "s", "request_id": "r2", "index": 0, "text": text,
            })
        self.assertEqual(raised.exception.code, SCENE_WRITE_FAILED)
        self.assertEqual(self.upload.path.stat().st_size, 0)
        self.assertEqual(self.upload.hashes, [])

    def test_corrupt_blocks_commit(self):
        text = json.dumps(scene_body("r3"))
        self.upload.part({
            "session_id": "s", "request_id": "r3", "index": 0, "text": text,
        })
        self.upload.staging_corrupt = True
        self.upload._staging.corrupt = True
        with self.assertRaises(Conflict) as raised:
            self.upload.commit({"session_id": "s", "request_id": "r3", "parts": 1})
        self.assertEqual(raised.exception.code, SCENE_STAGING_CORRUPT)

    def test_d14_03_commit_rejects_truncated_staging(self):
        """D14-03: external truncate after successful parts must not start voxelize."""
        text = json.dumps(scene_body("trunc"))
        self.upload.part({
            "session_id": "s", "request_id": "trunc", "index": 0, "text": text,
        })
        self.assertGreater(self.upload.total_bytes, 0)
        self.upload.path.write_bytes(b"")
        with self.assertRaises(Conflict) as raised:
            self.upload.commit({"session_id": "s", "request_id": "trunc", "parts": 1})
        self.assertEqual(raised.exception.code, SCENE_STAGING_CORRUPT)
        self.assertTrue(self.upload.staging_corrupt)

    def test_r7_03_restart_order_expired_codes(self):
        """R7-03: restart / out-of-order / expired Conflicts carry machine codes."""
        text = json.dumps(scene_body("r7-03"))
        self.upload.part({
            "session_id": "s", "request_id": "a", "index": 0, "text": text,
        })
        with self.assertRaises(Conflict) as restarted:
            self.upload.part({
                "session_id": "s", "request_id": "b", "index": 1, "text": text,
            })
        self.assertEqual(restarted.exception.code, SCENE_UPLOAD_RESTARTED)
        self.upload.part({
            "session_id": "s", "request_id": "c", "index": 0, "text": text[:10],
        })
        with self.assertRaises(Conflict) as order:
            self.upload.part({
                "session_id": "s", "request_id": "c", "index": 2, "text": text[10:],
            })
        self.assertEqual(order.exception.code, SCENE_SEGMENT_OUT_OF_ORDER)
        self.upload.part({
            "session_id": "s", "request_id": "d", "index": 0, "text": text,
        })
        self.upload.last_activity = time.monotonic() - (UPLOAD_TTL_SECONDS + 10)
        with self.assertRaises(Conflict) as expired:
            self.upload.commit({"session_id": "s", "request_id": "d", "parts": 1})
        self.assertEqual(expired.exception.code, SCENE_UPLOAD_EXPIRED)

    def test_ttl_does_not_wipe_while_computing(self):
        text = json.dumps(scene_body("ttl"))
        self.upload.part({
            "session_id": "s", "request_id": "ttl", "index": 0, "text": text,
        })
        size_before = self.upload.path.stat().st_size
        release = threading.Event()
        started = threading.Event()

        def delayed_scene(*args, **kwargs):
            started.set()
            if not release.wait(5):
                raise TimeoutError("compute wait timed out")
            return None

        with patch.object(self.engine, "scene", side_effect=delayed_scene):
            self.upload.commit({"session_id": "s", "request_id": "ttl", "parts": 1})
            self.assertTrue(started.wait(5))
            self.upload.last_activity = time.monotonic() - (UPLOAD_TTL_SECONDS + 10)
            with self.assertRaises(Conflict) as raised:
                self.upload.part({
                    "session_id": "s",
                    "request_id": "other",
                    "index": 0,
                    "text": text,
                })
            self.assertEqual(raised.exception.code, SCENE_BUSY)
            self.assertEqual(self.upload.path.stat().st_size, size_before)
            release.set()
            deadline = time.monotonic() + 5
            while self.engine.scene_job and self.engine.scene_job.get("state") == "computing":
                if time.monotonic() > deadline:
                    self.fail("compute did not finish")
                time.sleep(0.01)

    def _wait_job(self, want="complete"):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            job = self.engine.scene_job
            if job and job.get("state") == want:
                return
            time.sleep(0.01)
        self.fail(f"scene_job did not reach {want}: {self.engine.scene_job}")

    def test_ttl_after_complete_allows_new_identity(self):
        text_a = json.dumps(scene_body("a"))
        self.upload.part({"session_id": "s", "request_id": "a", "index": 0, "text": text_a})
        self.upload.commit({"session_id": "s", "request_id": "a", "parts": 1})
        self._wait_job("complete")
        self.assertTrue(self.upload.started)
        rev_after_a = self.engine.revision
        self.upload.last_activity = time.monotonic() - (UPLOAD_TTL_SECONDS + 10)
        text_b = json.dumps({**scene_body("b"), "base_revision": rev_after_a})
        self.upload.part({"session_id": "s", "request_id": "b", "index": 0, "text": text_b})
        self.upload.commit({"session_id": "s", "request_id": "b", "parts": 1})
        self._wait_job("complete")
        # E29-P02: identical geometry may keep revision (durable snapshot skipped); identity still advances.
        self.assertGreaterEqual(self.engine.revision, rev_after_a)
        self.assertEqual(self.engine.last_request[0], "b")
        self.assertGreaterEqual(len(self.engine.desired), 1)

    def test_ttl_wipe_fail_retains_identity(self):
        text = json.dumps(scene_body("wipe"))
        self.upload.part({"session_id": "s", "request_id": "wipe", "index": 0, "text": text})
        identity = self.upload.identity
        hashes = list(self.upload.hashes)

        def boom():
            raise Conflict(
                "Scene staging file clear failed; cancel required before retry",
                code=SCENE_STAGING_CORRUPT,
            )

        self.upload._wipe_receiving = boom  # type: ignore[method-assign]
        self.upload.last_activity = time.monotonic() - (UPLOAD_TTL_SECONDS + 10)
        with self.assertRaises(Conflict) as raised:
            self.upload.part({
                "session_id": "s", "request_id": "other", "index": 0, "text": text,
            })
        self.assertEqual(raised.exception.code, SCENE_STAGING_CORRUPT)
        self.assertEqual(self.upload.identity, identity)
        self.assertEqual(self.upload.hashes, hashes)

    def test_commit_replay_after_complete_wiped_file(self):
        text = json.dumps(scene_body("replay"))
        self.upload.part({"session_id": "s", "request_id": "replay", "index": 0, "text": text})
        self.upload.commit({"session_id": "s", "request_id": "replay", "parts": 1})
        self._wait_job("complete")
        # Wipe runs after scene_job flips to complete — wait for empty staging.
        deadline = time.monotonic() + 2
        while self.upload.path.stat().st_size > 0 and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertEqual(self.upload.path.stat().st_size, 0)
        rev = self.engine.revision
        self.upload.staging_corrupt = True
        self.upload._staging.corrupt = True
        again = self.upload.commit({"session_id": "s", "request_id": "replay", "parts": 1})
        self.assertEqual(again["revision"], rev)
        self.assertEqual(self.engine.scene_job["state"], "complete")

    def test_failed_compute_then_ttl_new_upload(self):
        text = json.dumps(scene_body("fail"))
        self.upload.part({"session_id": "s", "request_id": "fail", "index": 0, "text": text})

        def boom(*args, **kwargs):
            raise ValueError("injected voxelize failure")

        with patch.object(self.engine, "scene", side_effect=boom):
            self.upload.commit({"session_id": "s", "request_id": "fail", "parts": 1})
            self._wait_job("failed")
        self.assertTrue(self.upload.started)
        self.upload.last_activity = time.monotonic() - (UPLOAD_TTL_SECONDS + 10)
        text_b = json.dumps(scene_body("after-fail"))
        self.upload.part({"session_id": "s", "request_id": "after-fail", "index": 0, "text": text_b})
        self.upload.commit({"session_id": "s", "request_id": "after-fail", "parts": 1})
        self._wait_job("complete")
        self.assertEqual(self.engine.scene_job["request_id"], "after-fail")

    def test_complete_replay_rejects_parts_mismatch(self):
        text = json.dumps(scene_body("parts-bad"))
        self.upload.part({"session_id": "s", "request_id": "parts-bad", "index": 0, "text": text})
        self.upload.commit({"session_id": "s", "request_id": "parts-bad", "parts": 1})
        self._wait_job("complete")
        deadline = time.monotonic() + 2
        while self.upload.path.stat().st_size > 0 and time.monotonic() < deadline:
            time.sleep(0.01)
        with self.assertRaises(Conflict):
            self.upload.commit({"session_id": "s", "request_id": "parts-bad", "parts": 99})
        with self.assertRaises(Conflict):
            self.upload.commit({"session_id": "s", "request_id": "parts-bad", "parts": "1"})
        ok = self.upload.commit({"session_id": "s", "request_id": "parts-bad", "parts": 1})
        self.assertEqual(ok["revision"], self.engine.revision)

    def test_commit_during_compute_after_ttl_returns_status(self):
        """E27-R07: same-identity commit while computing returns job status, not expired."""
        text = json.dumps(scene_body("ttl-busy"))
        self.upload.part({"session_id": "s", "request_id": "ttl-busy", "index": 0, "text": text})
        hold = threading.Event()

        def slow_scene(*args, **kwargs):
            hold.wait(timeout=5)
            return None

        with patch.object(self.engine, "scene", side_effect=slow_scene):
            self.upload.commit({"session_id": "s", "request_id": "ttl-busy", "parts": 1})
            deadline = time.monotonic() + 2
            while not self._scene_computing() and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertTrue(self._scene_computing())
            self.upload.last_activity = time.monotonic() - (UPLOAD_TTL_SECONDS + 10)
            status = self.upload.commit({"session_id": "s", "request_id": "ttl-busy", "parts": 1})
            self.assertEqual(status["scene_job"]["state"], "computing")
            hold.set()
            self._wait_job("complete")

    def test_commit_during_compute_requires_staging_identity(self):
        """E27-R10: mid-compute replay must match SceneUploads.identity, not only scene_job."""
        text = json.dumps(scene_body("id-busy"))
        self.upload.part({"session_id": "s", "request_id": "id-busy", "index": 0, "text": text})
        hold = threading.Event()

        def slow_scene(*args, **kwargs):
            hold.wait(timeout=5)
            return None

        with patch.object(self.engine, "scene", side_effect=slow_scene):
            self.upload.commit({"session_id": "s", "request_id": "id-busy", "parts": 1})
            deadline = time.monotonic() + 2
            while not self._scene_computing() and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertTrue(self._scene_computing())
            # Job still matches id-busy, but staging identity is forced to another request.
            self.upload.identity = ("s", "other-request")
            with self.assertRaises(Conflict) as raised:
                self.upload.commit({"session_id": "s", "request_id": "id-busy", "parts": 1})
            # Must not take the same_computing soft path (which returns status).
            self.assertIn(
                raised.exception.args[0],
                (
                    "Scene upload incomplete",
                    "Scene computing; retry shortly",
                    "Scene upload expired; resend from segment zero",
                ),
            )
            # Restore identity so same-computing path still works.
            self.upload.identity = ("s", "id-busy")
            status = self.upload.commit({"session_id": "s", "request_id": "id-busy", "parts": 1})
            self.assertEqual(status["scene_job"]["state"], "computing")
            hold.set()
            self._wait_job("complete")

    def test_cancel_mid_upload_clears_receiving_and_allows_new_request(self):
        text = json.dumps(scene_body("mid-up"))
        mid = max(1, len(text) // 2)
        self.upload.part({
            "session_id": "s", "request_id": "mid-up", "index": 0, "text": text[:mid],
        })
        before_desired = dict(self.engine.desired)
        before_ack = dict(self.engine.acknowledged)
        status = self.upload.cancel({"session_id": "s", "request_id": "mid-up"})
        self.assertIsNone(self.upload.identity)
        self.assertEqual(self.upload.hashes, [])
        self.assertEqual(self.engine.desired, before_desired)
        self.assertEqual(self.engine.acknowledged, before_ack)
        self.assertIn("revision", status)
        # Fresh request from segment zero after cancel.
        text_b = json.dumps(scene_body("after-cancel"))
        self.upload.part({
            "session_id": "s", "request_id": "after-cancel", "index": 0, "text": text_b,
        })
        self.upload.commit({"session_id": "s", "request_id": "after-cancel", "parts": 1})
        self._wait_job("complete")
        self.assertEqual(self.engine.scene_job["request_id"], "after-cancel")

    def test_cancel_while_computing_fails_job_without_changing_desired(self):
        text = json.dumps(scene_body("comp-cancel"))
        self.upload.part({
            "session_id": "s", "request_id": "comp-cancel", "index": 0, "text": text,
        })
        hold = threading.Event()
        cancel_seen = threading.Event()

        def slow_voxelize(*args, **kwargs):
            hold.set()
            cancel = kwargs.get("cancel")
            while cancel is not None and not cancel.is_set():
                time.sleep(0.01)
            cancel_seen.set()
            raise ValueError("Voxel computation cancelled")

        before_desired = dict(self.engine.desired)
        with patch("su2mc_core.engine.voxelize", side_effect=slow_voxelize):
            self.upload.commit({"session_id": "s", "request_id": "comp-cancel", "parts": 1})
            self.assertTrue(hold.wait(5))
            self.upload.cancel({"session_id": "s", "request_id": "comp-cancel"})
            self.assertTrue(cancel_seen.wait(5))
            self._wait_job("failed")
        self.assertEqual(self.engine.desired, before_desired)
        self.assertEqual(self.engine.revision, 0)
        self.assertIn("cancelled", self.engine.scene_job.get("error", "").lower())

    def test_cancel_same_id_is_idempotent(self):
        text = json.dumps(scene_body("idem"))
        mid = max(1, len(text) // 2)
        self.upload.part({
            "session_id": "s", "request_id": "idem", "index": 0, "text": text[:mid],
        })
        self.upload.cancel({"session_id": "s", "request_id": "idem"})
        again = self.upload.cancel({"session_id": "s", "request_id": "idem"})
        gone = self.upload.cancel({"session_id": "s", "request_id": "never-existed"})
        self.assertIn("revision", again)
        self.assertIn("revision", gone)
        self.assertIsNone(self.upload.identity)

    def test_r8_04_incomplete_commit_has_machine_code(self):
        """R8-04: incomplete commit must carry SCENE_UPLOAD_INCOMPLETE (not bare 409)."""
        text = json.dumps(scene_body("inc"))
        self.upload.part({"session_id": "s", "request_id": "inc", "index": 0, "text": text})
        with self.assertRaises(Conflict) as raised:
            self.upload.commit({"session_id": "s", "request_id": "inc", "parts": 2})
        self.assertEqual(raised.exception.args[0], "Scene upload incomplete")
        self.assertEqual(raised.exception.code, SCENE_UPLOAD_INCOMPLETE)

    def test_r8_06_cancel_complete_keeps_commit_replay_anchor(self):
        """R8-06: cancel after COMPLETE must not wipe identity/hashes used for commit replay."""
        text = json.dumps(scene_body("done-c"))
        self.upload.part({"session_id": "s", "request_id": "done-c", "index": 0, "text": text})
        self.upload.commit({"session_id": "s", "request_id": "done-c", "parts": 1})
        self._wait_job("complete")
        self.assertTrue(self.upload.started)
        self.assertEqual(self.upload.identity, ("s", "done-c"))
        self.upload.cancel({"session_id": "s", "request_id": "done-c"})
        self.assertEqual(self.upload.identity, ("s", "done-c"))
        self.assertTrue(self.upload.started)
        again = self.upload.commit({"session_id": "s", "request_id": "done-c", "parts": 1})
        self.assertEqual(again["scene_job"]["state"], "complete")

    def test_r8_06_cancel_other_computing_is_busy(self):
        """R8-06: cancel for a foreign id while another job computes returns SCENE_BUSY."""
        text = json.dumps(scene_body("owner"))
        self.upload.part({"session_id": "s", "request_id": "owner", "index": 0, "text": text})
        hold = threading.Event()

        def slow_scene(*args, **kwargs):
            hold.wait(timeout=5)
            return None

        with patch.object(self.engine, "scene", side_effect=slow_scene):
            self.upload.commit({"session_id": "s", "request_id": "owner", "parts": 1})
            deadline = time.monotonic() + 2
            while not self._scene_computing() and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertTrue(self._scene_computing())
            with self.assertRaises(Conflict) as raised:
                self.upload.cancel({"session_id": "s", "request_id": "other"})
            self.assertEqual(raised.exception.code, SCENE_BUSY)
            hold.set()
            self._wait_job("complete")

    def test_reap_dead_voxelize_thread_demotes_computing(self):
        """Dead worker handle must demote computing so SU can resubmit."""
        text = json.dumps(scene_body("dead-worker"))
        self.upload.part({"session_id": "s", "request_id": "dead-worker", "index": 0, "text": text})
        hold = threading.Event()

        def slow_scene(*args, **kwargs):
            hold.wait(timeout=5)
            return None

        with patch.object(self.engine, "scene", side_effect=slow_scene):
            self.upload.commit({"session_id": "s", "request_id": "dead-worker", "parts": 1})
            deadline = time.monotonic() + 2
            while not self._scene_computing() and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertTrue(self._scene_computing())
            dead = threading.Thread(target=lambda: None)
            dead.start()
            dead.join()
            with self.upload.lock:
                self.upload._voxelize_thread = dead
            demoted = self.upload.reap_stale_computing()
            self.assertTrue(demoted)
            self.assertEqual(self.engine.scene_job["state"], "failed")
            self.assertIn("exited without finishing", self.engine.scene_job["error"])
            hold.set()
            # Late worker must not revive computing/complete over the reaped failed receipt.
            time.sleep(0.05)
            self.assertEqual(self.engine.scene_job["state"], "failed")

    def test_reap_orphan_computing_without_thread_handle(self):
        """Computing with no live worker handle is demoted immediately."""
        with self.engine.lock:
            self.engine.persist_scene_job({
                "session_id": "s",
                "request_id": "orphan-job",
                "state": "computing",
            })
            token = "orphan-token"
            self.engine._active_worker_token = token
        self.upload._voxelize_identity = ("s", "orphan-job")
        self.upload._voxelize_token = token
        self.upload._voxelize_generation = self.engine.bind_generation
        self.upload._voxelize_thread = None
        self.upload._voxelize_started_at = None
        demoted = self.upload.reap_stale_computing()
        self.assertTrue(demoted)
        self.assertEqual(self.engine.scene_job["state"], "failed")
        self.assertIn("handle lost", self.engine.scene_job["error"])

    def test_reap_tokenless_orphan_computing(self):
        """Stuck computing with no worker token (post-restart style) must still demote."""
        with self.engine.lock:
            self.engine.persist_scene_job({
                "session_id": "s",
                "request_id": "tokenless-orphan",
                "state": "computing",
            })
            self.engine._active_worker_token = None
        self.upload._voxelize_thread = None
        self.upload._voxelize_token = None
        self.upload._voxelize_identity = None
        self.upload._voxelize_started_at = None
        demoted = self.upload.reap_stale_computing()
        self.assertTrue(demoted)
        self.assertEqual(self.engine.scene_job["state"], "failed")
        self.assertIn("handle lost", self.engine.scene_job["error"])

    def test_reap_force_fails_when_finalize_token_mismatches(self):
        """Stale upload token vs engine token must not leave computing stuck."""
        with self.engine.lock:
            self.engine.persist_scene_job({
                "session_id": "s",
                "request_id": "mismatch-job",
                "state": "computing",
            })
            self.engine._active_worker_token = "engine-only-token"
        self.upload._voxelize_identity = ("s", "mismatch-job")
        self.upload._voxelize_token = "stale-upload-token"
        self.upload._voxelize_generation = self.engine.bind_generation
        self.upload._voxelize_thread = None
        demoted = self.upload.reap_stale_computing()
        self.assertTrue(demoted)
        self.assertEqual(self.engine.scene_job["state"], "failed")
        self.assertIn("handle lost", self.engine.scene_job["error"])

    def test_r14_03_reap_skips_live_scene_direct(self):
        """R14-03: orphan reap must not demote an in-flight scene_direct job."""
        with self.engine.lock:
            self.engine.persist_scene_job({
                "session_id": "s",
                "request_id": "direct-live",
                "state": "computing",
            })
            self.engine._active_worker_token = "direct-token"
            self.engine.direct_cancel_events[("s", "direct-live")] = threading.Event()
        demoted = self.upload.reap_stale_computing()
        self.assertFalse(demoted)
        self.assertEqual(self.engine.scene_job["state"], "computing")
        self.engine.direct_cancel_events.clear()

    def test_compute_stale_seconds_rejects_invalid_env(self):
        """Invalid SU2MC_COMPUTE_TIMEOUT_SEC must not crash import."""
        with patch.dict("os.environ", {"SU2MC_COMPUTE_TIMEOUT_SEC": "not-a-number"}):
            self.assertEqual(uploads_mod._compute_stale_seconds(), 900)

    def test_reap_timeout_signals_cancel_then_force_demotes(self):
        """Hung-alive worker: first reap cancels; second force-demotes after stale window."""
        text = json.dumps(scene_body("hung-worker"))
        self.upload.part({"session_id": "s", "request_id": "hung-worker", "index": 0, "text": text})
        hold = threading.Event()

        def slow_scene(*args, **kwargs):
            hold.wait(timeout=5)
            return None

        with patch.object(self.engine, "scene", side_effect=slow_scene):
            with patch.object(uploads_mod, "COMPUTE_STALE_SECONDS", 0):
                self.upload.commit({"session_id": "s", "request_id": "hung-worker", "parts": 1})
                deadline = time.monotonic() + 2
                while not self._scene_computing() and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertTrue(self._scene_computing())
                # Force the started clock into the past relative to the patched timeout.
                with self.upload.lock:
                    self.upload._voxelize_started_at = time.monotonic() - 1
                first = self.upload.reap_stale_computing()
                self.assertFalse(first)
                self.assertTrue(self.upload.cancel_event.is_set())
                self.assertEqual(self.engine.scene_job["state"], "computing")
                second = self.upload.reap_stale_computing()
                self.assertTrue(second)
                self.assertEqual(self.engine.scene_job["state"], "failed")
                self.assertIn("timed out", self.engine.scene_job["error"])
            hold.set()
            time.sleep(0.05)
            self.assertEqual(self.engine.scene_job["state"], "failed")

    def _scene_computing(self):
        job = self.engine.scene_job
        return bool(job and job.get("state") == "computing")


if __name__ == "__main__":
    unittest.main()
