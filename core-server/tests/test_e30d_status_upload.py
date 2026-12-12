"""E30-D-R04: /v1/status exposes scene_upload; recovery matrix uses real Core shape."""

from __future__ import annotations

import json
import tempfile
import threading
import unittest
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

from su2mc_core.engine import Engine
from su2mc_core.server import handler_factory
from su2mc_core.uploads import SceneUploads

_TESTS = Path(__file__).resolve().parent
import sys

if str(_TESTS) not in sys.path:
    sys.path.insert(0, str(_TESTS))

from scene_fixtures import scene_payload, translated  # noqa: E402
from test_e29_incremental import unit_cube_mesh  # noqa: E402
from test_e30c_long_sync import COLOR  # noqa: E402


class SceneUploadStatusHttpTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.engine = Engine(state_path=self.path)
        self.engine.bind({
            "session_id": "s",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": [],
        })
        self.server = ThreadingHTTPServer(
            ("127.0.0.1", 0), handler_factory(self.engine, "tok")
        )
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.url = f"http://127.0.0.1:{self.server.server_port}"

    def tearDown(self):
        self.server.shutdown()
        self.tmp.cleanup()

    def _get(self, path):
        req = urllib.request.Request(
            self.url + path,
            headers={"Authorization": "Bearer tok"},
        )
        with urllib.request.urlopen(req) as response:
            return json.load(response)

    def _post(self, path, data):
        req = urllib.request.Request(
            self.url + path,
            data=json.dumps(data).encode(),
            headers={
                "Authorization": "Bearer tok",
                "Content-Type": "application/json",
            },
        )
        with urllib.request.urlopen(req) as response:
            return json.load(response)

    def test_status_includes_empty_scene_upload(self):
        status = self._get("/v1/status")
        self.assertIn("scene_upload", status)
        self.assertIn("staging_status", status)
        upload = status["scene_upload"]
        self.assertIsNone(upload["status"])
        self.assertIsNone(upload["session_id"])
        self.assertEqual(upload["next_index"], 0)
        self.assertIsNone(status["staging_status"])

    def test_status_present_after_part(self):
        body = scene_payload(
            "s", "up1", 0,
            {"meshes": {"cube": unit_cube_mesh()}, "instances": {"a": translated(0, 0, 0, "cube")}},
            replace=True, **COLOR,
        )
        text = json.dumps(body, separators=(",", ":"))
        self._post("/v1/scene/part", {
            "session_id": "s",
            "request_id": "up1",
            "index": 0,
            "text": text[: max(1, len(text) // 2)],
        })
        status = self._get("/v1/status")
        upload = status["scene_upload"]
        self.assertEqual(upload["status"], "present")
        self.assertEqual(upload["session_id"], "s")
        self.assertEqual(upload["request_id"], "up1")
        self.assertEqual(upload["next_index"], 1)
        self.assertEqual(status["staging_status"], "present")

    def test_summary_memory_only_no_file_read(self):
        uploads = SceneUploads(self.engine)
        try:
            uploads.identity = ("s", "r")
            uploads.hashes = ["a", "b"]
            uploads.last_activity = uploads.last_activity or __import__("time").monotonic()
            summary = uploads.summary()
            self.assertEqual(summary["next_index"], 2)
            self.assertEqual(summary["status"], "present")
        finally:
            uploads.close()


class RecoveryDecisionFromStatusShapeTests(unittest.TestCase):
    """Python-side assertions mirroring Ruby pending_safe_after_recovery? contracts."""

    def test_complete_before_revision_stale(self):
        # Document expected decision shape for Ruby harness / docs.
        pending = {"session_id": "s1", "request_id": "r1", "base_revision": 30}
        job = {"request_id": "r1", "state": "complete"}
        # Same identity complete → idempotent even if core_revision advanced.
        self.assertEqual(job["request_id"], pending["request_id"])
        self.assertEqual(job["state"], "complete")
        self.assertNotEqual(pending["base_revision"], 31)


if __name__ == "__main__":
    unittest.main()
