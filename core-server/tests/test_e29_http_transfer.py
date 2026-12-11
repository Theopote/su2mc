"""E29-C: real HTTP transfer timings for Scene / Owned Bind / Undo Notice.

Enable with SU2MC_E29_HTTP=1 (not default CI).
Uses unique-coordinate datasets (not duplicate-owned filler).
"""

from __future__ import annotations

import json
import os
import tempfile
import threading
import time
import unittest
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

from su2mc_core.engine import Engine, IDENTITY
from su2mc_core.server import handler_factory


PART = 256 * 1024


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


@unittest.skipUnless(os.environ.get("SU2MC_E29_HTTP") == "1", "set SU2MC_E29_HTTP=1")
class E29HttpTransferTests(unittest.TestCase):
    def test_http_scene_bind_undo_timings(self):
        rows = []
        with tempfile.TemporaryDirectory() as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            engine.bind({
                "session_id": "e29h",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
                "owned": [],
            })
            handler = handler_factory(engine, "tok")
            server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            host, port = "127.0.0.1", server.server_port
            url = f"http://{host}:{port}"
            scene_uploads = handler.uploads
            payload_uploads = handler.payloads

            def call(path, data):
                req = urllib.request.Request(
                    url + path,
                    data=json.dumps(data).encode(),
                    headers={
                        "Authorization": "Bearer tok",
                        "Content-Type": "application/json",
                        "X-SU2MC-Client": "test",
                    },
                )
                with urllib.request.urlopen(req, timeout=120) as response:
                    return json.load(response)

            def wait_scene(state="complete", timeout=60):
                deadline = time.monotonic() + timeout
                while time.monotonic() < deadline:
                    job = engine.scene_job or {}
                    if job.get("state") == state:
                        return job
                    time.sleep(0.05)
                raise AssertionError(f"scene_job did not reach {state}: {engine.scene_job}")

            try:
                # --- SketchUp-scale Scene: many unique instances ---
                instances = {}
                for i in range(2_000):
                    m = list(IDENTITY)
                    m[3] = float(i % 50)
                    m[11] = float(i // 50)
                    instances[f"i-{i}"] = {"mesh_id": "cube", "transform": m}
                scene = {
                    "session_id": "e29h",
                    "request_id": "scene-1",
                    "base_revision": 0,
                    "replace": True,
                    "scale": 1,
                    "origin": [0, 0, 0],
                    "block": "minecraft:white_concrete",
                    "meshes": {"cube": cube()},
                    "instances": instances,
                    "deleted": [],
                }
                rows.append(self._timed_segments(
                    label="scene",
                    serialize=lambda: json.dumps(scene, separators=(",", ":")),
                    part_path="/v1/scene/part",
                    commit_path="/v1/scene/commit",
                    session="e29h",
                    request_id="scene-1",
                    call=call,
                    commit_extra={},
                    staging_path=scene_uploads.path,
                ))
                wait_scene("complete")
                rows[-1]["revision"] = engine.revision
                rows[-1]["target_blocks"] = engine.status().get("target_blocks")

                # --- Minecraft Owned Bind: unique coords ---
                owned = owned_entries(20_000)
                rows.append(self._timed_segments(
                    label="owned_bind",
                    serialize=lambda: json.dumps(owned, separators=(",", ":")),
                    part_path="/v1/payload/part",
                    commit_path="/v1/bind/commit",
                    session="e29h",
                    request_id="bind-1",
                    call=call,
                    kind="bind",
                    commit_extra={
                        "world_id": "w",
                        "dimension": "minecraft:overworld",
                        "anchor": [0, 80, 0],
                    },
                    staging_path=payload_uploads.path,
                ))
                rows[-1]["acknowledged"] = len(engine.acknowledged)

                # --- Undo Notice: unique positions ---
                undo_pos = positions(20_000)
                rows.append(self._timed_segments(
                    label="undo_notice",
                    serialize=lambda: json.dumps(undo_pos, separators=(",", ":")),
                    part_path="/v1/payload/part",
                    commit_path="/v1/undo/commit",
                    session="e29h",
                    request_id="undo-1",
                    call=call,
                    kind="undo",
                    commit_extra={"undo_id": "e29-undo-1", "epoch": 0},
                    staging_path=payload_uploads.path,
                ))
                rows[-1]["processed_undo"] = "e29-undo-1" in engine.processed_undo_ids
            finally:
                server.shutdown()
                scene_uploads.close()
                payload_uploads.close()

        out_dir = Path(__file__).resolve().parents[2] / ".su2mc"
        out_dir.mkdir(parents=True, exist_ok=True)
        payload = {"ship": "0.10.35", "rows": rows}
        (out_dir / "e29-http-transfer-latest.json").write_text(
            json.dumps(payload, indent=2), encoding="utf-8"
        )
        print("E29_HTTP " + json.dumps(rows))
        for row in rows:
            self.assertGreater(row["bytes"], 0)
            self.assertGreaterEqual(row["parts"], 1)

    def _timed_segments(
        self,
        *,
        label,
        serialize,
        part_path,
        commit_path,
        session,
        request_id,
        call,
        commit_extra,
        kind=None,
        staging_path=None,
    ):
        t0 = time.perf_counter()
        text = serialize()
        serialize_s = time.perf_counter() - t0
        raw = text.encode("utf-8")
        parts = [text[i:i + PART] for i in range(0, len(text), PART)]
        t1 = time.perf_counter()
        for index, part in enumerate(parts):
            body = {
                "session_id": session,
                "request_id": request_id,
                "index": index,
                "text": part,
            }
            if kind is not None:
                body["kind"] = kind
            call(part_path, body)
        part_s = time.perf_counter() - t1
        t2 = time.perf_counter()
        commit_body = {
            "session_id": session,
            "request_id": request_id,
            "parts": len(parts),
            **commit_extra,
        }
        call(commit_path, commit_body)
        commit_s = time.perf_counter() - t2
        staging_bytes = None
        if staging_path is not None and Path(staging_path).exists():
            staging_bytes = Path(staging_path).stat().st_size
        return {
            "label": label,
            "bytes": len(raw),
            "parts": len(parts),
            "serialize_s": round(serialize_s, 4),
            "part_s": round(part_s, 4),
            "commit_s": round(commit_s, 4),
            "total_s": round(serialize_s + part_s + commit_s, 4),
            "staging_bytes": staging_bytes,
        }


if __name__ == "__main__":
    unittest.main()
