"""E29-P02-B: Scene Job WAL persistence vs full Snapshot on HTTP upload path."""

from __future__ import annotations

import json
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.engine import Engine, IDENTITY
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


class SceneJobPersistTests(unittest.TestCase):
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
        self.snapshot_calls = []
        # S-3: scene path writes via _write_frozen_checkpoint (lock-free encode).
        self._orig_write = self.engine._write_frozen_checkpoint

        def counting_write(value, up_to, *, preserve_backup=False, compact=True, tmp_tag=None):
            self.snapshot_calls.append({
                "compact": compact,
                "preserve_backup": preserve_backup,
                "up_to": up_to,
            })
            return self._orig_write(
                value,
                up_to,
                preserve_backup=preserve_backup,
                compact=compact,
                tmp_tag=tmp_tag,
            )

        self.engine._write_frozen_checkpoint = counting_write  # type: ignore[method-assign]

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

    def _wait_job(self, want="complete", timeout=5.0):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            job = self.engine.scene_job
            if job and job.get("state") == want:
                return
            time.sleep(0.01)
        self.fail(f"scene_job did not reach {want}: {self.engine.scene_job}")

    def _upload(self, body):
        text = json.dumps(body)
        rid = body["request_id"]
        self.upload.part({"session_id": "s", "request_id": rid, "index": 0, "text": text})
        self.snapshot_calls.clear()
        started = time.perf_counter()
        self.upload.commit({"session_id": "s", "request_id": rid, "parts": 1})
        self._wait_job("complete")
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        return {
            "snapshots": len(self.snapshot_calls),
            "elapsed_ms": round(elapsed_ms, 3),
            "snapshot_bytes": self.state_path.stat().st_size if self.state_path.exists() else 0,
            "calls": list(self.snapshot_calls),
        }

    def test_first_scene_one_full_snapshot(self):
        stats = self._upload(scene_body("first"))
        self.assertEqual(stats["snapshots"], 1, stats)
        self.assertEqual(self.engine.scene_job["state"], "complete")
        self.assertGreater(self.engine.revision, 0)

    def test_unchanged_scene_zero_full_snapshots(self):
        self._upload(scene_body("a"))
        rev = self.engine.revision
        stats = self._upload(scene_body("b", base_revision=rev))
        self.assertEqual(stats["snapshots"], 0, stats)
        self.assertEqual(self.engine.revision, rev)
        self.assertEqual(self.engine.scene_job["request_id"], "b")
        self.assertEqual(self.engine.scene_job["state"], "complete")

    def test_local_change_one_full_snapshot(self):
        self._upload(scene_body("a"))
        rev = self.engine.revision
        body = scene_body("chg", base_revision=rev, block="minecraft:orange_concrete")
        stats = self._upload(body)
        self.assertEqual(stats["snapshots"], 1, stats)
        self.assertEqual(self.engine.revision, rev + 1)

    def test_commit_replay_after_complete(self):
        self._upload(scene_body("replay"))
        rev = self.engine.revision
        self.snapshot_calls.clear()
        again = self.upload.commit({"session_id": "s", "request_id": "replay", "parts": 1})
        self.assertEqual(again["revision"], rev)
        self.assertEqual(again["scene_job"]["state"], "complete")
        self.assertEqual(len(self.snapshot_calls), 0)

    def test_restart_during_computing_demotes_job(self):
        # Simulate crash after computing WAL, before scene checkpoint / complete.
        self.engine.persist_scene_job({
            "session_id": "s",
            "request_id": "comp",
            "state": "computing",
        })
        restored = Engine(state_path=self.state_path)
        self.assertEqual(restored.scene_job["state"], "failed")
        self.assertIn("restarted", restored.scene_job["error"])

    def test_restart_demote_persists_failed_wal(self):
        """Interrupted computing must leave a durable failed receipt, not memory-only."""
        self.engine.persist_scene_job({
            "session_id": "s",
            "request_id": "comp-durable",
            "state": "computing",
        })
        restored = Engine(state_path=self.state_path)
        self.assertEqual(restored.scene_job["state"], "failed")
        self.assertIn("restarted", restored.scene_job["error"])

        def no_demote(self, *, durable=False):
            return None

        with patch.object(Engine, "_demote_interrupted_scene_job", no_demote):
            again = Engine(state_path=self.state_path)
        # Without a durable failed WAL, skipping demote would restore computing.
        self.assertEqual(again.scene_job["state"], "failed")
        self.assertIn("restarted", again.scene_job["error"])

    def test_r14_01_restore_demote_preserves_recovery_gate(self):
        """R14-01: durable demote must not wipe recovery_error via mid-restore checkpoint."""
        self.engine.recovery_error = "simulated disk full"
        self.engine.ready = False
        self.engine.persist()
        self.engine.persist_scene_job({
            "session_id": "s",
            "request_id": "comp-rec",
            "state": "computing",
        })
        seen = {}
        real = Engine.persist_scene_job

        def tracking(self, job=None, *, checkpoint=True):
            if job is not None and job.get("state") == "failed":
                seen["recovery"] = self.recovery_error
                seen["checkpoint"] = checkpoint
            return real(self, job, checkpoint=checkpoint)

        with patch.object(Engine, "persist_scene_job", tracking):
            restored = Engine(state_path=self.state_path)
        self.assertEqual(seen.get("recovery"), "simulated disk full")
        self.assertIs(seen.get("checkpoint"), False)
        self.assertEqual(restored.recovery_error, "simulated disk full")
        self.assertFalse(restored.ready)
        self.assertEqual(restored.scene_job["state"], "failed")
        # Second restore must still see the recovery gate (not a None-gate snapshot).
        again = Engine(state_path=self.state_path)
        self.assertEqual(again.recovery_error, "simulated disk full")
        self.assertEqual(again.scene_job["state"], "failed")

    def test_wal_replay_failure_still_demotes_computing(self):
        """If WAL replay raises after re-applying computing, durable failed must land first."""
        self.engine.persist()
        self.engine.persist_scene_job({
            "session_id": "s",
            "request_id": "wal-fail-comp",
            "state": "computing",
        })
        demoted = {}

        def boom(self):
            # Simulate mid-replay: computing restored, then PersistenceError.
            self.scene_job = {
                "session_id": "s",
                "request_id": "wal-fail-comp",
                "state": "computing",
            }
            from su2mc_core.persistence import PersistenceError
            raise PersistenceError("simulated wal corrupt")

        real_demote = Engine._demote_interrupted_scene_job

        def tracking_demote(self, *, durable=False):
            demoted["durable"] = durable
            demoted["state_before"] = (
                self.scene_job.get("state") if self.scene_job else None
            )
            return real_demote(self, durable=durable)

        with patch.object(Engine, "_replay_wal", boom):
            with patch.object(Engine, "_demote_interrupted_scene_job", tracking_demote):
                restored = Engine(state_path=self.state_path)
        self.assertIsNotNone(restored.recovery_error)
        # Recovery wipe clears memory scene_job; demote must have run durable first.
        self.assertIsNone(restored.scene_job)
        self.assertEqual(demoted.get("state_before"), "computing")
        self.assertIs(demoted.get("durable"), True)

    def test_restart_after_scene_before_complete_wal(self):
        """Scene checkpoint landed; complete job WAL not yet written."""
        self._upload(scene_body("seed"))
        rev = self.engine.revision
        text = json.dumps(scene_body("mid", base_revision=rev, block="minecraft:orange_concrete"))
        self.upload.part({"session_id": "s", "request_id": "mid", "index": 0, "text": text})

        real_persist_job = self.engine.persist_scene_job
        skip_complete = {"active": False}

        def selective_persist(job=None):
            if job is not None and job.get("state") == "complete" and skip_complete["active"]:
                self.engine.scene_job = job
                return
            return real_persist_job(job)

        with patch.object(self.engine, "persist_scene_job", side_effect=selective_persist):
            skip_complete["active"] = True
            self.upload.commit({"session_id": "s", "request_id": "mid", "parts": 1})
            self._wait_job("complete")
        restored = Engine(state_path=self.state_path)
        # Heavy scene was checkpointed with computing job → demoted on restore.
        self.assertEqual(restored.scene_job["state"], "failed")
        self.assertGreater(restored.revision, rev)
        self.assertIn("minecraft:orange_concrete", set(restored.desired.values()))

    def test_restart_after_complete_wal_restores_complete(self):
        self._upload(scene_body("done"))
        restored = Engine(state_path=self.state_path)
        self.assertEqual(restored.scene_job["state"], "complete")
        self.assertEqual(restored.scene_job["request_id"], "done")

    def test_persist_failure_on_complete_surfaces(self):
        """R11-02: Complete WAL failure must not report undurable complete or wipe staging."""
        text = json.dumps(scene_body("pfail"))
        self.upload.part({"session_id": "s", "request_id": "pfail", "index": 0, "text": text})
        staging_before = self.upload.path.stat().st_size

        real = Engine.persist_scene_job.__get__(self.engine, Engine)

        def boom(job=None):
            if job is not None and job.get("state") == "complete":
                raise OSError("disk full")
            return real(job)

        with patch.object(self.engine, "persist_scene_job", side_effect=boom):
            self.upload.commit({"session_id": "s", "request_id": "pfail", "parts": 1})
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline:
                job = self.engine.scene_job
                if job and job.get("state") != "computing":
                    break
                time.sleep(0.01)
        job = self.engine.scene_job
        self.assertIsNotNone(job)
        self.assertNotEqual(job.get("state"), "complete", job)
        self.assertEqual(job.get("state"), "failed", job)
        self.assertIn("receipt", (job.get("error") or "").lower())
        # Staging must remain for safe retry (not wiped on undurable complete).
        self.assertGreater(self.upload.path.stat().st_size, 0)
        self.assertGreaterEqual(self.upload.path.stat().st_size, staging_before // 2)
        restored = Engine(state_path=self.state_path)
        self.assertNotEqual(restored.scene_job.get("state"), "complete")

    def test_computing_wal_append_failure_leaves_no_ghost(self):
        """R11-01: Computing WAL append failure must not leave started Computing without worker."""
        text = json.dumps(scene_body("ghost"))
        self.upload.part({"session_id": "s", "request_id": "ghost", "index": 0, "text": text})
        before_job = self.engine.scene_job

        def boom(job=None):
            raise OSError("wal append failed")

        with patch.object(self.engine, "persist_scene_job", side_effect=boom):
            from su2mc_core.engine import Conflict
            with self.assertRaises(Conflict):
                self.upload.commit({"session_id": "s", "request_id": "ghost", "parts": 1})
        self.assertFalse(self.upload.started)
        self.assertEqual(self.engine.scene_job, before_job)
        # Retry after fixing persistence must be allowed (not stuck busy Computing).
        self.upload.commit({"session_id": "s", "request_id": "ghost", "parts": 1})
        self._wait_job("complete")
        self.assertEqual(self.engine.scene_job["state"], "complete")

    def test_computing_checkpoint_failure_keeps_durable_job(self):
        """R11-01: checkpoint after Computing WAL must not roll back published job."""
        text = json.dumps(scene_body("ckpt"))
        self.upload.part({"session_id": "s", "request_id": "ckpt", "index": 0, "text": text})

        def boom_checkpoint():
            raise OSError("checkpoint disk full")

        with patch.object(self.engine, "_maybe_checkpoint", side_effect=boom_checkpoint):
            self.upload.commit({"session_id": "s", "request_id": "ckpt", "parts": 1})
        job = self.engine.scene_job
        self.assertIsNotNone(job)
        self.assertEqual(job.get("session_id"), "s")
        self.assertEqual(job.get("request_id"), "ckpt")
        # Durable computing (or already finished) — never rolled back to absent.
        self.assertIn(job.get("state"), ("computing", "complete", "failed"), job)
        self.assertTrue(self.upload.started or job.get("state") in ("complete", "failed"))
        # Worker must still be able to finish / retry must not be stuck forever.
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            state = (self.engine.scene_job or {}).get("state")
            if state in ("complete", "failed"):
                break
            time.sleep(0.02)
        self.assertIn((self.engine.scene_job or {}).get("state"), ("complete", "failed"))

    def test_thread_start_failure_marks_failed_keeps_staging(self):
        """R11-01: Thread start failure → failed job, staging retained, retry OK."""
        text = json.dumps(scene_body("thr"))
        self.upload.part({"session_id": "s", "request_id": "thr", "index": 0, "text": text})
        staging_before = self.upload.path.stat().st_size

        class BoomThread:
            def __init__(self, *args, **kwargs):
                pass

            def start(self):
                raise RuntimeError("thread start denied")

        from su2mc_core.engine import Conflict
        with patch("su2mc_core.uploads.threading.Thread", BoomThread):
            with self.assertRaises(Conflict):
                self.upload.commit({"session_id": "s", "request_id": "thr", "parts": 1})
        job = self.engine.scene_job
        self.assertEqual(job.get("state"), "failed", job)
        self.assertIn("worker", (job.get("error") or "").lower())
        self.assertGreater(self.upload.path.stat().st_size, 0)
        self.assertGreaterEqual(self.upload.path.stat().st_size, staging_before // 2)
        # Retry after worker can start again.
        self.upload.commit({"session_id": "s", "request_id": "thr", "parts": 1})
        self._wait_job("complete")
        self.assertEqual(self.engine.scene_job["state"], "complete")


if __name__ == "__main__":
    unittest.main()
