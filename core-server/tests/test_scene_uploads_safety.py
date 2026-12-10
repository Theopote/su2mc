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
from su2mc_core.uploads import SceneUploads, UPLOAD_TTL_SECONDS, SCENE_STAGING_CORRUPT, SCENE_WRITE_FAILED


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
            self.assertIn("computing", str(raised.exception).lower())
            self.assertEqual(self.upload.path.stat().st_size, size_before)
            release.set()
            deadline = time.monotonic() + 5
            while self.engine.scene_job and self.engine.scene_job.get("state") == "computing":
                if time.monotonic() > deadline:
                    self.fail("compute did not finish")
                time.sleep(0.01)


if __name__ == "__main__":
    unittest.main()
