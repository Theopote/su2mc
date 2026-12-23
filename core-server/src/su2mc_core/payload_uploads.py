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

MAX_PAYLOAD_BYTES = 256 * 1024 * 1024
MAX_PAYLOAD_PARTS = 2048
PAYLOAD_TTL_SECONDS = 300
# Authenticated part(0) may reclaim staging abandoned by a crashed/lagged client.
# Shorter than full TTL so reconnect after cancel identity-mismatch is not stuck 5 minutes.
PAYLOAD_ABANDON_SECONDS = 45
# C-15: keep enough receipts for segmented bind/undo retries under packet loss.
MAX_COMMIT_RECEIPTS = 32

# EC-R12: machine-readable Conflict.code values for Minecraft recovery.
PAYLOAD_EXPIRED = "PAYLOAD_EXPIRED"
PAYLOAD_INCOMPLETE = "PAYLOAD_INCOMPLETE"
PAYLOAD_WRITE_FAILED = "PAYLOAD_WRITE_FAILED"
PAYLOAD_STAGING_CORRUPT = "PAYLOAD_STAGING_CORRUPT"
PAYLOAD_UPLOAD_BUSY = "PAYLOAD_UPLOAD_BUSY"
PAYLOAD_IDENTITY_CONFLICT = "PAYLOAD_IDENTITY_CONFLICT"
PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE"
PAYLOAD_SEGMENT_CHANGED = "PAYLOAD_SEGMENT_CHANGED"
PAYLOAD_COMMIT_CHANGED = "PAYLOAD_COMMIT_CHANGED"
PAYLOAD_BINDING_CHANGED = "PAYLOAD_BINDING_CHANGED"
PAYLOAD_SUPERSEDED = "PAYLOAD_SUPERSEDED"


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
        # EC-R06: truncate-after-partial-write failed — refuse further append/commit.
        self.staging_corrupt = False
        self.receipts = OrderedDict()

    def close(self):
        self._cleanup()

    def _staging(self):
        from .staging_file import StagingFile
        file = StagingFile(self.path)
        file.corrupt = self.staging_corrupt
        return file

    def _wipe_payload_file(self) -> None:
        """Empty staging bytes. Raises OSError so callers/tests can inject wipe faults."""
        self.path.write_bytes(b"")

    def _clear_staging(self):
        """EC-R14: wipe file first; on failure keep corrupt and retain identity for cancel."""
        try:
            self._wipe_payload_file()
        except OSError:
            self.staging_corrupt = True
            raise Conflict(
                "Payload staging file clear failed; cancel required before retry",
                code=PAYLOAD_STAGING_CORRUPT,
            )
        self.identity = None
        self.hashes = []
        self.total_bytes = 0
        self.staging_bind_generation = None
        self.staging_corrupt = False

    def _reset(self, identity):
        cleanup_abandoned_payloads(tempfile.gettempdir())
        try:
            self._wipe_payload_file()
        except OSError:
            self.staging_corrupt = True
            raise Conflict(
                "Payload staging file reset failed; cancel required before retry",
                code=PAYLOAD_STAGING_CORRUPT,
            )
        self.identity = identity
        self.hashes = []
        self.total_bytes = 0
        self.staging_corrupt = False
        # Capture bind generation for both bind and undo (EC-R11).
        self.staging_bind_generation = self.engine.bind_generation

    def _require_staging_writable(self):
        self._staging().require_writable(
            code=PAYLOAD_STAGING_CORRUPT,
            message="Payload staging corrupt; cancel then resend from segment zero",
        )

    def _truncate_to(self, prior: int) -> None:
        """Rollback staging file length after a failed append (WalDisk-style)."""
        self._staging().truncate_to(prior)

    def _append_encoded(self, encoded: bytes) -> None:
        """Append bytes; on failure truncate via `_truncate_to` (monkeypatch seam)."""
        staging = self._staging()
        partial = getattr(self, "_fail_mid_append_after", None)
        fail_next = getattr(self, "_fail_next_append", False)
        try:
            staging.append(
                encoded,
                write_failed_code=PAYLOAD_WRITE_FAILED,
                corrupt_code=PAYLOAD_STAGING_CORRUPT,
                fail_mid_after=partial if isinstance(partial, int) else None,
                fail_next=bool(fail_next),
                truncate_fn=self._truncate_to,
                expected_offset=self.total_bytes,
            )
        finally:
            self.staging_corrupt = staging.corrupt
            if isinstance(partial, int):
                self._fail_mid_append_after = None
            if fail_next:
                self._fail_next_append = False
    @staticmethod
    def _receipt_key(session_id, request_id, kind):
        return (session_id, request_id, kind)

    def _remember_receipt(self, key, fingerprint, meta_fingerprint, result, bind_generation):
        self.receipts[key] = {
            "fingerprint": fingerprint,
            "meta_fingerprint": meta_fingerprint,
            # D14-01: gate idempotent replay across same-session rebind.
            "bind_generation": int(bind_generation),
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
                # R8-05: height bounds change bind semantics; include for replay mismatch.
                "build_min_y": data.get("build_min_y"),
                "build_max_y": data.get("build_max_y"),
                # D14-01: optional client-supplied content_sha256 pins body across cleared-staging replay.
                "content_sha256": data.get("content_sha256"),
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
                # D14-01: optional client-supplied content_sha256 pins body across cleared-staging replay.
                "content_sha256": data.get("content_sha256"),
            },
            separators=(",", ":"),
            ensure_ascii=False,
        ).encode("utf-8")
        return hashlib.sha256(meta).hexdigest()

    @staticmethod
    def _payload_fingerprint(raw_bytes, meta_fingerprint):
        digest = hashlib.sha256()
        digest.update(raw_bytes)
        digest.update(b"\0")
        digest.update(meta_fingerprint.encode("ascii"))
        return digest.hexdigest()

    def _receipt_gates(self, key, entry):
        """D14-01: bind/undo replay must match generation and current binding session."""
        receipt_gen = entry.get("bind_generation")
        if receipt_gen is not None and int(receipt_gen) != int(self.engine.bind_generation):
            raise Conflict(
                "Payload upload superseded by a newer binding",
                code=PAYLOAD_SUPERSEDED,
            )
        binding = self.engine.binding
        if not binding or binding.get("session_id") != key[0]:
            raise Conflict(
                "Minecraft binding changed; reconnect and synchronize selection",
                code=PAYLOAD_BINDING_CHANGED,
            )

    def _replay_receipt(self, key, meta_fingerprint, content_fingerprint=None):
        entry = self.receipts.get(key)
        if entry is None:
            raise Conflict(
                "Payload upload expired; resend from segment zero",
                code=PAYLOAD_EXPIRED,
            )
        if entry.get("meta_fingerprint") != meta_fingerprint:
            raise Conflict(
                "Payload commit changed for the same request_id",
                code=PAYLOAD_COMMIT_CHANGED,
            )
        # D14-01 last mile: when staging still has bytes (or caller supplied a hash),
        # refuse silent success if content diverged under the same request_id/meta.
        if content_fingerprint is not None and entry.get("fingerprint") != content_fingerprint:
            raise Conflict(
                "Payload commit changed for the same request_id",
                code=PAYLOAD_COMMIT_CHANGED,
            )
        self._receipt_gates(key, entry)
        # Live status — never return a frozen commit-time snapshot after rebind/progress.
        return self.engine.status()

    def _staging_content_fingerprint(self, key, meta_fingerprint):
        """Best-effort content hash when staging bytes remain and do not belong to another request."""
        if self.identity is not None and self.identity != key:
            return None
        try:
            if not self.path.is_file():
                return None
            raw = self.path.read_bytes()
            if not raw:
                return None
            return self._payload_fingerprint(raw, meta_fingerprint)
        except OSError:
            return None

    def _staging_superseded(self) -> bool:
        """ED-00A: generation bump supersedes both kinds; session mismatch only for undo.

        Bind staging may intentionally use a session that is not yet the engine binding
        (segmented rebind). Undo staging must match the currently bound session.
        """
        if self.identity is None:
            return False
        generation_changed = (
            self.staging_bind_generation is not None
            and self.staging_bind_generation != self.engine.bind_generation
        )
        if generation_changed:
            return True
        session_id, _, kind = self.identity
        if kind == "bind":
            return False
        binding = self.engine.binding
        return binding is None or binding.get("session_id") != session_id

    def cancel(self, data):
        """Identity-constrained cancel — never clobber a foreign in-flight upload."""
        kind = data.get("kind")
        if kind not in ("bind", "undo"):
            raise ValueError("payload kind must be bind or undo")
        identity = (data["session_id"], data["request_id"], kind)
        if (
            not isinstance(identity[0], str)
            or not isinstance(identity[1], str)
            or not 1 <= len(identity[1]) <= 80
        ):
            raise ValueError("Invalid payload cancel identity")
        with self.lock:
            # Allow cancel of matching identity without live binding check so MC can
            # abandon after reconnect/world-exit even when bind session already moved.
            # R7-15: when identity is already gone but staging_corrupt remains, any
            # well-formed cancel is the intentional wipe-escape (paired Core + bearer
            # auth). Do not require a ghost request_id match.
            if self.identity is None and not self.staging_corrupt:
                raise Conflict("No matching payload upload in progress", code=PAYLOAD_EXPIRED)
            if self.identity is not None and identity != self.identity:
                raise Conflict("Payload cancel identity mismatch", code=PAYLOAD_IDENTITY_CONFLICT)
            try:
                self._clear_staging()
            except Conflict as exc:
                # R7-17: wipe may keep failing (disk full). Still abandon memory identity
                # so the client can remint; staging_corrupt stays latched until wipe works.
                if getattr(exc, "code", None) != PAYLOAD_STAGING_CORRUPT:
                    raise
                self.identity = None
                self.hashes = []
                self.total_bytes = 0
                self.staging_bind_generation = None
                return {"cancelled": True, "kind": kind, "staging_corrupt": True}
            return {"cancelled": True, "kind": kind}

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
            if kind == "undo":
                with self.engine.lock:
                    # D5-R12 / R9-03: matching undo_recovery may retry parts; require undo_id.
                    self.engine.check_undo_payload(identity[0], data.get("undo_id"))
            if self.identity and time.monotonic() - self.last_activity > PAYLOAD_TTL_SECONDS:
                self._clear_staging()
            if identity != self.identity:
                if index != 0:
                    raise Conflict(
                        "Payload upload restarted; resend from segment zero",
                        code=PAYLOAD_EXPIRED,
                    )
                if self.identity is not None:
                    idle = time.monotonic() - self.last_activity
                    if (
                        self._staging_superseded()
                        or self.staging_corrupt
                        or idle >= PAYLOAD_ABANDON_SECONDS
                    ):
                        self._clear_staging()
                    else:
                        raise Conflict("another upload in progress", code=PAYLOAD_UPLOAD_BUSY)
                self._reset(identity)
            self._require_staging_writable()
            self.last_activity = time.monotonic()
            encoded = text.encode("utf-8")
            fingerprint = hashlib.sha256(encoded).hexdigest()
            if index < len(self.hashes):
                if fingerprint != self.hashes[index]:
                    raise Conflict("Payload segment changed", code=PAYLOAD_SEGMENT_CHANGED)
            elif index == len(self.hashes):
                if self.total_bytes + len(encoded) > MAX_PAYLOAD_BYTES:
                    raise Conflict(
                        f"Payload upload exceeds {MAX_PAYLOAD_BYTES // 1024 // 1024} MiB",
                        code=PAYLOAD_TOO_LARGE,
                    )
                if len(self.hashes) >= MAX_PAYLOAD_PARTS:
                    raise Conflict(
                        f"Payload upload exceeds {MAX_PAYLOAD_PARTS} parts",
                        code=PAYLOAD_TOO_LARGE,
                    )
                self._append_encoded(encoded)
                self.hashes.append(fingerprint)
                self.total_bytes += len(encoded)
            else:
                raise Conflict(
                    "Payload segments must arrive in order",
                    code=PAYLOAD_INCOMPLETE,
                )
            return {"received": index, "kind": kind}

    def _assembled_unlocked(self, data, kind):
        self._require_staging_writable()
        identity = (data["session_id"], data["request_id"], kind)
        if kind == "undo":
            # D5-R12: commit/assemble must match undo_recovery identity when recovering.
            self.engine.check_undo_payload(identity[0], data.get("undo_id"))
        if self.identity is not None and time.monotonic() - self.last_activity > PAYLOAD_TTL_SECONDS:
            raise Conflict(
                "Payload upload expired; resend from segment zero",
                code=PAYLOAD_EXPIRED,
            )
        if (
            identity != self.identity
            or type(data.get("parts")) is not int
            or data["parts"] != len(self.hashes)
            or not self.hashes
        ):
            raise Conflict("Payload upload incomplete", code=PAYLOAD_INCOMPLETE)
        # R7-06: undo staging captured under an older bind must not apply after rebind.
        if (
            kind in ("bind", "undo")
            and self.staging_bind_generation is not None
            and self.staging_bind_generation != self.engine.bind_generation
        ):
            raise Conflict(
                "Payload upload superseded by a newer binding",
                code=PAYLOAD_SUPERSEDED,
            )
        # D14-03: refuse assemble when staging was truncated/isolated under us.
        try:
            size = self.path.stat().st_size
        except OSError as exc:
            self.staging_corrupt = True
            raise Conflict(
                "Payload staging unreadable; cancel then resend from segment zero",
                code=PAYLOAD_STAGING_CORRUPT,
            ) from exc
        if size != self.total_bytes:
            self.staging_corrupt = True
            raise Conflict(
                "Payload staging file size mismatch; cancel then resend from segment zero",
                code=PAYLOAD_STAGING_CORRUPT,
            )
        raw = self.path.read_bytes()
        expected_sha = data.get("content_sha256")
        if expected_sha is not None:
            actual_sha = hashlib.sha256(raw).hexdigest()
            if not isinstance(expected_sha, str) or actual_sha != expected_sha.lower():
                raise Conflict(
                    "Assembled payload content_sha256 does not match commit metadata",
                    code=PAYLOAD_COMMIT_CHANGED,
                )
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
                # EC-R14: clear-after-commit failure leaves staging_corrupt; replay receipt.
                # R7-13: only replay when a receipt exists — never convert a first-time
                # INCOMPLETE into PAYLOAD_EXPIRED via empty `_replay_receipt`.
                code = getattr(exc, "code", None)
                message = str(exc).lower()
                if key in self.receipts and (
                    code in (PAYLOAD_INCOMPLETE, PAYLOAD_EXPIRED, PAYLOAD_STAGING_CORRUPT)
                    or "incomplete" in message
                    or "expired" in message
                ):
                    return self._replay_receipt(
                        key, meta_fp, self._staging_content_fingerprint(key, meta_fp)
                    )
                raise
            if not isinstance(owned, list):
                raise ValueError("Assembled bind payload must be a JSON array of owned entries")
            fingerprint = self._payload_fingerprint(raw, meta_fp)
            entry = self.receipts.get(key)
            if entry is not None:
                if entry["fingerprint"] != fingerprint or entry["meta_fingerprint"] != meta_fp:
                    raise Conflict(
                        "Payload commit changed for the same request_id",
                        code=PAYLOAD_COMMIT_CHANGED,
                    )
                self._receipt_gates(key, entry)
                try:
                    self._clear_staging()
                except Conflict:
                    # Receipt already remembered — clear failure must not undo success.
                    pass
                return self.engine.status()
            expected = self.staging_bind_generation
            bind_data = {
                "session_id": data["session_id"],
                "world_id": data["world_id"],
                "dimension": data["dimension"],
                "anchor": data["anchor"],
                "owned": owned,
            }
            if "build_min_y" in data:
                bind_data["build_min_y"] = data["build_min_y"]
            if "build_max_y" in data:
                bind_data["build_max_y"] = data["build_max_y"]
            result = self.engine.bind(bind_data, expected_generation=expected)
            recorded_gen = result.get("bind_generation", self.engine.bind_generation) if isinstance(result, dict) else self.engine.bind_generation
            self._remember_receipt(
                key, fingerprint, meta_fp, result, recorded_gen
            )
            try:
                self._clear_staging()
            except Conflict:
                pass
            return result

    def commit_undo(self, data):
        key = self._receipt_key(data["session_id"], data["request_id"], "undo")
        meta_fp = self._undo_meta_fingerprint(data)
        with self.lock:
            try:
                positions, raw = self._assembled_unlocked(data, "undo")
            except Conflict as exc:
                # R7-13: replay only with a remembered receipt (same as commit_bind).
                # D14-01: binding/session check can fire before INCOMPLETE when staging
                # was cleared — still allow gated receipt replay (rejects wrong gen/session).
                code = getattr(exc, "code", None)
                message = str(exc).lower()
                if key in self.receipts and (
                    code in (
                        PAYLOAD_INCOMPLETE,
                        PAYLOAD_EXPIRED,
                        PAYLOAD_STAGING_CORRUPT,
                        PAYLOAD_BINDING_CHANGED,
                    )
                    or "incomplete" in message
                    or "expired" in message
                    or "binding changed" in message
                ):
                    return self._replay_receipt(
                        key, meta_fp, self._staging_content_fingerprint(key, meta_fp)
                    )
                raise
            if not isinstance(positions, list):
                raise ValueError("Assembled undo payload must be a JSON array of positions")
            fingerprint = self._payload_fingerprint(raw, meta_fp)
            entry = self.receipts.get(key)
            if entry is not None:
                if entry["fingerprint"] != fingerprint or entry["meta_fingerprint"] != meta_fp:
                    raise Conflict(
                        "Payload commit changed for the same request_id",
                        code=PAYLOAD_COMMIT_CHANGED,
                    )
                self._receipt_gates(key, entry)
                try:
                    self._clear_staging()
                except Conflict:
                    pass
                return self.engine.status()
            expected = self.staging_bind_generation
            undo_data = {
                "session_id": data["session_id"],
                "positions": positions,
                "undo_id": data.get("undo_id"),
                "epoch": data.get("epoch"),
                "world_id": data.get("world_id"),
                "dimension": data.get("dimension"),
            }
            result = self.engine.undo(undo_data, expected_generation=expected)
            recorded_gen = result.get("bind_generation", self.engine.bind_generation) if isinstance(result, dict) else self.engine.bind_generation
            self._remember_receipt(
                key, fingerprint, meta_fp, result, recorded_gen
            )
            try:
                self._clear_staging()
            except Conflict:
                pass
            return result
