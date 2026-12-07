"""Segmented JSON payload uploads for large bind owned[] and undo positions[].

Mirrors SceneUploads: ordered parts, hash idempotence, TTL, then atomic commit.
Each HTTP part stays under MAX_BODY; assembled payload may exceed 8 MiB.

Bind staging may use a new session_id (reconnect). Undo staging must match the
current binding. Bind generation lives on Engine so direct and segmented binds
share one counter. Successful commits keep a short receipt cache so lost HTTP
responses can be retried without re-uploading tens of MiB.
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
from collections import OrderedDict
from pathlib import Path

from .engine import Conflict
from .lifecycle import process_alive

MAX_PAYLOAD_BYTES = 64 * 1024 * 1024
MAX_PAYLOAD_PARTS = 1024
PAYLOAD_TTL_SECONDS = 300
# C-15: keep enough receipts for segmented bind/undo retries under packet loss.
MAX_COMMIT_RECEIPTS = 32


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
        self.staging_bind_generation = None
        self.receipts = OrderedDict()

    def close(self):
        self._cleanup()

    def _clear_staging(self):
        self.identity = None
        self.hashes = []
        self.total_bytes = 0
        self.staging_bind_generation = None
        self.path.write_bytes(b"")

    def _reset(self, identity):
        cleanup_abandoned_payloads(tempfile.gettempdir())
        self.identity = identity
        self.hashes = []
        self.total_bytes = 0
        self.path.write_bytes(b"")
        if identity[2] == "bind":
            self.staging_bind_generation = self.engine.bind_generation
        else:
            self.staging_bind_generation = None

    @staticmethod
    def _receipt_key(session_id, request_id, kind):
        return (session_id, request_id, kind)

    def _remember_receipt(self, key, fingerprint, meta_fingerprint, result):
        self.receipts[key] = {
            "fingerprint": fingerprint,
            "meta_fingerprint": meta_fingerprint,
            "result": result,
            "session_id": key[0],
            "kind": key[2],
        }
        while len(self.receipts) > MAX_COMMIT_RECEIPTS:
            self.receipts.popitem(last=False)

    @staticmethod
    def _bind_meta_fingerprint(data):
        meta = json.dumps(
            {
                "world_id": data["world_id"],
                "dimension": data["dimension"],
                "anchor": data["anchor"],
                "session_id": data["session_id"],
                "request_id": data["request_id"],
                "parts": data["parts"],
            },
            separators=(",", ":"),
            ensure_ascii=False,
        ).encode("utf-8")
        return hashlib.sha256(meta).hexdigest()

    @staticmethod
    def _undo_meta_fingerprint(data):
        meta = json.dumps(
            {
                "session_id": data["session_id"],
                "request_id": data["request_id"],
                "parts": data["parts"],
                "undo_id": data.get("undo_id"),
                "epoch": data.get("epoch"),
                "world_id": data.get("world_id"),
                "dimension": data.get("dimension"),
            },
            separators=(",", ":"),
            ensure_ascii=False,
        ).encode("utf-8")
        return hashlib.sha256(meta).hexdigest()

    @staticmethod
    def _payload_fingerprint(raw_bytes, meta_fingerprint):
        return hashlib.sha256(raw_bytes + b"\0" + meta_fingerprint.encode("ascii")).hexdigest()

    def _replay_receipt(self, key, meta_fingerprint):
        entry = self.receipts.get(key)
        if entry is None:
            # No staging and no receipt — client must restart from segment zero.
            raise Conflict("Payload upload expired; resend from segment zero")
        if entry.get("meta_fingerprint") != meta_fingerprint:
            raise Conflict("Payload commit changed for the same request_id")
        if key[2] == "bind":
            binding = self.engine.binding
            if not binding or binding.get("session_id") != key[0]:
                raise Conflict("Minecraft binding changed; reconnect and synchronize selection")
        return entry["result"]

    def part(self, data):
        kind = data.get("kind")
        if kind not in ("bind", "undo"):
            raise ValueError("payload kind must be bind or undo")
        identity = (data["session_id"], data["request_id"], kind)
        index = data["index"]
        text = data["text"]
        if (
            not isinstance(identity[0], str)
            or not isinstance(identity[1], str)
            or not 1 <= len(identity[1]) <= 80
            or type(index) is not int
            or index < 0
            or not isinstance(text, str)
        ):
            raise ValueError("Invalid payload segment")
        with self.lock:
            # C-14: undo binding check under payloads.lock; engine.lock nests inside.
            if kind == "undo":
                with self.engine.lock:
                    self.engine.check(identity[0])
            if self.identity and time.monotonic() - self.last_activity > PAYLOAD_TTL_SECONDS:
                self._clear_staging()
            if identity != self.identity:
                if index != 0:
                    raise Conflict("Payload upload restarted; resend from segment zero")
                # C-07: do not silently discard another session's in-flight staging.
                if self.identity is not None:
                    raise Conflict("another upload in progress")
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

    def _assembled_unlocked(self, data, kind):
        identity = (data["session_id"], data["request_id"], kind)
        if kind == "undo":
            self.engine.check(identity[0])
        if self.identity is not None and time.monotonic() - self.last_activity > PAYLOAD_TTL_SECONDS:
            raise Conflict("Payload upload expired; resend from segment zero")
        if (
            identity != self.identity
            or type(data.get("parts")) is not int
            or data["parts"] != len(self.hashes)
            or not self.hashes
        ):
            raise Conflict("Payload upload incomplete")
        if kind == "bind" and self.staging_bind_generation != self.engine.bind_generation:
            raise Conflict("Payload bind upload superseded by a newer binding")
        raw = self.path.read_bytes()
        try:
            parsed = json.loads(raw.decode("utf-8"))
        except json.JSONDecodeError as exc:
            raise ValueError(f"Assembled payload is not valid JSON: {exc}") from exc
        return parsed, raw

    def commit_bind(self, data):
        key = self._receipt_key(data["session_id"], data["request_id"], "bind")
        meta_fp = self._bind_meta_fingerprint(data)
        with self.lock:
            try:
                owned, raw = self._assembled_unlocked(data, "bind")
            except Conflict as exc:
                message = str(exc).lower()
                if "incomplete" in message or "expired" in message:
                    return self._replay_receipt(key, meta_fp)
                raise
            if not isinstance(owned, list):
                raise ValueError("Assembled bind payload must be a JSON array of owned entries")
            fingerprint = self._payload_fingerprint(raw, meta_fp)
            entry = self.receipts.get(key)
            if entry is not None:
                if entry["fingerprint"] != fingerprint or entry["meta_fingerprint"] != meta_fp:
                    raise Conflict("Payload commit changed for the same request_id")
                binding = self.engine.binding
                if not binding or binding.get("session_id") != key[0]:
                    raise Conflict("Minecraft binding changed; reconnect and synchronize selection")
                self._clear_staging()
                return entry["result"]
            expected = self.staging_bind_generation
            bind_data = {
                "session_id": data["session_id"],
                "world_id": data["world_id"],
                "dimension": data["dimension"],
                "anchor": data["anchor"],
                "owned": owned,
            }
            # Engine lock nests under payloads.lock; generation check + bind are atomic.
            result = self.engine.bind(bind_data, expected_generation=expected)
            self._remember_receipt(key, fingerprint, meta_fp, result)
            self._clear_staging()
            return result

    def commit_undo(self, data):
        key = self._receipt_key(data["session_id"], data["request_id"], "undo")
        meta_fp = self._undo_meta_fingerprint(data)
        with self.lock:
            try:
                positions, raw = self._assembled_unlocked(data, "undo")
            except Conflict as exc:
                message = str(exc).lower()
                if "incomplete" in message or "expired" in message:
                    return self._replay_receipt(key, meta_fp)
                raise
            if not isinstance(positions, list):
                raise ValueError("Assembled undo payload must be a JSON array of positions")
            fingerprint = self._payload_fingerprint(raw, meta_fp)
            entry = self.receipts.get(key)
            if entry is not None:
                if entry["fingerprint"] != fingerprint or entry["meta_fingerprint"] != meta_fp:
                    raise Conflict("Payload commit changed for the same request_id")
                self._clear_staging()
                return entry["result"]
            undo_data = {
                "session_id": data["session_id"],
                "positions": positions,
                "undo_id": data.get("undo_id"),
                "epoch": data.get("epoch"),
                "world_id": data.get("world_id"),
                "dimension": data.get("dimension"),
            }
            result = self.engine.undo(undo_data)
            self._remember_receipt(key, fingerprint, meta_fp, result)
            self._clear_staging()
            return result
