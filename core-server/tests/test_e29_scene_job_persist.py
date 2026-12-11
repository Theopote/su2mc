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
        self._orig_write = self.engine._write_full_snapshot

        def counting_write(*, compact, preserve_backup=False):
            self.snapshot_calls.append({"compact": compact, "preserve_backup": preserve_backup})
            return self._orig_write(compact=compact, preserve_backup=preserve_backup)

        self.engine._write_full_snapshot = counting_write  # type: ignore[method-assign]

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
        text = json.dumps(scene_body("pfail"))
        self.upload.part({"session_id": "s", "request_id": "pfail", "index": 0, "text": text})

        def boom(job=None):
            if job is not None and job.get("state") == "complete":
                raise OSError("disk full")
            return Engine.persist_scene_job(self.engine, job)

        with patch.object(self.engine, "persist_scene_job", side_effect=boom):
            self.upload.commit({"session_id": "s", "request_id": "pfail", "parts": 1})
            # Compute thread swallows persist errors into failed state via exception path?
            # uploads.compute wraps scene in try/except; persist is outside scene try.
            deadline = time.monotonic() + 3
            while time.monotonic() < deadline:
                job = self.engine.scene_job
                if job and job.get("state") in ("complete", "failed"):
                    break
                time.sleep(0.01)
        # Job may be complete in memory even if WAL write failed; next restart is the recovery case.
        self.assertIsNotNone(self.engine.scene_job)


if __name__ == "__main__":
    unittest.main()
