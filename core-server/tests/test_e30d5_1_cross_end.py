"""E30-D5.1: SketchUp ↔ Core transaction consistency (D5-01..06 Core-side).

Real SceneUploads API — complements Ruby Fake HTTP harness for D4-T03 / D5 matrix.
"""

from __future__ import annotations

import json
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.engine import Conflict, Engine, IDENTITY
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


def scene_body(request_id="s1", base_revision=0, session_id="s"):
    return {
        "session_id": session_id,
        "request_id": request_id,
        "base_revision": base_revision,
        "replace": True,
        "scale": 1,
        "origin": [0, 0, 0],
        "block": "minecraft:white_concrete",
        "meshes": {"cube": cube()},
        "instances": {
            "one": {"mesh_id": "cube", "transform": list(IDENTITY)},
        },
        "deleted": [],
    }


class E30D51CrossEndTests(unittest.TestCase):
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

    def _wait_job(self, state, timeout=5.0):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            job = self.engine.scene_job
            if job and job.get("state") == state:
                return job
            time.sleep(0.01)
        self.fail(f"job did not reach {state}: {self.engine.scene_job}")

    def _upload_parts(self, request_id, parts=2):
        text = json.dumps(scene_body(request_id))
        chunk = max(1, (len(text) + parts - 1) // parts)
        for i in range(parts):
            piece = text[i * chunk:(i + 1) * chunk]
            if not piece:
                break
            self.upload.part({
                "session_id": "s",
                "request_id": request_id,
                "index": i,
                "text": piece,
            })
        return text, len(self.upload.hashes)

    # D5-01: part response lost + duplicate submit (idempotent same index)
    def test_d5_01_duplicate_part_keeps_identity(self):
        text = json.dumps(scene_body("dup-part"))
        mid = max(1, len(text) // 2)
        self.upload.part({
            "session_id": "s", "request_id": "dup-part", "index": 0, "text": text[:mid],
        })
        summary = self.upload.summary()
        self.assertEqual(summary["request_id"], "dup-part")
        self.assertEqual(summary["next_index"], 1)
        # Lost response → client resends same index (Core may accept or reject OOO;
        # next_index must remain authoritative for same request).
        try:
            self.upload.part({
                "session_id": "s", "request_id": "dup-part", "index": 0, "text": text[:mid],
            })
        except Conflict:
            pass
        summary2 = self.upload.summary()
        self.assertEqual(summary2["session_id"], "s")
        self.assertEqual(summary2["request_id"], "dup-part")
        self.upload.part({
            "session_id": "s", "request_id": "dup-part", "index": 1, "text": text[mid:],
        })
        self.upload.commit({"session_id": "s", "request_id": "dup-part", "parts": 2})
        self._wait_job("complete")
        self.assertEqual(self.engine.scene_job["request_id"], "dup-part")

    # D5-02: COMMIT response lost — worker completes; commit replay is idempotent
    def test_d5_02_commit_replay_after_complete(self):
        text = json.dumps(scene_body("lost-commit"))
        self.upload.part({
            "session_id": "s", "request_id": "lost-commit", "index": 0, "text": text,
        })
        first = self.upload.commit({
            "session_id": "s", "request_id": "lost-commit", "parts": 1,
        })
        self._wait_job("complete")
        rev = self.engine.revision
        # Client never saw first response → re-commit same identity.
        again = self.upload.commit({
            "session_id": "s", "request_id": "lost-commit", "parts": 1,
        })
        self.assertEqual(again["revision"], rev)
        self.assertEqual(again["scene_job"]["state"], "complete")
        self.assertEqual(again["scene_job"]["request_id"], "lost-commit")
        self.assertIn("revision", first)

    # D5-03: commit then Core process restart → computing demoted failed
    def test_d5_03_restart_demotes_computing(self):
        path = Path(self.tmp.name) / "core-state.json"
        self.engine.persist_scene_job({
            "session_id": "s",
            "request_id": "restart-job",
            "state": "computing",
        })
        restored = Engine(state_path=path)
        self.assertEqual(restored.scene_job["state"], "failed")
        self.assertEqual(restored.scene_job["request_id"], "restart-job")
        self.assertIn("restarted", restored.scene_job.get("error", "").lower())

    # D5-05: cancel old request before new document bind (Core cancel terminal)
    def test_d5_05_cancel_old_then_new_request(self):
        text = json.dumps(scene_body("old-doc"))
        self.upload.part({
            "session_id": "s", "request_id": "old-doc", "index": 0, "text": text,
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

        with patch("su2mc_core.engine.voxelize", side_effect=slow_voxelize):
            self.upload.commit({
                "session_id": "s", "request_id": "old-doc", "parts": 1,
            })
            self.assertTrue(hold.wait(5))
            self.upload.cancel({"session_id": "s", "request_id": "old-doc"})
            self.assertTrue(cancel_seen.wait(5))
            self._wait_job("failed")
        # New document request after old worker terminal.
        text_b = json.dumps(scene_body("new-doc"))
        self.upload.part({
            "session_id": "s", "request_id": "new-doc", "index": 0, "text": text_b,
        })
        self.upload.commit({
            "session_id": "s", "request_id": "new-doc", "parts": 1,
        })
        self._wait_job("complete")
        self.assertEqual(self.engine.scene_job["request_id"], "new-doc")

    # D5-06: session switch rejects old request
    def test_d5_06_late_old_session_rejected(self):
        self.engine.bind({
            "session_id": "s2",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [1, 80, 1],
        })
        text = json.dumps(scene_body("late", session_id="s"))
        with self.assertRaises(Conflict):
            self.upload.part({
                "session_id": "s",
                "request_id": "late",
                "index": 0,
                "text": text,
            })


if __name__ == "__main__":
    unittest.main()
