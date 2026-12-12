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

            def metric_snap():
                m = engine.metrics
                return {
                    "snapshot_calls": int(m.get("snapshot_calls", 0)),
                    "snapshot_bytes": int(m.get("snapshot_bytes", 0)),
                    "backup_bytes": int(m.get("backup_bytes", 0)),
                    "wal_bytes": int(m.get("wal_bytes", 0)),
                    "persist_bytes": int(m.get("persist_bytes", 0)),
                    "wal_calls": int(m.get("wal_calls", 0)),
                }

            def finish_scene_row(row, before, desired_before=None):
                after = metric_snap()
                row["delta_snapshot_calls"] = after["snapshot_calls"] - before["snapshot_calls"]
                row["delta_snapshot_bytes"] = after["snapshot_bytes"] - before["snapshot_bytes"]
                row["delta_backup_bytes"] = after["backup_bytes"] - before["backup_bytes"]
                # snapshot_calls may include bak promote; surface both byte deltas.
                row["delta_full_snapshot_bytes"] = row["delta_snapshot_bytes"]
                row["delta_backup_promote_bytes"] = row["delta_backup_bytes"]
                row["delta_wal_bytes"] = after["wal_bytes"] - before["wal_bytes"]
                row["delta_persist_bytes"] = after["persist_bytes"] - before["persist_bytes"]
                row["delta_wal_calls"] = after["wal_calls"] - before["wal_calls"]
                row["revision"] = engine.revision
                row["target_blocks"] = engine.status().get("target_blocks")
                row["scene_target_count"] = len(engine.scene_target)
                if desired_before is not None:
                    changed = 0
                    after_desired = engine.desired
                    for pos in set(desired_before) | set(after_desired):
                        if desired_before.get(pos) != after_desired.get(pos):
                            changed += 1
                    row["changed_cells"] = changed
                try:
                    import resource  # type: ignore

                    row["ru_maxrss"] = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
                except Exception:
                    row["ru_maxrss"] = None
                return row

            color_settings = {
                "mode": "color",
                "palette": ["concrete", "glass", "wool"],
            }

            try:
                instances = {}
                for i in range(2_000):
                    m = list(IDENTITY)
                    m[3] = float(i % 50)
                    m[11] = float(i // 50)
                    instances[f"i-{i}"] = {"mesh_id": "cube", "transform": m}
                mesh0 = cube()
                mesh0["colors"] = [[220, 220, 220]] * 12
                scene = {
                    "session_id": "e29h",
                    "request_id": "scene-1",
                    "base_revision": 0,
                    "replace": True,
                    "scale": 1,
                    "origin": [0, 0, 0],
                    "block": "minecraft:white_concrete",
                    "meshes": {"cube": mesh0},
                    "instances": instances,
                    "deleted": [],
                    **color_settings,
                }
                before = metric_snap()
                rows.append(self._timed_segments(
                    label="scene_first",
                    serialize=lambda: json.dumps(scene, separators=(",", ":")),
                    part_path="/v1/scene/part",
                    commit_path="/v1/scene/commit",
                    session="e29h",
                    request_id="scene-1",
                    call=call,
                    commit_extra={},
                    staging_path=scene_uploads.path,
                    wait_complete=lambda: wait_scene("complete"),
                ))
                finish_scene_row(rows[-1], before)

                scene_noop = {**scene, "request_id": "scene-noop", "base_revision": engine.revision}
                before = metric_snap()
                rows.append(self._timed_segments(
                    label="scene_noop",
                    serialize=lambda: json.dumps(scene_noop, separators=(",", ":")),
                    part_path="/v1/scene/part",
                    commit_path="/v1/scene/commit",
                    session="e29h",
                    request_id="scene-noop",
                    call=call,
                    commit_extra={},
                    staging_path=scene_uploads.path,
                    wait_complete=lambda: wait_scene("complete"),
                ))
                finish_scene_row(rows[-1], before)

                mesh2 = cube()
                mesh2["colors"] = [[220, 40, 40]] * 12
                desired_before = dict(engine.desired)
                scene_mat = {
                    **scene,
                    "request_id": "scene-mat",
                    "base_revision": engine.revision,
                    "replace": False,
                    "meshes": {"cube": mesh2},
                    "instances": instances,
                    **color_settings,
                }
                before = metric_snap()
                rows.append(self._timed_segments(
                    label="scene_local_material",
                    serialize=lambda: json.dumps(scene_mat, separators=(",", ":")),
                    part_path="/v1/scene/part",
                    commit_path="/v1/scene/commit",
                    session="e29h",
                    request_id="scene-mat",
                    call=call,
                    commit_extra={},
                    staging_path=scene_uploads.path,
                    wait_complete=lambda: wait_scene("complete"),
                ))
                finish_scene_row(rows[-1], before, desired_before=desired_before)
                self.assertGreater(rows[-1]["changed_cells"], 0, rows[-1])

                moved = dict(instances)
                m0 = list(moved["i-0"]["transform"])
                m0[3] += 1.0
                moved["i-0"] = {**moved["i-0"], "transform": m0}
                desired_before = dict(engine.desired)
                scene_move = {
                    **scene,
                    "request_id": "scene-move",
                    "base_revision": engine.revision,
                    "replace": False,
                    "meshes": {},
                    "instances": moved,
                    **color_settings,
                }
                before = metric_snap()
                rows.append(self._timed_segments(
                    label="scene_move_instance",
                    serialize=lambda: json.dumps(scene_move, separators=(",", ":")),
                    part_path="/v1/scene/part",
                    commit_path="/v1/scene/commit",
                    session="e29h",
                    request_id="scene-move",
                    call=call,
                    commit_extra={},
                    staging_path=scene_uploads.path,
                    wait_complete=lambda: wait_scene("complete"),
                ))
                finish_scene_row(rows[-1], before, desired_before=desired_before)
                self.assertGreater(rows[-1]["changed_cells"], 0, rows[-1])

                added = dict(moved)
                m_add = list(IDENTITY)
                m_add[3] = 60.0
                m_add[11] = 60.0
                added["i-add"] = {"mesh_id": "cube", "transform": m_add}
                desired_before = dict(engine.desired)
                # Reuse existing mesh (empty uploads) — do not re-upload mesh0 or recolor.
                scene_add = {
                    **scene,
                    "request_id": "scene-add",
                    "base_revision": engine.revision,
                    "replace": False,
                    "meshes": {},
                    "instances": added,
                    **color_settings,
                }
                before = metric_snap()
                rows.append(self._timed_segments(
                    label="scene_add_component",
                    serialize=lambda: json.dumps(scene_add, separators=(",", ":")),
                    part_path="/v1/scene/part",
                    commit_path="/v1/scene/commit",
                    session="e29h",
                    request_id="scene-add",
                    call=call,
                    commit_extra={},
                    staging_path=scene_uploads.path,
                    wait_complete=lambda: wait_scene("complete"),
                ))
                finish_scene_row(rows[-1], before, desired_before=desired_before)
                self.assertGreater(rows[-1]["changed_cells"], 0, rows[-1])
                for pos, block in desired_before.items():
                    self.assertEqual(
                        engine.desired.get(pos),
                        block,
                        f"existing cell recolored at {pos}",
                    )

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
        payload = {"ship": "0.10.44", "rows": rows}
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
        wait_complete=None,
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
        # P2-03: commit_to_complete starts when Commit request is issued (not after response).
        t_commit = time.perf_counter()
        commit_body = {
            "session_id": session,
            "request_id": request_id,
            "parts": len(parts),
            **commit_extra,
        }
        call(commit_path, commit_body)
        commit_s = time.perf_counter() - t_commit
        commit_to_complete_s = None
        if wait_complete is not None:
            wait_complete()
            commit_to_complete_s = round(time.perf_counter() - t_commit, 4)
        staging_bytes = None
        if staging_path is not None and Path(staging_path).exists():
            staging_bytes = Path(staging_path).stat().st_size
        row = {
            "label": label,
            "bytes": len(raw),
            "parts": len(parts),
            "serialize_s": round(serialize_s, 4),
            "part_s": round(part_s, 4),
            "commit_s": round(commit_s, 4),
            "total_s": round(serialize_s + part_s + commit_s, 4),
            "staging_bytes": staging_bytes,
        }
        if commit_to_complete_s is not None:
            row["commit_to_complete_s"] = commit_to_complete_s
        return row


if __name__ == "__main__":
    unittest.main()
