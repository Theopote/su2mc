"""Phase 2.3e E26 — CI-sized segmented transfer matrix (Scene / Bind / Undo).

Full multi-MiB stress stays out of default CI; fixtures here use small segments.
"""

from __future__ import annotations

import json
import tempfile
import threading
import time
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch
from urllib.request import Request, urlopen

from su2mc_core.engine import Conflict, Engine, IDENTITY
from su2mc_core.payload_uploads import PayloadUploads, PAYLOAD_TOO_LARGE, MAX_PAYLOAD_BYTES
from su2mc_core.server import handler_factory
from su2mc_core.uploads import SceneUploads


def owned_entries(count, block="minecraft:white_concrete"):
    return [{"pos": [i, 80, 0], "block": block} for i in range(count)]


def positions(count):
    return [[i, 80, 0] for i in range(count)]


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


def scene_body(request_id="scene", block="minecraft:white_concrete", x=0):
    matrix = list(IDENTITY)
    matrix[3] = x
    return {
        "session_id": "s",
        "request_id": request_id,
        "base_revision": 0,
        "replace": True,
        "scale": 1,
        "origin": [0, 0, 0],
        "block": block,
        "meshes": {"cube": cube()},
        "instances": {"one": {"mesh_id": "cube", "transform": matrix}},
        "deleted": [],
    }


class Phase23eE26CoreTests(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.engine = Engine(state_path=Path(self.tmpdir.name) / "core-state.json")
        self.engine.bind({
            "session_id": "s",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": [],
        })
        self.payloads = PayloadUploads(self.engine)

    def tearDown(self):
        try:
            self.payloads.close()
        except Exception:
            pass
        self.tmpdir.cleanup()

    def test_e26_01_scene_segments_complete(self):
        upload = SceneUploads(self.engine)
        try:
            text = json.dumps(scene_body("e26-01", x=3))
            mid = max(1, len(text) // 2)
            upload.part({"session_id": "s", "request_id": "e26-01", "index": 0, "text": text[:mid]})
            upload.part({"session_id": "s", "request_id": "e26-01", "index": 1, "text": text[mid:]})
            upload.commit({"session_id": "s", "request_id": "e26-01", "parts": 2})
            deadline = time.monotonic() + 5
            while self.engine.scene_job["state"] == "computing" and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertEqual(self.engine.scene_job["state"], "complete")
            self.assertGreaterEqual(self.engine.revision, 1)
        finally:
            upload.close()

    def test_e26_02_owned_bind_segments_atomic(self):
        owned = owned_entries(5)
        text = json.dumps(owned, separators=(",", ":"))
        mid = len(text) // 2
        self.payloads.part({
            "session_id": "s", "request_id": "b", "kind": "bind", "index": 0, "text": text[:mid],
        })
        self.assertEqual(self.engine.acknowledged, {})
        self.payloads.part({
            "session_id": "s", "request_id": "b", "kind": "bind", "index": 1, "text": text[mid:],
        })
        self.payloads.commit_bind({
            "session_id": "s", "request_id": "b", "parts": 2,
            "world_id": "w", "dimension": "minecraft:overworld", "anchor": [0, 80, 0],
        })
        self.assertEqual(len(self.engine.acknowledged), 5)

    def test_e26_03_undo_notice_segments(self):
        self.engine.bind({
            "session_id": "s", "world_id": "w", "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0], "owned": owned_entries(4),
        })
        text = json.dumps(positions(4), separators=(",", ":"))
        mid = len(text) // 2
        self.payloads.part({
            "session_id": "s", "request_id": "u", "kind": "undo", "index": 0, "text": text[:mid],
        })
        self.payloads.part({
            "session_id": "s", "request_id": "u", "kind": "undo", "index": 1, "text": text[mid:],
        })
        self.payloads.commit_undo({
            "session_id": "s", "request_id": "u", "parts": 2,
            "undo_id": "e26-03", "epoch": 0,
        })
        self.assertEqual(self.engine.acknowledged, {})
        self.assertIn("e26-03", self.engine.processed_undo_ids)

    def test_e26_04_duplicate_part_idempotent(self):
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s", "request_id": "dup", "kind": "bind", "index": 0, "text": text,
        })
        size_before = self.payloads.path.stat().st_size
        bytes_before = self.payloads.total_bytes
        hashes_before = list(self.payloads.hashes)
        again = self.payloads.part({
            "session_id": "s", "request_id": "dup", "kind": "bind", "index": 0, "text": text,
        })
        self.assertEqual(again.get("received"), 0)
        self.assertEqual(self.payloads.path.stat().st_size, size_before)
        self.assertEqual(self.payloads.total_bytes, bytes_before)
        self.assertEqual(self.payloads.hashes, hashes_before)

    def test_e26_05_lost_part_response_retry_same_index(self):
        text = json.dumps(owned_entries(3), separators=(",", ":"))
        mid = len(text) // 2
        self.payloads.part({
            "session_id": "s", "request_id": "lost", "kind": "bind", "index": 0, "text": text[:mid],
        })
        # Simulate lost HTTP response: client retries identical part 0.
        self.payloads.part({
            "session_id": "s", "request_id": "lost", "kind": "bind", "index": 0, "text": text[:mid],
        })
        self.payloads.part({
            "session_id": "s", "request_id": "lost", "kind": "bind", "index": 1, "text": text[mid:],
        })
        self.payloads.commit_bind({
            "session_id": "s", "request_id": "lost", "parts": 2,
            "world_id": "w", "dimension": "minecraft:overworld", "anchor": [0, 80, 0],
        })
        self.assertEqual(len(self.engine.acknowledged), 3)

    def test_e26_06_lost_commit_receipt_replay(self):
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s", "request_id": "rcpt", "kind": "bind", "index": 0, "text": text,
        })
        first = self.payloads.commit_bind({
            "session_id": "s", "request_id": "rcpt", "parts": 1,
            "world_id": "w", "dimension": "minecraft:overworld", "anchor": [0, 80, 0],
        })
        second = self.payloads.commit_bind({
            "session_id": "s", "request_id": "rcpt", "parts": 1,
            "world_id": "w", "dimension": "minecraft:overworld", "anchor": [0, 80, 0],
        })
        self.assertEqual(len(self.engine.acknowledged), 2)
        self.assertEqual(first.get("pending"), second.get("pending"))

    def test_e26_07_exit_mid_upload_cancelable(self):
        text = json.dumps(owned_entries(4), separators=(",", ":"))
        mid = len(text) // 2
        self.payloads.part({
            "session_id": "s", "request_id": "mid", "kind": "bind", "index": 0, "text": text[:mid],
        })
        out = self.payloads.cancel({
            "session_id": "s", "request_id": "mid", "kind": "bind",
        })
        self.assertTrue(out["cancelled"])
        # Fresh upload after cancel.
        self.payloads.part({
            "session_id": "s", "request_id": "mid2", "kind": "bind", "index": 0, "text": text,
        })
        self.payloads.commit_bind({
            "session_id": "s", "request_id": "mid2", "parts": 1,
            "world_id": "w", "dimension": "minecraft:overworld", "anchor": [0, 80, 0],
        })
        self.assertEqual(len(self.engine.acknowledged), 4)

    def test_e26_08_staging_corrupt_cancel(self):
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s", "request_id": "corrupt", "kind": "bind", "index": 0, "text": text,
        })
        self.payloads.staging_corrupt = True
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_bind({
                "session_id": "s", "request_id": "corrupt", "parts": 1,
                "world_id": "w", "dimension": "minecraft:overworld", "anchor": [0, 80, 0],
            })
        self.assertEqual(raised.exception.code, "PAYLOAD_STAGING_CORRUPT")
        out = self.payloads.cancel({
            "session_id": "s", "request_id": "corrupt", "kind": "bind",
        })
        self.assertTrue(out["cancelled"])
        self.assertFalse(self.payloads.staging_corrupt)

    def test_e26_09_session_switch_identity_isolation(self):
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "old", "request_id": "a", "kind": "bind", "index": 0, "text": text,
        })
        with self.assertRaises(Conflict) as raised:
            self.payloads.part({
                "session_id": "new", "request_id": "b", "kind": "bind", "index": 0, "text": text,
            })
        self.assertIn(raised.exception.code, ("PAYLOAD_UPLOAD_BUSY", "PAYLOAD_IDENTITY_CONFLICT"))
        self.payloads.cancel({"session_id": "old", "request_id": "a", "kind": "bind"})
        self.payloads.part({
            "session_id": "new", "request_id": "b", "kind": "bind", "index": 0, "text": text,
        })
        self.payloads.commit_bind({
            "session_id": "new", "request_id": "b", "parts": 1,
            "world_id": "w", "dimension": "minecraft:overworld", "anchor": [0, 80, 0],
        })
        self.assertEqual(self.engine.binding["session_id"], "new")

    def test_e26_10_capacity_limit_code(self):
        self.payloads.part({
            "session_id": "s", "request_id": "cap", "kind": "bind", "index": 0, "text": "x",
        })
        huge = "y" * MAX_PAYLOAD_BYTES
        with self.assertRaises(Conflict) as raised:
            self.payloads.part({
                "session_id": "s", "request_id": "cap", "kind": "bind", "index": 1, "text": huge,
            })
        self.assertEqual(raised.exception.code, PAYLOAD_TOO_LARGE)

    def test_e26_11_repeated_transfers_clean_staging(self):
        staging_dir = self.payloads.directory
        staging_path = self.payloads.path
        for i in range(3):
            text = json.dumps(owned_entries(2, block="minecraft:orange_concrete"), separators=(",", ":"))
            rid = f"rep-{i}"
            self.payloads.part({
                "session_id": "s", "request_id": rid, "kind": "bind", "index": 0, "text": text,
            })
            self.payloads.commit_bind({
                "session_id": "s", "request_id": rid, "parts": 1,
                "world_id": "w", "dimension": "minecraft:overworld", "anchor": [0, 80, 0],
            })
            self.assertIsNone(self.payloads.identity)
            self.assertEqual(self.payloads.hashes, [])
            self.assertEqual(self.payloads.total_bytes, 0)
            self.assertEqual(staging_path.stat().st_size, 0)
            self.assertTrue(staging_dir.is_dir(), f"staging dir missing mid-cycle {i}")
        self.payloads.close()
        self.assertFalse(staging_dir.exists(), "E26-11: payloads.directory must disappear after close")

    def test_e26_12a_busy_while_computing(self):
        upload = SceneUploads(self.engine)
        release = threading.Event()
        started = threading.Event()

        def delayed_scene(*args, **kwargs):
            started.set()
            if not release.wait(5):
                raise TimeoutError("compute wait timed out")
            return None

        try:
            text_a = json.dumps(scene_body("e26-12a", block="minecraft:white_concrete", x=1))
            upload.part({"session_id": "s", "request_id": "e26-12a", "index": 0, "text": text_a})
            with patch.object(self.engine, "scene", side_effect=delayed_scene):
                upload.commit({"session_id": "s", "request_id": "e26-12a", "parts": 1})
                self.assertTrue(started.wait(5))
                text_b = json.dumps(scene_body("e26-12b", block="minecraft:blue_concrete", x=2))
                with self.assertRaises(Conflict) as raised:
                    upload.part({
                        "session_id": "s", "request_id": "e26-12b", "index": 0, "text": text_b,
                    })
                self.assertIn("computing", str(raised.exception).lower())
                release.set()
                deadline = time.monotonic() + 5
                while self.engine.scene_job and self.engine.scene_job.get("state") == "computing":
                    if time.monotonic() > deadline:
                        self.fail("compute did not finish")
                    time.sleep(0.01)
        finally:
            release.set()
            upload.close()

    def test_e26_12b_newer_scene_after_complete_before_ack_drain(self):
        upload = SceneUploads(self.engine)
        try:
            text_a = json.dumps(scene_body("e26-12c", block="minecraft:white_concrete", x=1))
            upload.part({"session_id": "s", "request_id": "e26-12c", "index": 0, "text": text_a})
            upload.commit({"session_id": "s", "request_id": "e26-12c", "parts": 1})
            deadline = time.monotonic() + 5
            while self.engine.scene_job["state"] == "computing" and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertEqual(self.engine.scene_job["state"], "complete")
            batch = self.engine.batch("s")
            self.assertEqual(batch["type"], "batch")
            # Newer scene while prior construction batch still inflight (not yet acked).
            text_b = json.dumps({
                **scene_body("e26-12d", block="minecraft:blue_concrete", x=1),
                "base_revision": self.engine.revision,
                "replace": False,
            })
            upload.part({"session_id": "s", "request_id": "e26-12d", "index": 0, "text": text_b})
            upload.commit({"session_id": "s", "request_id": "e26-12d", "parts": 1})
            deadline = time.monotonic() + 5
            while self.engine.scene_job["state"] == "computing" and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertEqual(self.engine.scene_job["state"], "complete")
            self.engine.ack({
                "session_id": "s",
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })
            for _ in range(100):
                nxt = self.engine.batch("s")
                if nxt["type"] == "idle":
                    break
                self.engine.ack({
                    "session_id": "s",
                    "batch_id": nxt["batch_id"],
                    "results": ["ok"] * len(nxt["operations"]),
                })
            for block in self.engine.desired.values():
                self.assertEqual(block, "minecraft:blue_concrete")
            self.assertEqual(self.engine.acknowledged, self.engine.desired)
        finally:
            upload.close()

    def test_e26_http_cancel_path(self):
        """Real HTTP cancel regression used by E26-08 / ED-R pairing stories."""
        engine = Engine(state_path=Path(self.tmpdir.name) / "http-e26.json")
        engine.bind({
            "session_id": "s",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": [],
        })
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler_factory(engine, "tok"))
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        port = server.server_port

        def call(path, data):
            req = Request(
                f"http://127.0.0.1:{port}{path}",
                json.dumps(data).encode(),
                headers={"Authorization": "Bearer tok", "Content-Type": "application/json"},
            )
            with urlopen(req, timeout=10) as reply:
                return json.load(reply)

        try:
            text = json.dumps(owned_entries(2), separators=(",", ":"))
            call("/v1/payload/part", {
                "session_id": "s", "request_id": "http", "kind": "bind", "index": 0, "text": text,
            })
            cancelled = call("/v1/payload/cancel", {
                "session_id": "s", "request_id": "http", "kind": "bind",
            })
            self.assertTrue(cancelled["cancelled"])
        finally:
            server.shutdown()
            server.server_close()
            thread.join(2)


if __name__ == "__main__":
    unittest.main()
