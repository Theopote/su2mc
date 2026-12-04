"""Segmented JSON payload uploads for large bind owned[] and undo positions[].

Mirrors SceneUploads: ordered parts, hash idempotence, TTL, then atomic commit.
Each HTTP part stays under MAX_BODY; assembled payload may exceed 8 MiB.
"""
from __future__ import annotations

import hashlib
import json
import os
import shutil
import tempfile
import threading
import time
import weakref
from pathlib import Path

from .engine import Conflict
from .lifecycle import process_alive

MAX_PAYLOAD_BYTES = 64 * 1024 * 1024
MAX_PAYLOAD_PARTS = 1024
PAYLOAD_TTL_SECONDS = 300


def cleanup_abandoned_payloads(root):
    for directory in Path(root).glob("su2mc-payload-*"):
        marker = directory / "owner.json"
        try:
            if directory.is_symlink() or directory.is_junction() or not directory.is_dir():
                continue
            owner = json.loads(marker.read_text("utf-8"))
            if (
                not isinstance(owner, dict)
                or owner.get("format") != "su2mc-payload-v1"
                or type(owner.get("pid")) is not int
                or owner["pid"] <= 0
            ):
                continue
            if time.time() - marker.stat().st_mtime > 86400 and not process_alive(owner["pid"]):
                shutil.rmtree(directory)
        except (OSError, ValueError):
            continue


class PayloadUploads:
    def __init__(self, engine):
        self.engine = engine
        self.lock = threading.RLock()
        cleanup_abandoned_payloads(tempfile.gettempdir())
        self.directory = Path(tempfile.mkdtemp(prefix="su2mc-payload-"))
        (self.directory / "owner.json").write_text(
            json.dumps({"format": "su2mc-payload-v1", "pid": os.getpid()}), encoding="utf-8"
        )
        self._cleanup = weakref.finalize(self, shutil.rmtree, self.directory, ignore_errors=True)
        self.path = self.directory / "payload.json"
        self.identity = None  # (session_id, request_id, kind)
        self.hashes = []
        self.total_bytes = 0
        self.last_activity = 0

    def close(self):
        self._cleanup()

    def _reset(self, identity):
        cleanup_abandoned_payloads(tempfile.gettempdir())
        self.identity = identity
        self.hashes = []
        self.total_bytes = 0
        self.path.write_bytes(b"")

    def part(self, data):
        kind = data.get("kind")
        if kind not in ("bind", "undo"):
            raise ValueError("payload kind must be bind or undo")
        identity = (data["session_id"], data["request_id"], kind)
        index = data["index"]
        text = data["text"]
        if (
            not isinstance(identity[1], str)
            or not 1 <= len(identity[1]) <= 80
            or type(index) is not int
            or index < 0
            or not isinstance(text, str)
        ):
            raise ValueError("Invalid payload segment")
        if kind == "undo":
            self.engine.check(identity[0])
        elif self.engine.binding and self.engine.binding.get("session_id") != identity[0]:
            raise Conflict("Minecraft binding changed; reconnect and synchronize selection")
        with self.lock:
            if self.identity and time.monotonic() - self.last_activity > PAYLOAD_TTL_SECONDS:
                self.identity = None
                self.hashes = []
                self.total_bytes = 0
                self.path.write_bytes(b"")
            if identity != self.identity:
                if index != 0:
                    raise Conflict("Payload upload restarted; resend from segment zero")
                self._reset(identity)
            self.last_activity = time.monotonic()
            fingerprint = hashlib.sha256(text.encode("utf-8")).hexdigest()
            if index < len(self.hashes):
                if fingerprint != self.hashes[index]:
                    raise Conflict("Payload segment changed")
            elif index == len(self.hashes):
                encoded = text.encode("utf-8")
                if self.total_bytes + len(encoded) > MAX_PAYLOAD_BYTES:
                    raise ValueError(f"Payload upload exceeds {MAX_PAYLOAD_BYTES // 1024 // 1024} MiB")
                if len(self.hashes) >= MAX_PAYLOAD_PARTS:
                    raise ValueError(f"Payload upload exceeds {MAX_PAYLOAD_PARTS} parts")
                with self.path.open("ab") as stream:
                    stream.write(encoded)
                self.hashes.append(fingerprint)
                self.total_bytes += len(encoded)
            else:
                raise Conflict("Payload segments must arrive in order")
            return {"received": index, "kind": kind}

    def _assembled(self, data, kind):
        identity = (data["session_id"], data["request_id"], kind)
        with self.lock:
            if kind == "undo":
                self.engine.check(identity[0])
            elif self.engine.binding and self.engine.binding.get("session_id") != identity[0]:
                raise Conflict("Minecraft binding changed; reconnect and synchronize selection")
            if self.identity is not None and time.monotonic() - self.last_activity > PAYLOAD_TTL_SECONDS:
                raise Conflict("Payload upload expired; resend from segment zero")
            if (
                identity != self.identity
                or type(data.get("parts")) is not int
                or data["parts"] != len(self.hashes)
                or not self.hashes
            ):
                raise Conflict("Payload upload incomplete")
            raw = self.path.read_text(encoding="utf-8")
            try:
                return json.loads(raw)
            except json.JSONDecodeError as exc:
                raise ValueError(f"Assembled payload is not valid JSON: {exc}") from exc

    def commit_bind(self, data):
        owned = self._assembled(data, "bind")
        if not isinstance(owned, list):
            raise ValueError("Assembled bind payload must be a JSON array of owned entries")
        bind_data = {
            "session_id": data["session_id"],
            "world_id": data["world_id"],
            "dimension": data["dimension"],
            "anchor": data["anchor"],
            "owned": owned,
        }
        result = self.engine.bind(bind_data)
        with self.lock:
            self.identity = None
            self.hashes = []
            self.total_bytes = 0
            self.path.write_bytes(b"")
        return result

    def commit_undo(self, data):
        positions = self._assembled(data, "undo")
        if not isinstance(positions, list):
            raise ValueError("Assembled undo payload must be a JSON array of positions")
        undo_data = {
            "session_id": data["session_id"],
            "positions": positions,
            "undo_id": data.get("undo_id"),
            "epoch": data.get("epoch"),
            "world_id": data.get("world_id"),
            "dimension": data.get("dimension"),
        }
        result = self.engine.undo(undo_data)
        with self.lock:
            self.identity = None
            self.hashes = []
            self.total_bytes = 0
            self.path.write_bytes(b"")
        return result
