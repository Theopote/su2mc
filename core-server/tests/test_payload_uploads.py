"""Segmented bind/undo payload uploads and size baselines."""
import http.client
import json
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

from unittest.mock import patch

from su2mc_core.engine import Conflict, Engine, RECOVERY_REQUIRED
from su2mc_core.payload_uploads import (
    PayloadUploads,
    MAX_PAYLOAD_BYTES,
    PAYLOAD_TTL_SECONDS,
    PAYLOAD_ABANDON_SECONDS,
)
from su2mc_core.server import MAX_BODY, handler_factory


def owned_entries(count, block="minecraft:white_concrete"):
    return [{"pos": [i, 80, 0], "block": block} for i in range(count)]


def positions(count):
    return [[i, 80, 0] for i in range(count)]


class PayloadBaselineTests(unittest.TestCase):
    def test_owned_and_undo_json_sizes_vs_8mib(self):
        samples = {
            10_000: (548_891, 118_891),
            50_000: (2_788_891, 638_891),
            100_000: (5_588_891, 1_288_891),
            160_000: (9_008_891, 2_128_891),
            200_000: (11_288_891, 2_688_891),
        }
        for count, (owned_expect, undo_expect) in samples.items():
            owned = len(json.dumps(owned_entries(count), separators=(",", ":")).encode("utf-8"))
            undo = len(json.dumps(positions(count), separators=(",", ":")).encode("utf-8"))
            self.assertEqual(owned, owned_expect, f"owned size drift at N={count}")
            self.assertEqual(undo, undo_expect, f"undo size drift at N={count}")
        self.assertGreater(samples[160_000][0], MAX_BODY)
        self.assertLessEqual(samples[100_000][0], MAX_BODY)
        undo_700k = len(json.dumps(positions(700_000), separators=(",", ":")).encode("utf-8"))
        self.assertGreater(undo_700k, MAX_BODY)
        self.assertLessEqual(MAX_PAYLOAD_BYTES, 256 * 1024 * 1024)


class PayloadUploadTests(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.TemporaryDirectory()
        self.engine = Engine(state_path=Path(self.tmpdir.name) / "core-state.json")
        self.payloads = PayloadUploads(self.engine)

    def tearDown(self):
        self.payloads.close()
        self.tmpdir.cleanup()

    def test_segmented_bind_applies_owned_atomically(self):
        owned = owned_entries(3)
        text = json.dumps(owned, separators=(",", ":"))
        mid = len(text) // 2
        self.payloads.part({
            "session_id": "s1", "request_id": "b1", "kind": "bind", "index": 0, "text": text[:mid],
        })
        self.payloads.part({
            "session_id": "s1", "request_id": "b1", "kind": "bind", "index": 1, "text": text[mid:],
        })
        status = self.payloads.commit_bind({
            "session_id": "s1",
            "request_id": "b1",
            "parts": 2,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.assertEqual(len(self.engine.acknowledged), 3)
        self.assertEqual(self.engine.binding["session_id"], "s1")
        self.assertIn("pending", status)

    def test_segmented_undo_after_bind(self):
        self.engine.bind({
            "session_id": "s1",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(2),
        })
        coords = positions(2)
        text = json.dumps(coords, separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "u1", "kind": "undo", "index": 0, "text": text,
        })
        self.payloads.commit_undo({
            "session_id": "s1",
            "request_id": "u1",
            "parts": 1,
            "undo_id": "seg-undo",
            "epoch": 0,
        })
        self.assertEqual(self.engine.acknowledged, {})
        self.assertIn("seg-undo", self.engine.processed_undo_ids)

    def test_d5_r12_segmented_undo_recovery_retry(self):
        """D5-R12: under undo_recovery, same-identity part+commit must reach engine.undo()."""
        self.engine.bind({
            "session_id": "s1",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(2),
        })
        coords = positions(2)
        text = json.dumps(coords, separators=(",", ":"))
        commit = {
            "session_id": "s1",
            "request_id": "u-rec",
            "parts": 1,
            "undo_id": "seg-rec",
            "epoch": 0,
        }
        with patch.object(self.engine, "_durable_checkpoint", side_effect=OSError("disk full")):
            self.payloads.part({
                "session_id": "s1", "request_id": "u-rec", "kind": "undo", "index": 0, "text": text,
            })
            with self.assertRaises(Conflict) as raised:
                self.payloads.commit_undo(commit)
        self.assertEqual(raised.exception.code, RECOVERY_REQUIRED)
        self.assertEqual(self.engine.undo_recovery["undo_id"], "seg-rec")
        with self.assertRaises(Conflict) as blocked:
            self.engine.batch("s1")
        self.assertEqual(blocked.exception.code, RECOVERY_REQUIRED)
        # Staging reused: wrong undo_id still blocked by scoped gate.
        with self.assertRaises(Conflict) as wrong:
            self.payloads.commit_undo({**commit, "undo_id": "wrong-id"})
        self.assertEqual(wrong.exception.code, RECOVERY_REQUIRED)
        # Same session may re-ACK the staged part while recovering (must carry undo_id).
        self.payloads.part({
            "session_id": "s1", "request_id": "u-rec", "kind": "undo", "index": 0, "text": text,
            "undo_id": "seg-rec",
        })
        status = self.payloads.commit_undo(commit)
        self.assertIsNone(self.engine.recovery_error)
        self.assertIsNone(self.engine.undo_recovery)
        # Bind-only fixture never had ready=true — restore must not invent it (0.10.57).
        self.assertFalse(self.engine.ready)
        self.assertIn("pending", status)
        # Gate lifted: batch is allowed even when idle/not ready.
        batch = self.engine.batch("s1")
        self.assertIn("type", batch)

    def test_http_segmented_bind_exceeds_direct_body_limit(self):
        engine = Engine(state_path=Path(self.tmpdir.name) / "http-state.json")
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler_factory(engine, "tok"))
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        host, port = "127.0.0.1", server.server_port
        url = f"http://{host}:{port}"

        def expect_413(path):
            # Content-Length alone triggers 413; avoid writing a multi-MiB body (Windows aborts).
            conn = http.client.HTTPConnection(host, port, timeout=10)
            try:
                conn.putrequest("POST", path)
                conn.putheader("Authorization", "Bearer tok")
                conn.putheader("Content-Type", "application/json")
                conn.putheader("Content-Length", str(MAX_BODY + 1))
                conn.endheaders()
                response = conn.getresponse()
                body = response.read()
                self.assertEqual(response.status, 413, body.decode("utf-8", "replace"))
            finally:
                conn.close()

        def call(path, data):
            req = urllib.request.Request(
                url + path,
                data=json.dumps(data).encode(),
                headers={"Authorization": "Bearer tok", "Content-Type": "application/json"},
            )
            with urllib.request.urlopen(req) as response:
                return json.load(response)

        try:
            owned = owned_entries(160_000)
            text = json.dumps(owned, separators=(",", ":"))
            self.assertGreater(len(text.encode("utf-8")), MAX_BODY)
            expect_413("/v1/bind")
            chunk = 3 * 1024 * 1024
            parts = [text[i:i + chunk] for i in range(0, len(text), chunk)]
            for index, part in enumerate(parts):
                call("/v1/payload/part", {
                    "session_id": "http-s",
                    "request_id": "big-bind",
                    "kind": "bind",
                    "index": index,
                    "text": part,
                })
            status = call("/v1/bind/commit", {
                "session_id": "http-s",
                "request_id": "big-bind",
                "parts": len(parts),
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            self.assertEqual(len(engine.acknowledged), 160_000)
            self.assertIn("pending", status)

            undo_text = json.dumps(positions(700_000), separators=(",", ":"))
            self.assertGreater(len(undo_text.encode("utf-8")), MAX_BODY)
            expect_413("/v1/undo")
            undo_parts = [undo_text[i:i + chunk] for i in range(0, len(undo_text), chunk)]
            for index, part in enumerate(undo_parts):
                call("/v1/payload/part", {
                    "session_id": "http-s",
                    "request_id": "big-undo",
                    "kind": "undo",
                    "index": index,
                    "text": part,
                })
            call("/v1/undo/commit", {
                "session_id": "http-s",
                "request_id": "big-undo",
                "parts": len(undo_parts),
                "undo_id": "big-undo",
                "epoch": 0,
            })
            self.assertIn("big-undo", engine.processed_undo_ids)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=5)
            server.RequestHandlerClass.uploads.close()
            server.RequestHandlerClass.payloads.close()

    def test_bind_new_session_while_core_has_old_session(self):
        self.engine.bind({
            "session_id": "session-a",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(1),
        })
        owned = owned_entries(4)
        text = json.dumps(owned, separators=(",", ":"))
        mid = len(text) // 2
        self.payloads.part({
            "session_id": "session-b", "request_id": "rebind", "kind": "bind", "index": 0, "text": text[:mid],
        })
        self.payloads.part({
            "session_id": "session-b", "request_id": "rebind", "kind": "bind", "index": 1, "text": text[mid:],
        })
        status = self.payloads.commit_bind({
            "session_id": "session-b",
            "request_id": "rebind",
            "parts": 2,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.assertEqual(self.engine.binding["session_id"], "session-b")
        self.assertEqual(len(self.engine.acknowledged), 4)
        self.assertIn("pending", status)

    def test_commit_receipt_replays_after_staging_cleared(self):
        owned = owned_entries(2)
        text = json.dumps(owned, separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "recv", "kind": "bind", "index": 0, "text": text,
        })
        commit = {
            "session_id": "s1",
            "request_id": "recv",
            "parts": 1,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        }
        first = self.payloads.commit_bind(commit)
        second = self.payloads.commit_bind(commit)
        self.assertEqual(first, second)
        self.assertEqual(self.engine.binding["session_id"], "s1")
        with self.assertRaises(Conflict):
            self.payloads.commit_bind({**commit, "anchor": [1, 80, 0]})

    def test_d14_01_receipt_replay_rejects_rebind_generation(self):
        """D14-01: same request_id after rebind must not silently succeed."""
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "old-recv", "kind": "bind", "index": 0, "text": text,
        })
        commit = {
            "session_id": "s1",
            "request_id": "old-recv",
            "parts": 1,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        }
        self.payloads.commit_bind(commit)
        gen_before = self.engine.bind_generation
        # Same-session rebind bumps generation; old receipt must not apply.
        self.engine.bind({
            "session_id": "s1",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(1, block="minecraft:orange_concrete"),
        })
        self.assertGreater(self.engine.bind_generation, gen_before)
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_bind(commit)
        self.assertEqual(raised.exception.code, "PAYLOAD_SUPERSEDED")

    def test_d14_01_receipt_replay_rejects_content_change_same_meta(self):
        """D14-01 last mile: same request_id/meta with different staging body must not replay."""
        text_a = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "body-chg", "kind": "bind", "index": 0, "text": text_a,
        })
        commit = {
            "session_id": "s1",
            "request_id": "body-chg",
            "parts": 1,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        }
        self.payloads.commit_bind(commit)
        # Re-upload different owned under the same identity; assemble succeeds → fingerprint gate.
        text_b = json.dumps(owned_entries(3, block="minecraft:stone"), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "body-chg", "kind": "bind", "index": 0, "text": text_b,
        })
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_bind(commit)
        self.assertEqual(raised.exception.code, "PAYLOAD_COMMIT_CHANGED")
        # Incomplete assemble with leftover different bytes must also refuse silent replay.
        self.payloads.path.write_bytes(text_b.encode("utf-8"))
        self.payloads.identity = None
        self.payloads.hashes = []
        self.payloads.total_bytes = 0
        with self.assertRaises(Conflict) as raised2:
            self.payloads.commit_bind(commit)
        self.assertEqual(raised2.exception.code, "PAYLOAD_COMMIT_CHANGED")

    def test_d14_01_undo_receipt_requires_binding(self):
        """D14-01: undo receipt replay must reject when binding session changes."""
        self.engine.bind({
            "session_id": "s1",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(2),
        })
        text = json.dumps(positions(1), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "u1", "kind": "undo", "index": 0, "text": text,
        })
        commit = {
            "session_id": "s1",
            "request_id": "u1",
            "parts": 1,
            "undo_id": "undo-1",
            "epoch": 0,
        }
        self.payloads.commit_undo(commit)
        # Foreign session binding — old undo receipt must not replay.
        self.engine.bind({
            "session_id": "s2",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": [],
        })
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_undo(commit)
        self.assertIn(
            raised.exception.code,
            ("PAYLOAD_BINDING_CHANGED", "PAYLOAD_SUPERSEDED"),
        )

    def test_r8_05_bind_receipt_rejects_height_change_same_request(self):
        """R8-05: same request_id with different build height must not replay old receipt."""
        text = json.dumps(owned_entries(1), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "hgt", "kind": "bind", "index": 0, "text": text,
        })
        commit = {
            "session_id": "s1",
            "request_id": "hgt",
            "parts": 1,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
        }
        self.payloads.commit_bind(commit)
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_bind({**commit, "build_max_y": 50})
        self.assertEqual(raised.exception.code, "PAYLOAD_COMMIT_CHANGED")

    def test_direct_bind_invalidates_stale_segmented_commit(self):
        text_a = json.dumps(owned_entries(2), separators=(",", ":"))
        gen_before = self.engine.bind_generation
        self.payloads.part({
            "session_id": "old", "request_id": "stale", "kind": "bind", "index": 0, "text": text_a,
        })
        self.assertEqual(self.payloads.staging_bind_generation, gen_before)
        # Direct /v1/bind path bumps Engine.bind_generation.
        self.engine.bind({
            "session_id": "new",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(3),
        })
        self.assertGreater(self.engine.bind_generation, gen_before)
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_bind({
                "session_id": "old",
                "request_id": "stale",
                "parts": 1,
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
        self.assertIn("superseded", str(raised.exception).lower())
        self.assertEqual(self.engine.binding["session_id"], "new")

    def test_bind_generation_persisted_with_binding(self):
        self.engine.bind({
            "session_id": "gen-persist",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": [],
        })
        gen = self.engine.bind_generation
        self.assertGreater(gen, 0)
        snapshot = json.loads(self.engine.state_path.read_text("utf-8"))
        self.assertEqual(snapshot["bind_generation"], gen)
        # Same-session rebind also persists the advanced generation.
        self.engine.bind({
            "session_id": "gen-persist",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(1),
        })
        self.assertEqual(self.engine.bind_generation, gen + 1)
        snapshot = json.loads(self.engine.state_path.read_text("utf-8"))
        self.assertEqual(snapshot["bind_generation"], gen + 1)
        restored = Engine(state_path=self.engine.state_path)
        self.assertEqual(restored.bind_generation, gen + 1)

    def test_bind_receipt_rejected_after_session_replaced(self):
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "recv", "kind": "bind", "index": 0, "text": text,
        })
        commit = {
            "session_id": "s1",
            "request_id": "recv",
            "parts": 1,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        }
        self.payloads.commit_bind(commit)
        self.engine.bind({
            "session_id": "s2",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(1),
        })
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_bind(commit)
        # D14-01: generation gate fires first (SUPERSEDED); binding change is equivalent reject.
        self.assertIn(
            raised.exception.code,
            ("PAYLOAD_SUPERSEDED", "PAYLOAD_BINDING_CHANGED"),
        )

    def test_expired_staging_requires_resend_from_zero(self):
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "ttl", "kind": "bind", "index": 0, "text": text[:10],
        })
        self.payloads.last_activity = time.monotonic() - PAYLOAD_TTL_SECONDS - 1
        with self.assertRaises(Conflict):
            self.payloads.part({
                "session_id": "s1", "request_id": "ttl", "kind": "bind", "index": 1, "text": text[10:],
            })
        self.payloads.part({
            "session_id": "s1", "request_id": "ttl", "kind": "bind", "index": 0, "text": text,
        })
        status = self.payloads.commit_bind({
            "session_id": "s1",
            "request_id": "ttl",
            "parts": 1,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.assertIn("pending", status)

    def test_commit_without_staging_or_receipt_asks_restart(self):
        # R7-13: no receipt → keep PAYLOAD_INCOMPLETE (do not lie as EXPIRED/segment-zero).
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_bind({
                "session_id": "ghost",
                "request_id": "none",
                "parts": 1,
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
        self.assertEqual(raised.exception.code, "PAYLOAD_INCOMPLETE")
        self.assertIn("incomplete", str(raised.exception).lower())

    def test_other_session_part0_does_not_clobber_staging(self):
        """C-07: foreign part(0) must Conflict instead of silent _reset."""
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "keep", "kind": "bind", "index": 0, "text": text[:10],
        })
        with self.assertRaises(Conflict) as raised:
            self.payloads.part({
                "session_id": "s2", "request_id": "intruder", "kind": "bind", "index": 0, "text": text,
            })
        self.assertIn("another upload", str(raised.exception).lower())
        # Original staging still accepts its next segment.
        self.payloads.part({
            "session_id": "s1", "request_id": "keep", "kind": "bind", "index": 1, "text": text[10:],
        })

    def test_part_rejects_non_string_session_id(self):
        """C-13: non-str session_id must fail validation before staging."""
        with self.assertRaises(ValueError):
            self.payloads.part({
                "session_id": 123, "request_id": "r1", "kind": "bind", "index": 0, "text": "[]",
            })

    def test_ec_r06_partial_write_rollback_allows_retry(self):
        """EC-R06: failed append truncates; hashes unchanged; same index retries."""
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads._fail_next_append = True
        with self.assertRaises(Conflict) as raised:
            self.payloads.part({
                "session_id": "s1", "request_id": "roll", "kind": "bind", "index": 0, "text": text[:8],
            })
        self.assertIn("rolled back", str(raised.exception).lower())
        self.assertEqual(self.payloads.hashes, [])
        self.assertEqual(self.payloads.total_bytes, 0)
        self.assertEqual(self.payloads.path.stat().st_size, 0)
        self.payloads.part({
            "session_id": "s1", "request_id": "roll", "kind": "bind", "index": 0, "text": text[:8],
        })
        self.assertEqual(len(self.payloads.hashes), 1)
        self.assertEqual(self.payloads.path.stat().st_size, 8)

    def test_d14_03_commit_rejects_truncated_payload_staging(self):
        """D14-03: truncated payload staging must not assemble/apply."""
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "trunc", "kind": "bind", "index": 0, "text": text,
        })
        self.assertGreater(self.payloads.total_bytes, 0)
        self.payloads.path.write_bytes(b"")
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_bind({
                "session_id": "s1",
                "request_id": "trunc",
                "parts": 1,
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
        self.assertEqual(raised.exception.code, "PAYLOAD_STAGING_CORRUPT")
        self.assertTrue(self.payloads.staging_corrupt)

    def test_ec_r06_truncate_failure_blocks_staging(self):
        """EC-R06: rollback failure sets staging_corrupt and blocks further writes."""
        text = json.dumps(owned_entries(1), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "corrupt", "kind": "bind", "index": 0, "text": text[:4],
        })
        prior_hashes = list(self.payloads.hashes)

        def boom(_prior):
            raise OSError("injected truncate failure")

        self.payloads._truncate_to = boom  # type: ignore[method-assign]
        self.payloads._fail_next_append = True
        with self.assertRaises(Conflict) as raised:
            self.payloads.part({
                "session_id": "s1", "request_id": "corrupt", "kind": "bind", "index": 1, "text": text[4:],
            })
        self.assertIn("corrupt", str(raised.exception).lower())
        self.assertTrue(self.payloads.staging_corrupt)
        self.assertEqual(self.payloads.hashes, prior_hashes)
        with self.assertRaises(Conflict):
            self.payloads.part({
                "session_id": "s1", "request_id": "corrupt", "kind": "bind", "index": 1, "text": text[4:],
            })

    def test_ec_r07_identity_cancel_bind_and_undo(self):
        """EC-R07: cancel requires matching identity; foreign cancel rejected."""
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "c1", "kind": "bind", "index": 0, "text": text[:6],
        })
        with self.assertRaises(Conflict):
            self.payloads.cancel({
                "session_id": "s2", "request_id": "c1", "kind": "bind",
            })
        out = self.payloads.cancel({
            "session_id": "s1", "request_id": "c1", "kind": "bind",
        })
        self.assertTrue(out["cancelled"])
        self.assertIsNone(self.payloads.identity)
        # Bind world, then exercise undo cancel without overlapping bind staging.
        self.engine.bind({
            "session_id": "s1",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(1),
        })
        pos = json.dumps(positions(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "u1", "kind": "undo", "index": 0, "text": pos,
        })
        self.payloads.cancel({"session_id": "s1", "request_id": "u1", "kind": "undo"})
        self.assertIsNone(self.payloads.identity)

    def test_ec_r07_bind_generation_supersedes_stale_staging(self):
        """EC-R07: newer bind generation may clear superseded bind staging on part(0)."""
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "old", "request_id": "stale", "kind": "bind", "index": 0, "text": text[:5],
        })
        gen_before = self.payloads.staging_bind_generation
        self.engine.bind({
            "session_id": "fresh",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": [],
        })
        self.assertNotEqual(gen_before, self.engine.bind_generation)
        self.payloads.part({
            "session_id": "fresh", "request_id": "new", "kind": "bind", "index": 0, "text": text,
        })
        self.assertEqual(self.payloads.identity, ("fresh", "new", "bind"))

    def test_ec_r08_fingerprint_matches_concat_form(self):
        raw = b'[{"pos":[0,80,0],"block":"minecraft:white_concrete"}]'
        meta = "abc123"
        legacy = __import__("hashlib").sha256(raw + b"\0" + meta.encode("ascii")).hexdigest()
        self.assertEqual(PayloadUploads._payload_fingerprint(raw, meta), legacy)

    def test_ec_r09_commit_receipt_replay_after_clear(self):
        """Commit receipt survives staging clear (lost HTTP response)."""
        owned = owned_entries(2)
        text = json.dumps(owned, separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "recv", "kind": "bind", "index": 0, "text": text,
        })
        first = self.payloads.commit_bind({
            "session_id": "s1",
            "request_id": "recv",
            "parts": 1,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.assertIsNone(self.payloads.identity)
        again = self.payloads.commit_bind({
            "session_id": "s1",
            "request_id": "recv",
            "parts": 1,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.assertEqual(first, again)

    def test_ec_r11_undo_staging_superseded_on_rebind(self):
        """EC-R11: undo staging clears when bind generation / session advances."""
        self.engine.bind({
            "session_id": "s1",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(1),
        })
        pos = json.dumps(positions(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "u-old", "kind": "undo", "index": 0, "text": pos[:4],
        })
        gen_before = self.payloads.staging_bind_generation
        self.engine.bind({
            "session_id": "s2",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(1),
        })
        self.assertNotEqual(gen_before, self.engine.bind_generation)
        # Foreign part(0) after supersession may clear and accept new identity.
        self.payloads.part({
            "session_id": "s2", "request_id": "u-new", "kind": "undo", "index": 0, "text": pos,
        })
        self.assertEqual(self.payloads.identity, ("s2", "u-new", "undo"))

    def test_ec_r12_error_codes_on_conflicts(self):
        """EC-R12: Conflict.code is machine-readable for MC recovery."""
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "busy", "kind": "bind", "index": 0, "text": text[:5],
        })
        with self.assertRaises(Conflict) as busy:
            self.payloads.part({
                "session_id": "s2", "request_id": "other", "kind": "bind", "index": 0, "text": text,
            })
        self.assertEqual(busy.exception.code, "PAYLOAD_UPLOAD_BUSY")
        self.payloads.staging_corrupt = True
        with self.assertRaises(Conflict) as corrupt:
            self.payloads.part({
                "session_id": "s1", "request_id": "busy", "kind": "bind", "index": 1, "text": text[5:],
            })
        self.assertEqual(corrupt.exception.code, "PAYLOAD_STAGING_CORRUPT")

    def test_ec_r14_clear_file_first_keeps_identity_on_wipe_fail(self):
        """EC-R14: wipe failure keeps corrupt + identity for cancel; no silent memory clear."""
        text = json.dumps(owned_entries(1), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "wipe", "kind": "bind", "index": 0, "text": text,
        })
        identity = self.payloads.identity

        def boom():
            raise OSError("injected wipe failure")

        self.payloads._wipe_payload_file = boom  # type: ignore[method-assign]
        with self.assertRaises(Conflict) as raised:
            self.payloads._clear_staging()
        self.assertEqual(raised.exception.code, "PAYLOAD_STAGING_CORRUPT")
        self.assertTrue(self.payloads.staging_corrupt)
        self.assertEqual(self.payloads.identity, identity)

    def test_ec_r14_commit_success_clear_fail_receipt_replay(self):
        """EC-R14: bind succeeds + clear fails → receipt replay does not re-bind."""
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "clr", "kind": "bind", "index": 0, "text": text,
        })
        wipe_calls = {"n": 0}
        real_wipe = self.payloads._wipe_payload_file

        def flaky_wipe():
            wipe_calls["n"] += 1
            if wipe_calls["n"] == 1:
                raise OSError("injected clear fail after bind")
            real_wipe()

        self.payloads._wipe_payload_file = flaky_wipe  # type: ignore[method-assign]
        first = self.payloads.commit_bind({
            "session_id": "s1",
            "request_id": "clr",
            "parts": 1,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.assertEqual(self.engine.binding["session_id"], "s1")
        self.assertTrue(self.payloads.staging_corrupt)
        owned_before = dict(self.engine.acknowledged)
        again = self.payloads.commit_bind({
            "session_id": "s1",
            "request_id": "clr",
            "parts": 1,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.assertEqual(first, again)
        self.assertEqual(self.engine.acknowledged, owned_before)

    def test_ec_r15_mid_append_partial_bytes_rollback(self):
        """EC-R15: mid-write fault truncates partial bytes; same index retries."""
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads._fail_mid_append_after = 3
        with self.assertRaises(Conflict) as raised:
            self.payloads.part({
                "session_id": "s1", "request_id": "mid", "kind": "bind", "index": 0, "text": text,
            })
        self.assertEqual(raised.exception.code, "PAYLOAD_WRITE_FAILED")
        self.assertEqual(self.payloads.path.stat().st_size, 0)
        self.assertEqual(self.payloads.hashes, [])
        self.payloads.part({
            "session_id": "s1", "request_id": "mid", "kind": "bind", "index": 0, "text": text,
        })
        self.assertEqual(self.payloads.path.stat().st_size, len(text.encode("utf-8")))

    def test_ec_r15_corrupt_staging_rejects_commit(self):
        """EC-R15: staging_corrupt blocks commit until cancel."""
        text = json.dumps(owned_entries(1), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "bad", "kind": "bind", "index": 0, "text": text,
        })
        self.payloads.staging_corrupt = True
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_bind({
                "session_id": "s1",
                "request_id": "bad",
                "parts": 1,
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
        self.assertEqual(raised.exception.code, "PAYLOAD_STAGING_CORRUPT")
        out = self.payloads.cancel({
            "session_id": "s1", "request_id": "bad", "kind": "bind",
        })
        self.assertTrue(out["cancelled"])
        self.payloads.part({
            "session_id": "s1", "request_id": "bad2", "kind": "bind", "index": 0, "text": text,
        })
        status = self.payloads.commit_bind({
            "session_id": "s1",
            "request_id": "bad2",
            "parts": 1,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.assertIn("pending", status)

    def test_ec_r15_http_payload_cancel_path(self):
        """EC-R15: real HTTP /v1/payload/cancel clears matching staging."""
        engine = Engine(state_path=Path(self.tmpdir.name) / "http-cancel-state.json")
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler_factory(engine, "tok"))
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        host, port = "127.0.0.1", server.server_port
        url = f"http://{host}:{port}"

        def call(path, data):
            req = urllib.request.Request(
                url + path,
                data=json.dumps(data).encode(),
                headers={"Authorization": "Bearer tok", "Content-Type": "application/json"},
            )
            with urllib.request.urlopen(req) as response:
                return json.load(response)

        def call_conflict(path, data):
            req = urllib.request.Request(
                url + path,
                data=json.dumps(data).encode(),
                headers={"Authorization": "Bearer tok", "Content-Type": "application/json"},
            )
            try:
                urllib.request.urlopen(req)
                self.fail("expected HTTPError")
            except urllib.error.HTTPError as exc:
                body = json.loads(exc.read().decode("utf-8"))
                self.assertEqual(exc.code, 409)
                return body

        try:
            text = json.dumps(owned_entries(2), separators=(",", ":"))
            call("/v1/payload/part", {
                "session_id": "http-c", "request_id": "c1", "kind": "bind",
                "index": 0, "text": text[:6],
            })
            foreign = call_conflict("/v1/payload/cancel", {
                "session_id": "other", "request_id": "c1", "kind": "bind",
            })
            self.assertEqual(foreign.get("code"), "PAYLOAD_IDENTITY_CONFLICT")
            cancelled = call("/v1/payload/cancel", {
                "session_id": "http-c", "request_id": "c1", "kind": "bind",
            })
            self.assertTrue(cancelled["cancelled"])
            # After cancel, new part(0) can start fresh.
            call("/v1/payload/part", {
                "session_id": "http-c", "request_id": "c2", "kind": "bind",
                "index": 0, "text": text,
            })
            status = call("/v1/bind/commit", {
                "session_id": "http-c",
                "request_id": "c2",
                "parts": 1,
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
            self.assertIn("pending", status)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=5)
            server.RequestHandlerClass.uploads.close()
            server.RequestHandlerClass.payloads.close()

    def test_ec_r15_old_session_interrupt_new_segmented_bind(self):
        """EC-R15: cancel old bind staging, then large-ish new-session segmented bind."""
        text_old = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "old", "request_id": "abort", "kind": "bind",
            "index": 0, "text": text_old[:8],
        })
        self.payloads.cancel({
            "session_id": "old", "request_id": "abort", "kind": "bind",
        })
        owned = owned_entries(50)
        text = json.dumps(owned, separators=(",", ":"))
        mid = len(text) // 2
        self.payloads.part({
            "session_id": "new", "request_id": "big", "kind": "bind", "index": 0, "text": text[:mid],
        })
        self.payloads.part({
            "session_id": "new", "request_id": "big", "kind": "bind", "index": 1, "text": text[mid:],
        })
        status = self.payloads.commit_bind({
            "session_id": "new",
            "request_id": "big",
            "parts": 2,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.assertEqual(self.engine.binding["session_id"], "new")
        self.assertEqual(len(self.engine.acknowledged), 50)
        self.assertIn("pending", status)

    def test_ed00a_bind_staging_not_superseded_by_session_mismatch(self):
        """ED-00A: in-flight bind session B stays valid while engine still bound to A."""
        self.engine.bind({
            "session_id": "session-a",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(1),
        })
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "session-b", "request_id": "bind-b", "kind": "bind",
            "index": 0, "text": text[:6],
        })
        self.assertFalse(self.payloads._staging_superseded())
        with self.assertRaises(Conflict) as busy:
            self.payloads.part({
                "session_id": "session-c", "request_id": "intruder", "kind": "bind",
                "index": 0, "text": text,
            })
        self.assertEqual(busy.exception.code, "PAYLOAD_UPLOAD_BUSY")
        self.assertEqual(self.payloads.identity, ("session-b", "bind-b", "bind"))

    def test_abandoned_bind_staging_reclaimed_on_part0(self):
        """Stale bind staging (cancel identity lost / lag reconnect) may be reclaimed after abandon TTL."""
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "orphaned", "request_id": "stale", "kind": "bind",
            "index": 0, "text": text[:6],
        })
        self.payloads.last_activity = time.monotonic() - PAYLOAD_ABANDON_SECONDS - 1
        self.payloads.part({
            "session_id": "fresh", "request_id": "new", "kind": "bind",
            "index": 0, "text": text,
        })
        self.assertEqual(self.payloads.identity, ("fresh", "new", "bind"))

    def test_ed00a_bind_generation_bump_clears_stale_bind_staging(self):
        """ED-00A: real bind_generation advance may clear prior bind staging on part(0)."""
        self.engine.bind({
            "session_id": "session-a",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": [],
        })
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "session-b", "request_id": "stale", "kind": "bind",
            "index": 0, "text": text[:5],
        })
        gen = self.payloads.staging_bind_generation
        self.engine.bind({
            "session_id": "session-c",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(1),
        })
        self.assertNotEqual(gen, self.engine.bind_generation)
        self.assertTrue(self.payloads._staging_superseded())
        self.payloads.part({
            "session_id": "session-c", "request_id": "fresh", "kind": "bind",
            "index": 0, "text": text,
        })
        self.assertEqual(self.payloads.identity, ("session-c", "fresh", "bind"))

    def test_ed00b_commit_superseded_after_generation_bump(self):
        """ED-00B: commit after foreign bind returns PAYLOAD_SUPERSEDED (not incomplete)."""
        text = json.dumps(owned_entries(2), separators=(",", ":"))
        self.payloads.part({
            "session_id": "old", "request_id": "stale", "kind": "bind", "index": 0, "text": text,
        })
        self.engine.bind({
            "session_id": "newer",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(1),
        })
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_bind({
                "session_id": "old",
                "request_id": "stale",
                "parts": 1,
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
        self.assertEqual(raised.exception.code, "PAYLOAD_SUPERSEDED")

    def test_r7_06_undo_commit_superseded_after_rebind(self):
        """R7-06: stale undo staging after same-session rebind must SUPERSEDED."""
        self.engine.bind({
            "session_id": "s1",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(2),
        })
        coords = positions(2)
        text = json.dumps(coords, separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "u-stale", "kind": "undo",
            "index": 0, "text": text,
        })
        gen_before = self.payloads.staging_bind_generation
        # Same session rebind bumps bind_generation while keeping check(session) valid.
        self.engine.bind({
            "session_id": "s1",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": owned_entries(2),
        })
        self.assertNotEqual(gen_before, self.engine.bind_generation)
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_undo({
                "session_id": "s1",
                "request_id": "u-stale",
                "parts": 1,
                "undo_id": "stale-undo",
                "epoch": 0,
            })
        self.assertEqual(raised.exception.code, "PAYLOAD_SUPERSEDED")
        self.assertEqual(len(self.engine.acknowledged), 2)

    def test_ed00d_payload_too_large_conflict_code(self):
        """ED-00D: cumulative byte / part caps raise Conflict with PAYLOAD_TOO_LARGE."""
        self.payloads.part({
            "session_id": "s1", "request_id": "big", "kind": "bind", "index": 0, "text": "x",
        })
        huge = "y" * MAX_PAYLOAD_BYTES
        with self.assertRaises(Conflict) as raised:
            self.payloads.part({
                "session_id": "s1", "request_id": "big", "kind": "bind", "index": 1, "text": huge,
            })
        self.assertEqual(raised.exception.code, "PAYLOAD_TOO_LARGE")

    def test_r7_13_incomplete_commit_without_receipt_keeps_code(self):
        """R7-13: first-time incomplete commit must not become PAYLOAD_EXPIRED."""
        with self.assertRaises(Conflict) as raised:
            self.payloads.commit_bind({
                "session_id": "s1",
                "request_id": "missing",
                "parts": 1,
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
            })
        self.assertEqual(raised.exception.code, "PAYLOAD_INCOMPLETE")

    def test_r7_17_cancel_abandons_identity_when_wipe_fails(self):
        """R7-17: cancel must clear memory identity even if staging wipe keeps failing."""
        text = json.dumps(owned_entries(1), separators=(",", ":"))
        self.payloads.part({
            "session_id": "s1", "request_id": "stuck", "kind": "bind", "index": 0, "text": text,
        })

        def boom():
            raise OSError("injected wipe failure")

        self.payloads._wipe_payload_file = boom  # type: ignore[method-assign]
        out = self.payloads.cancel({
            "session_id": "s1", "request_id": "stuck", "kind": "bind",
        })
        self.assertTrue(out["cancelled"])
        self.assertTrue(out.get("staging_corrupt"))
        self.assertIsNone(self.payloads.identity)
        self.assertTrue(self.payloads.staging_corrupt)


if __name__ == "__main__":
    unittest.main()
