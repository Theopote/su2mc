"""Snapshot and WAL persistence helpers for the Core engine.

Business rules (ownership, scene, queue) stay in Engine. This module only
handles durable file I/O: atomic snapshots, backups, and append-only WAL.
"""

from __future__ import annotations

import hashlib
import json
import logging
import os
import shutil
import time
from pathlib import Path

_MOVEFILE_REPLACE_EXISTING = 0x1
_MOVEFILE_WRITE_THROUGH = 0x8

WAL_RECORD_TYPES = frozenset({"batch_issued", "batch_ack", "undo_applied", "checkpoint"})
CHECKPOINT_TX_INTERVAL = 128
CHECKPOINT_WAL_BYTES = 16 * 1024 * 1024


class PersistenceError(OSError):
    pass


def replace_snapshot_file(source, destination):
    if os.name != "nt":
        os.replace(source, destination)
        return
    import ctypes

    move_file = ctypes.WinDLL("kernel32", use_last_error=True).MoveFileExW
    move_file.argtypes = (ctypes.c_wchar_p, ctypes.c_wchar_p, ctypes.c_uint32)
    move_file.restype = ctypes.c_int
    flags = _MOVEFILE_REPLACE_EXISTING | _MOVEFILE_WRITE_THROUGH
    if not move_file(str(source), str(destination), flags):
        error = ctypes.get_last_error()
        raise OSError(error, os.strerror(error), str(destination))


def _fsync_directory(path: Path):
    if os.name == "nt":
        return
    directory = os.open(Path(path).parent, os.O_RDONLY)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


def load_snapshot(path: Path) -> dict:
    value = json.loads(Path(path).read_text("utf-8"))
    if not isinstance(value, dict):
        raise ValueError("Core state snapshot must be an object")
    if value.get("format") != 1:
        raise ValueError("Unsupported core state format")
    return value


def write_snapshot(path: Path, value: dict) -> dict:
    """Atomically write a format-1 snapshot with .bak backup."""
    path = Path(path)
    started = time.perf_counter()
    path.parent.mkdir(parents=True, exist_ok=True)
    payload = json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":"))
    payload_bytes = len(payload.encode("utf-8"))
    temporary = path.with_suffix(path.suffix + ".tmp")
    with temporary.open("w", encoding="utf-8") as stream:
        stream.write(payload)
        stream.flush()
        os.fsync(stream.fileno())

    backup = path.with_name(path.name + ".bak")
    backup_bytes = 0
    backup_ms = 0.0
    if path.exists():
        backup_started = time.perf_counter()
        backup_temporary = backup.with_suffix(backup.suffix + ".tmp")
        with path.open("rb") as source, backup_temporary.open("wb") as target:
            shutil.copyfileobj(source, target)
            target.flush()
            os.fsync(target.fileno())
        backup_bytes = path.stat().st_size
        replace_snapshot_file(backup_temporary, backup)
        backup_ms = (time.perf_counter() - backup_started) * 1000.0

    replace_snapshot_file(temporary, path)
    _fsync_directory(path)
    elapsed_ms = (time.perf_counter() - started) * 1000.0
    return {
        "snapshot_bytes": payload_bytes,
        "snapshot_ms": round(elapsed_ms - backup_ms, 3),
        "backup_bytes": backup_bytes,
        "backup_ms": round(backup_ms, 3),
        "persist_bytes": payload_bytes + backup_bytes,
        "persist_ms": round(elapsed_ms, 3),
    }


def record_checksum(body: dict) -> str:
    encoded = json.dumps(body, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def business_fingerprint(record: dict) -> str:
    """Stable fingerprint of business payload (excludes lsn/checksum)."""
    body = {
        key: value
        for key, value in record.items()
        if key not in ("lsn", "checksum")
    }
    return record_checksum(body)


def _validate_record_fields(record: dict):
    kind = record.get("type")
    if kind not in WAL_RECORD_TYPES:
        raise PersistenceError(f"Unsupported WAL record type: {kind}")
    if kind == "batch_issued":
        if not isinstance(record.get("batch_id"), str) or not record["batch_id"]:
            raise PersistenceError("batch_issued requires batch_id")
        if not isinstance(record.get("operations"), list):
            raise PersistenceError("batch_issued requires operations list")
        if "session_id" not in record or "revision" not in record:
            raise PersistenceError("batch_issued requires session_id and revision")
    elif kind == "batch_ack":
        if not isinstance(record.get("batch_id"), str) or not record["batch_id"]:
            raise PersistenceError("batch_ack requires batch_id")
        if not isinstance(record.get("results"), list):
            raise PersistenceError("batch_ack requires results list")
    elif kind == "undo_applied":
        if not isinstance(record.get("undo_id"), str) or not record["undo_id"]:
            raise PersistenceError("undo_applied requires undo_id")


class Persistence:
    """Snapshot + WAL store next to a core-state.json path."""

    def __init__(self, state_path: Path | None, repair: bool = True):
        self.state_path = Path(state_path) if state_path else None
        self.wal_path = (
            self.state_path.with_name("core-runtime.wal") if self.state_path else None
        )
        self.checkpoint_lsn = 0
        self.next_lsn = 1
        self.valid_end_offset = 0
        self.append_blocked = False
        self.metrics = {
            "snapshot_bytes": 0,
            "snapshot_ms": 0.0,
            "snapshot_calls": 0,
            "backup_bytes": 0,
            "backup_ms": 0.0,
            "wal_bytes": 0,
            "wal_ms": 0.0,
            "wal_calls": 0,
        }
        self.last = {}
        if self.wal_path and self.wal_path.exists() and repair:
            self.repair_wal_tail()

    def wal_size(self) -> int:
        if not self.wal_path or not self.wal_path.exists():
            return 0
        return self.wal_path.stat().st_size

    def _scan_records(
        self,
        raw: bytes,
        after_lsn: int = 0,
        strict: bool = True,
        allow_any_start: bool = False,
    ):
        """Parse WAL bytes. Returns (records, valid_end_offset, torn_tail).

        Mid-file corruption raises PersistenceError when strict=True.
        After compaction the first retained LSN may be > 1; use allow_any_start
        for full-file repair scans. Replay/read uses after_lsn continuity.
        """
        records = []
        offset = 0
        expected_lsn = None if allow_any_start else after_lsn + 1
        seen_lsn = {}
        length = len(raw)
        while offset < length:
            nl = raw.find(b"\n", offset)
            if nl < 0:
                # Trailing incomplete record (no newline).
                return records, offset, True
            line_bytes = raw[offset:nl]
            line_end = nl + 1
            if not line_bytes.strip():
                offset = line_end
                continue
            try:
                text = line_bytes.decode("utf-8")
                record = json.loads(text)
            except (UnicodeDecodeError, json.JSONDecodeError) as error:
                # If nothing follows this bad line, treat as torn/corrupt tail.
                if line_end >= length or not raw[line_end:].strip():
                    return records, offset, True
                if strict:
                    raise PersistenceError(
                        f"WAL mid-file corruption at offset {offset}: {error}"
                    ) from error
                return records, offset, True
            if not isinstance(record, dict) or "lsn" not in record or "type" not in record:
                if line_end >= length or not raw[line_end:].strip():
                    return records, offset, True
                if strict:
                    raise PersistenceError(f"WAL invalid record at offset {offset}")
                return records, offset, True
            checksum = record.get("checksum")
            body = {key: value for key, value in record.items() if key != "checksum"}
            if checksum != record_checksum(body):
                if line_end >= length or not raw[line_end:].strip():
                    return records, offset, True
                if strict:
                    raise PersistenceError(f"WAL checksum mismatch at offset {offset}")
                return records, offset, True
            try:
                _validate_record_fields(record)
            except PersistenceError:
                if line_end >= length or not raw[line_end:].strip():
                    return records, offset, True
                raise
            lsn = int(record["lsn"])
            if lsn <= after_lsn:
                offset = line_end
                continue
            if lsn in seen_lsn:
                prev = seen_lsn[lsn]
                if business_fingerprint(prev) != business_fingerprint(record):
                    raise PersistenceError(
                        f"WAL duplicate LSN {lsn} with conflicting content"
                    )
                # Identical duplicate — skip but advance offset.
                offset = line_end
                continue
            if expected_lsn is None:
                expected_lsn = lsn
            elif strict and lsn != expected_lsn:
                raise PersistenceError(
                    f"WAL LSN gap: expected {expected_lsn}, got {lsn} at offset {offset}"
                )
            seen_lsn[lsn] = record
            records.append(record)
            expected_lsn = lsn + 1
            offset = line_end
        return records, offset, False

    def repair_wal_tail(self):
        """Truncate incomplete trailing record; refuse mid-file corruption."""
        if not self.wal_path or not self.wal_path.exists():
            self.valid_end_offset = 0
            self.next_lsn = max(self.next_lsn, self.checkpoint_lsn + 1)
            return
        raw = self.wal_path.read_bytes()
        if not raw:
            self.valid_end_offset = 0
            self.next_lsn = max(self.next_lsn, self.checkpoint_lsn + 1)
            return
        # Full-file repair: first retained LSN may be >1 after compaction.
        records, valid_end, torn = self._scan_records(
            raw, after_lsn=0, strict=True, allow_any_start=True
        )
        size = len(raw)
        if size > valid_end:
            logging.warning(
                "Truncating torn WAL tail in %s from %s to %s bytes",
                self.wal_path, size, valid_end,
            )
            with self.wal_path.open("r+b") as stream:
                stream.truncate(valid_end)
                stream.flush()
                os.fsync(stream.fileno())
            _fsync_directory(self.wal_path)
        self.valid_end_offset = valid_end
        last = self.checkpoint_lsn
        if records:
            last = max(last, int(records[-1]["lsn"]))
        self.next_lsn = last + 1

    def load_snapshot(self) -> dict:
        if not self.state_path:
            raise PersistenceError("No state path configured")
        value = load_snapshot(self.state_path)
        self.checkpoint_lsn = int(value.get("checkpoint_lsn", 0))
        self.next_lsn = max(self.next_lsn, self.checkpoint_lsn + 1)
        if self.wal_path and self.wal_path.exists():
            self.repair_wal_tail()
        return value

    def write_snapshot(self, value: dict) -> dict:
        if not self.state_path:
            return {
                "snapshot_bytes": 0,
                "snapshot_ms": 0.0,
                "backup_bytes": 0,
                "backup_ms": 0.0,
                "persist_bytes": 0,
                "persist_ms": 0.0,
            }
        value = dict(value)
        value.setdefault("checkpoint_lsn", self.checkpoint_lsn)
        stats = write_snapshot(self.state_path, value)
        self._record_snapshot_stats(stats)
        return stats

    def _record_snapshot_stats(self, stats: dict):
        self.metrics["snapshot_bytes"] += stats.get("snapshot_bytes", 0)
        self.metrics["snapshot_ms"] = round(
            self.metrics["snapshot_ms"] + stats.get("snapshot_ms", 0.0), 3
        )
        self.metrics["snapshot_calls"] += 1
        self.metrics["backup_bytes"] += stats.get("backup_bytes", 0)
        self.metrics["backup_ms"] = round(
            self.metrics["backup_ms"] + stats.get("backup_ms", 0.0), 3
        )
        self.last = dict(stats)

    def append_transaction(self, record: dict) -> dict:
        """Append one JSONL WAL record. Assigns lsn if missing."""
        if not self.wal_path:
            raise PersistenceError("No WAL path configured")
        if self.append_blocked:
            raise PersistenceError("WAL append blocked after unverified write failure")
        started = time.perf_counter()
        body = dict(record)
        _validate_record_fields(body)
        if "lsn" in body:
            lsn = int(body["lsn"])
            if lsn != self.next_lsn:
                raise PersistenceError(f"WAL LSN gap: expected {self.next_lsn}, got {lsn}")
        else:
            lsn = self.next_lsn
            body["lsn"] = lsn
        checksum_body = {key: value for key, value in body.items() if key != "checksum"}
        body["checksum"] = record_checksum(checksum_body)
        line = json.dumps(body, ensure_ascii=False, allow_nan=False, separators=(",", ":")) + "\n"
        encoded = line.encode("utf-8")

        created = not self.wal_path.exists()
        self.wal_path.parent.mkdir(parents=True, exist_ok=True)
        if created:
            _fsync_directory(self.wal_path)
        # Ensure torn tail is repaired before append.
        if self.wal_path.exists():
            self.repair_wal_tail()
        pre_len = self.wal_path.stat().st_size if self.wal_path.exists() else 0
        wrote = False
        try:
            with self.wal_path.open("ab") as stream:
                stream.write(encoded)
                wrote = True
                stream.flush()
                os.fsync(stream.fileno())
        except Exception:
            if wrote:
                try:
                    with self.wal_path.open("r+b") as stream:
                        stream.truncate(pre_len)
                        stream.flush()
                        try:
                            os.fsync(stream.fileno())
                        except OSError:
                            pass
                    if self.wal_path.stat().st_size != pre_len:
                        self.append_blocked = True
                except OSError:
                    self.append_blocked = True
            raise
        self.next_lsn = lsn + 1
        self.valid_end_offset = pre_len + len(encoded)
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        self.metrics["wal_bytes"] += len(encoded)
        self.metrics["wal_ms"] = round(self.metrics["wal_ms"] + elapsed_ms, 3)
        self.metrics["wal_calls"] += 1
        self.last = {
            "wal_bytes": len(encoded),
            "wal_ms": round(elapsed_ms, 3),
            "lsn": lsn,
            "persist_bytes": len(encoded),
            "persist_ms": round(elapsed_ms, 3),
        }
        return body

    def read_transactions(self, after_lsn: int = 0, strict: bool = True):
        """Yield valid WAL records with lsn > after_lsn."""
        if not self.wal_path or not self.wal_path.exists():
            return
        raw = self.wal_path.read_bytes()
        if not raw:
            return
        records, valid_end, torn = self._scan_records(raw, after_lsn=after_lsn, strict=strict)
        if torn and valid_end < len(raw):
            logging.warning("Ignoring torn WAL tail in %s", self.wal_path)
        for record in records:
            yield record

    def replay_transactions(self, after_lsn: int, handler, seen=None):
        """Replay records after after_lsn. handler(record) -> None."""
        seen = seen if seen is not None else {}
        applied = []
        for record in self.read_transactions(after_lsn=after_lsn, strict=True):
            key = self._idempotency_key(record)
            fingerprint = business_fingerprint(record)
            if key in seen:
                if seen[key] != fingerprint:
                    raise PersistenceError(
                        f"WAL idempotent key {key} reused with different content"
                    )
                continue
            handler(record)
            seen[key] = fingerprint
            applied.append(record)
        return applied

    @staticmethod
    def _idempotency_key(record: dict):
        kind = record.get("type")
        if kind in ("batch_issued", "batch_ack") and record.get("batch_id"):
            return (kind, record["batch_id"])
        if kind == "undo_applied" and record.get("undo_id"):
            return (kind, record["undo_id"])
        return (kind, record.get("lsn"))

    def checkpoint(
        self,
        snapshot_value: dict,
        up_to_lsn: int | None = None,
        last_applied_lsn: int | None = None,
    ) -> dict:
        """Write snapshot with checkpoint_lsn, then compact WAL through that LSN."""
        if up_to_lsn is None:
            up_to_lsn = self.next_lsn - 1
        up_to_lsn = int(up_to_lsn)
        if last_applied_lsn is None:
            last_applied_lsn = up_to_lsn
        last_applied_lsn = int(last_applied_lsn)
        if up_to_lsn < self.checkpoint_lsn:
            raise PersistenceError(
                f"Checkpoint LSN {up_to_lsn} is before current checkpoint {self.checkpoint_lsn}"
            )
        if up_to_lsn > last_applied_lsn:
            raise PersistenceError(
                f"Checkpoint LSN {up_to_lsn} exceeds last applied LSN {last_applied_lsn}"
            )
        value = dict(snapshot_value)
        value["checkpoint_lsn"] = up_to_lsn
        stats = self.write_snapshot(value)
        self.checkpoint_lsn = up_to_lsn
        self.compact_wal(up_to_lsn)
        return stats

    def compact_wal(self, up_to_lsn: int):
        """Drop WAL records with lsn <= retain floor after a durable snapshot."""
        if not self.wal_path or not self.state_path:
            return
        up_to_lsn = int(up_to_lsn)
        primary_lsn = 0
        if self.state_path.exists():
            try:
                primary_lsn = int(load_snapshot(self.state_path).get("checkpoint_lsn", 0))
            except (OSError, ValueError, json.JSONDecodeError, TypeError):
                raise PersistenceError("Cannot compact WAL without a readable primary snapshot")
        if up_to_lsn > primary_lsn:
            raise PersistenceError(
                f"Refusing to compact WAL to {up_to_lsn} beyond durable snapshot LSN {primary_lsn}"
            )
        bak = self.state_path.with_name(self.state_path.name + ".bak")
        bak_lsn = primary_lsn
        if bak.exists():
            try:
                bak_lsn = int(load_snapshot(bak).get("checkpoint_lsn", 0))
            except (OSError, ValueError, json.JSONDecodeError, TypeError):
                bak_lsn = 0
        retain_after = min(primary_lsn, bak_lsn, up_to_lsn)
        keep = list(self.read_transactions(after_lsn=retain_after, strict=True))
        temporary = self.wal_path.with_suffix(self.wal_path.suffix + ".tmp")
        with temporary.open("wb") as stream:
            for record in keep:
                line = json.dumps(record, ensure_ascii=False, allow_nan=False, separators=(",", ":")) + "\n"
                stream.write(line.encode("utf-8"))
            stream.flush()
            os.fsync(stream.fileno())
        replace_snapshot_file(temporary, self.wal_path)
        _fsync_directory(self.wal_path)
        self.checkpoint_lsn = max(self.checkpoint_lsn, retain_after)
        self.next_lsn = max(self.next_lsn, (keep[-1]["lsn"] + 1) if keep else retain_after + 1)
        self.valid_end_offset = self.wal_path.stat().st_size if self.wal_path.exists() else 0
