"""E30-A: scene job receipt recovery + stale worker isolation."""

from __future__ import annotations

import json
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.engine import RECOVERY_REQUIRED, Conflict, Engine, IDENTITY
from su2mc_core.uploads import SceneUploads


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


def scene_body(request_id="s1", base_revision=0, replace=True, block="minecraft:white_concrete"):
    return {
        "session_id": "s",
        "request_id": request_id,
        "base_revision": base_revision,
        "replace": replace,
        "scale": 1,
        "origin": [0, 0, 0],
        "block": block,
        "meshes": {"cube": cube()},
        "instances": {"one": {"mesh_id": "cube", "transform": list(IDENTITY)}},
        "deleted": [],
    }


class E30ReceiptRecoveryTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.state_path = Path(self.tmp.name) / "core-state.json"
        self.engine = Engine(state_path=self.state_path)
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

    def _wait_not_computing(self, timeout=5.0):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            job = self.engine.scene_job
            if not job or job.get("state") != "computing":
                return job
            time.sleep(0.01)
        self.fail(f"still computing: {self.engine.scene_job}")

    def test_complete_and_failed_wal_both_fail_enter_receipt_recovery(self):
        """E30-A01: continuous terminal WAL failure must not leave Computing."""
        text = json.dumps(scene_body("dbl"))
        self.upload.part({"session_id": "s", "request_id": "dbl", "index": 0, "text": text})
        staging_before = self.upload.path.stat().st_size
        rev_before = self.engine.revision

        real = Engine.persist_scene_job.__get__(self.engine, Engine)

        def boom(job=None):
            if job is not None and job.get("state") in ("complete", "failed"):
                raise OSError("disk full forever")
            return real(job)

        with patch.object(self.engine, "persist_scene_job", side_effect=boom):
            self.upload.commit({"session_id": "s", "request_id": "dbl", "parts": 1})
            job = self._wait_not_computing()
        self.assertEqual(job.get("state"), "failed", job)
        self.assertNotEqual(job.get("state"), "computing")
        self.assertNotEqual(job.get("state"), "complete")
        self.assertIsNotNone(self.engine.recovery_error)
        self.assertIn("receipt", (self.engine.recovery_error or "").lower())
        self.assertGreater(self.upload.path.stat().st_size, 0)
        self.assertGreaterEqual(self.upload.path.stat().st_size, staging_before // 2)
        # Scene checkpoint may have landed before receipt failure.
        self.assertGreaterEqual(self.engine.revision, rev_before)
        with self.assertRaises(Conflict) as ctx:
            self.upload.commit({"session_id": "s", "request_id": "dbl2", "parts": 1})
        self.assertEqual(ctx.exception.code, RECOVERY_REQUIRED)

    def test_worker_start_and_failed_wal_both_fail_enter_recovery(self):
        """E30-A01: Thread.start fail + Failed WAL fail → recovery, not Computing."""
        text = json.dumps(scene_body("thr2"))
        self.upload.part({"session_id": "s", "request_id": "thr2", "index": 0, "text": text})
        staging_before = self.upload.path.stat().st_size

        class BoomThread:
            def __init__(self, *args, **kwargs):
                pass

            def start(self):
                raise RuntimeError("thread start denied")

        real = Engine.persist_scene_job.__get__(self.engine, Engine)

        def boom(job=None):
            if job is not None and job.get("state") == "failed":
                raise OSError("disk full forever")
            return real(job)

        with patch("su2mc_core.uploads.threading.Thread", BoomThread):
            with patch.object(self.engine, "persist_scene_job", side_effect=boom):
                with self.assertRaises(Conflict) as ctx:
                    self.upload.commit({"session_id": "s", "request_id": "thr2", "parts": 1})
        self.assertEqual(ctx.exception.code, RECOVERY_REQUIRED)
        job = self.engine.scene_job
        self.assertEqual(job.get("state"), "failed", job)
        self.assertIsNotNone(self.engine.recovery_error)
        self.assertGreater(self.upload.path.stat().st_size, 0)
        self.assertGreaterEqual(self.upload.path.stat().st_size, staging_before // 2)

    def test_scene_direct_double_wal_failure_enters_recovery(self):
        """E30-A01: scene_direct must not leave Computing after dual WAL failure."""
        real = Engine.persist_scene_job.__get__(self.engine, Engine)

        def boom(job=None):
            if job is not None and job.get("state") in ("complete", "failed"):
                raise OSError("disk full forever")
            return real(job)

        with patch.object(self.engine, "persist_scene_job", side_effect=boom):
            with self.assertRaises(Conflict) as ctx:
                self.engine.scene_direct(scene_body("direct"))
        self.assertEqual(ctx.exception.code, RECOVERY_REQUIRED)
        job = self.engine.scene_job
        self.assertEqual(job.get("state"), "failed", job)
        self.assertNotEqual(job.get("state"), "computing")
        self.assertIsNotNone(self.engine.recovery_error)
        self.assertGreater(self.engine.revision, 0)
        self.assertTrue(self.engine.desired)

    def test_stale_worker_does_not_overwrite_after_rebind(self):
        """E30-A-R01: same-session rebind invalidates data commit and terminal."""
        hold = threading.Event()
        entered = threading.Event()
        original_scene = self.engine.scene
        gen_before = self.engine.bind_generation
        # Seed authority so we can prove the old worker does not mutate it.
        seed = scene_body("seed", block="minecraft:orange_concrete")
        self.engine.scene_direct(seed)
        rev_before = self.engine.revision

        def blocked_scene(data, cancel=None, fingerprint=None, bind_generation=None, worker_token=None):
            entered.set()
            if not hold.wait(timeout=5):
                raise TimeoutError("hold not released")
            return original_scene(
                data,
                cancel=cancel,
                fingerprint=fingerprint,
                bind_generation=bind_generation,
                worker_token=worker_token,
            )

        text = json.dumps(scene_body("old", base_revision=rev_before, replace=True))
        self.upload.part({"session_id": "s", "request_id": "old", "index": 0, "text": text})
        with patch.object(self.engine, "scene", side_effect=blocked_scene):
            self.upload.commit({"session_id": "s", "request_id": "old", "parts": 1})
            self.assertTrue(entered.wait(timeout=5))
            # Same-session height rebind is allowed while computing and bumps generation.
            self.engine.bind({
                "session_id": "s",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
                "owned": [],
                "build_min_y": -64,
                "build_max_y": 319,
            })
            self.assertNotEqual(self.engine.bind_generation, gen_before)
            # Authority after rebind (height may re-clip); old worker must not change it.
            rev_before = self.engine.revision
            desired_before = dict(self.engine.desired)
            target_before = dict(self.engine.scene_target)
            revoked_before = set(self.engine.revoked)
            queue_before = list(self.engine.dispatch_order)
            hold.set()
            job = self._wait_not_computing()
        self.assertEqual(job.get("state"), "failed", job)
        err = (job.get("error") or "").lower()
        self.assertTrue(
            "superseded" in err or "rebind" in err,
            job,
        )
        self.assertNotEqual(job.get("state"), "complete")
        self.assertEqual(self.engine.revision, rev_before)
        self.assertEqual(self.engine.desired, desired_before)
        self.assertEqual(self.engine.scene_target, target_before)
        self.assertEqual(self.engine.revoked, revoked_before)
        self.assertEqual(list(self.engine.dispatch_order), queue_before)
        self.assertFalse(self.engine._worker_owns_computing_job(("s", "old"), gen_before))

    def test_stale_worker_after_scene_before_terminal(self):
        """E30-A-R04: post-checkpoint rebind still publishes complete (data already durable)."""
        original_finalize = self.engine.finalize_scene_job_after_worker
        outcomes = []

        def gated_finalize(identity, bind_generation, state, worker_token=None):
            # Same-session rebind bumps generation after durable Scene checkpoint.
            self.engine.bind_generation = int(bind_generation) + 1
            result = original_finalize(
                identity, bind_generation, state, worker_token=worker_token
            )
            outcomes.append(result)
            return result

        text = json.dumps(scene_body("late"))
        self.upload.part({"session_id": "s", "request_id": "late", "index": 0, "text": text})
        with patch.object(self.engine, "finalize_scene_job_after_worker", side_effect=gated_finalize):
            self.upload.commit({"session_id": "s", "request_id": "late", "parts": 1})
            job = self._wait_not_computing()
        self.assertEqual(outcomes, ["published"])
        self.assertEqual(job.get("state"), "complete", job)
        self.assertGreater(self.engine.revision, 0)
        self.assertTrue(self.engine.desired)

    def test_cancel_while_worker_completing_does_not_leave_computing(self):
        """E30-A02: cancel racing complete still ends non-computing."""
        hold = threading.Event()
        entered = threading.Event()
        original_scene = self.engine.scene

        def blocked_scene(data, cancel=None, fingerprint=None, bind_generation=None, worker_token=None):
            entered.set()
            if not hold.wait(timeout=5):
                raise TimeoutError("hold not released")
            if cancel is not None and cancel.is_set():
                raise ValueError("Voxel computation cancelled")
            return original_scene(
                data,
                cancel=cancel,
                fingerprint=fingerprint,
                bind_generation=bind_generation,
                worker_token=worker_token,
            )

        text = json.dumps(scene_body("race"))
        self.upload.part({"session_id": "s", "request_id": "race", "index": 0, "text": text})
        with patch.object(self.engine, "scene", side_effect=blocked_scene):
            self.upload.commit({"session_id": "s", "request_id": "race", "parts": 1})
            self.assertTrue(entered.wait(timeout=5))
            self.upload.cancel({"session_id": "s", "request_id": "race"})
            hold.set()
            job = self._wait_not_computing()
        self.assertNotEqual(job.get("state"), "computing", job)
        self.assertIn(job.get("state"), ("failed", "complete"), job)

    def test_rebind_clears_receipt_recovery_allows_new_request(self):
        """After receipt recovery, rebind clears gate and new request can complete."""
        text = json.dumps(scene_body("rec"))
        self.upload.part({"session_id": "s", "request_id": "rec", "index": 0, "text": text})
        real = Engine.persist_scene_job.__get__(self.engine, Engine)

        def boom(job=None):
            if job is not None and job.get("state") in ("complete", "failed"):
                raise OSError("disk full forever")
            return real(job)

        with patch.object(self.engine, "persist_scene_job", side_effect=boom):
            self.upload.commit({"session_id": "s", "request_id": "rec", "parts": 1})
            self._wait_not_computing()
        self.assertIsNotNone(self.engine.recovery_error)
        # Same world rebind recovers runtime (same-session path).
        self.engine.bind({
            "session_id": "s",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": [],
        })
        self.assertIsNone(self.engine.recovery_error)
        text2 = json.dumps(scene_body("rec2", base_revision=self.engine.revision, replace=False))
        self.upload.part({"session_id": "s", "request_id": "rec2", "index": 0, "text": text2})
        self.upload.commit({"session_id": "s", "request_id": "rec2", "parts": 1})
        job = self._wait_not_computing()
        self.assertEqual(job.get("state"), "complete", job)

    def test_scene_direct_cancel_not_registered_when_computing_wal_fails(self):
        """E30-A-R02: Computing WAL failure must not leak direct_cancel_events."""
        def boom(job=None):
            raise OSError("cannot write computing")

        before = len(self.engine.direct_cancel_events)
        with patch.object(self.engine, "persist_scene_job", side_effect=boom):
            with self.assertRaises(Exception):
                self.engine.scene_direct(scene_body("cancel-leak"))
        self.assertEqual(len(self.engine.direct_cancel_events), before)

    def test_old_token_does_not_demote_newer_computing(self):
        """E30-A-R02: superseded token must not clear a newer same-identity Computing."""
        with self.engine.lock:
            gen, token_old = self.engine._begin_computing_job("s", "tok")
        with self.engine.lock:
            gen2, token_new = self.engine._begin_computing_job("s", "tok")
        self.assertNotEqual(token_old, token_new)
        with self.engine.lock:
            demoted = self.engine._demote_superseded_computing_job(
                ("s", "tok"), gen, worker_token=token_old
            )
        self.assertFalse(demoted)
        self.assertEqual(self.engine.scene_job.get("state"), "computing")
        self.assertEqual(self.engine._active_worker_token, token_new)
        with self.engine.lock:
            self.engine.finalize_scene_job_after_worker(
                ("s", "tok"),
                gen2,
                {"state": "failed", "error": "cleanup"},
                worker_token=token_new,
            )

    def test_post_commit_complete_does_not_overwrite_other_request(self):
        """Committed old worker must not persist complete over a newer request job."""
        with self.engine.lock:
            gen_old, token_old = self.engine._begin_computing_job("s", "old-req")
            self.engine._mark_worker_scene_committed(("s", "old-req"), token_old)
            # Newer request occupies the slot (same session).
            gen_new, token_new = self.engine._begin_computing_job("s", "new-req")
            self.assertEqual(self.engine.scene_job.get("request_id"), "new-req")
            # Simulate rebind so old worker fails _worker_can_publish_terminal.
            self.engine.bind_generation = int(gen_old) + 1
            outcome = self.engine.finalize_scene_job_after_worker(
                ("s", "old-req"),
                gen_old,
                {"state": "complete"},
                worker_token=token_old,
            )
        self.assertEqual(outcome, "stale")
        self.assertEqual(self.engine.scene_job.get("request_id"), "new-req")
        self.assertEqual(self.engine.scene_job.get("state"), "computing")
        with self.engine.lock:
            self.engine.finalize_scene_job_after_worker(
                ("s", "new-req"),
                self.engine.bind_generation,
                {"state": "failed", "error": "cleanup"},
                worker_token=token_new,
            )

    def test_idempotent_scene_replay_marks_commit_token(self):
        """Same request_id replay after checkpoint still records worker commit marker."""
        body = scene_body("idem")
        with self.engine.lock:
            gen, token = self.engine._begin_computing_job("s", "idem")
        self.engine.scene(body, bind_generation=gen, worker_token=token)
        self.assertTrue(self.engine._worker_has_committed_scene(("s", "idem"), token))
        self.engine._clear_worker_token_if(token)
        with self.engine.lock:
            gen2, token2 = self.engine._begin_computing_job("s", "idem")
        # Replay same body / request id
        self.engine.scene(body, bind_generation=gen2, worker_token=token2)
        self.assertTrue(self.engine._worker_has_committed_scene(("s", "idem"), token2))
        with self.engine.lock:
            outcome = self.engine.finalize_scene_job_after_worker(
                ("s", "idem"), gen2, {"state": "complete"}, worker_token=token2
            )
        self.assertEqual(outcome, "published")
        self.assertEqual(self.engine.scene_job.get("state"), "complete")


if __name__ == "__main__":
    unittest.main()
