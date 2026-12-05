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
    directory = os.open(path.parent, os.O_RDONLY)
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
    """Atomically write a format-1 snapshot with .bak backup.

    Returns timing/byte metrics for the caller to merge into Engine metrics.
    """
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
            backup_bytes = target.tell() if hasattr(target, "tell") else path.stat().st_size
        # Prefer measured size from primary when tell is unreliable after copy.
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


class Persistence:
    """Snapshot + WAL store next to a core-state.json path."""

    def __init__(self, state_path: Path | None):
        self.state_path = Path(state_path) if state_path else None
        self.wal_path = (
            self.state_path.with_name("core-runtime.wal") if self.state_path else None
        )
        self.checkpoint_lsn = 0
        self.next_lsn = 1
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
        if self.wal_path and self.wal_path.exists():
            self._scan_wal_lsn()

    def _scan_wal_lsn(self):
        last = self.checkpoint_lsn
        for record in self.read_transactions(after_lsn=0, include_corrupt_stop=True):
            last = max(last, int(record.get("lsn", 0)))
        self.next_lsn = last + 1

    def load_snapshot(self) -> dict:
        if not self.state_path:
            raise PersistenceError("No state path configured")
        value = load_snapshot(self.state_path)
        self.checkpoint_lsn = int(value.get("checkpoint_lsn", 0))
        self.next_lsn = max(self.next_lsn, self.checkpoint_lsn + 1)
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
        started = time.perf_counter()
        body = dict(record)
        record_type = body.get("type")
        if record_type not in WAL_RECORD_TYPES:
            raise ValueError(f"Unsupported WAL record type: {record_type}")
        if "lsn" in body:
            lsn = int(body["lsn"])
            if lsn < self.next_lsn:
                raise PersistenceError(f"WAL LSN {lsn} is not after {self.next_lsn - 1}")
            if lsn != self.next_lsn:
                raise PersistenceError(f"WAL LSN gap: expected {self.next_lsn}, got {lsn}")
        else:
            lsn = self.next_lsn
            body["lsn"] = lsn
        checksum_body = {key: value for key, value in body.items() if key != "checksum"}
        body["checksum"] = record_checksum(checksum_body)
        line = json.dumps(body, ensure_ascii=False, allow_nan=False, separators=(",", ":")) + "\n"
        encoded = line.encode("utf-8")
        self.wal_path.parent.mkdir(parents=True, exist_ok=True)
        with self.wal_path.open("ab") as stream:
            stream.write(encoded)
            stream.flush()
            os.fsync(stream.fileno())
        self.next_lsn = lsn + 1
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        self.metrics["wal_bytes"] += len(encoded)
        self.metrics["wal_ms"] = round(self.metrics["wal_ms"] + elapsed_ms, 3)
        self.metrics["wal_calls"] += 1
        self.last = {"wal_bytes": len(encoded), "wal_ms": round(elapsed_ms, 3), "lsn": lsn}
        return body

    def read_transactions(self, after_lsn: int = 0, include_corrupt_stop: bool = True):
        """Yield valid WAL records with lsn > after_lsn. Stops at torn/corrupt tail."""
        if not self.wal_path or not self.wal_path.exists():
            return
        with self.wal_path.open("rb") as stream:
            raw = stream.read()
        if not raw:
            return
        text = raw.decode("utf-8", errors="replace")
        lines = text.split("\n")
        # If file does not end with newline, last fragment is a torn write.
        if not text.endswith("\n"):
            lines = lines[:-1]
            logging.warning("Ignoring torn WAL tail in %s", self.wal_path)
        for line in lines:
            if not line.strip():
                continue
            try:
                record = json.loads(line)
            except json.JSONDecodeError:
                logging.warning("Stopping WAL replay at corrupt line in %s", self.wal_path)
                if include_corrupt_stop:
                    return
                raise
            if not isinstance(record, dict) or "lsn" not in record or "type" not in record:
                logging.warning("Stopping WAL replay at invalid record in %s", self.wal_path)
                return
            checksum = record.get("checksum")
            body = {key: value for key, value in record.items() if key != "checksum"}
            if checksum != record_checksum(body):
                logging.warning("Stopping WAL replay at checksum mismatch in %s", self.wal_path)
                return
            if int(record["lsn"]) <= after_lsn:
                continue
            yield record

    def replay_transactions(self, after_lsn: int, handler, seen=None):
        """Replay records after after_lsn. handler(record) -> None.

        Duplicate detection uses (type, batch_id|undo_id|lsn) when present.
        """
        seen = seen if seen is not None else set()
        applied = []
        for record in self.read_transactions(after_lsn=after_lsn):
            key = self._idempotency_key(record)
            if key in seen:
                continue
            handler(record)
            seen.add(key)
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

    def checkpoint(self, snapshot_value: dict, up_to_lsn: int | None = None) -> dict:
        """Write snapshot with checkpoint_lsn, then compact WAL through that LSN.

        If snapshot write fails, WAL is left untouched.
        """
        if up_to_lsn is None:
            up_to_lsn = self.next_lsn - 1
        up_to_lsn = max(0, int(up_to_lsn))
        value = dict(snapshot_value)
        value["checkpoint_lsn"] = up_to_lsn
        stats = self.write_snapshot(value)
        self.checkpoint_lsn = up_to_lsn
        self.compact_wal(up_to_lsn)
        return stats

    def compact_wal(self, up_to_lsn: int):
        """Drop WAL records with lsn <= up_to_lsn after a durable snapshot.

        Refuses to compact past the LSN stored in the primary snapshot, and
        never deletes a range still required by the .bak checkpoint_lsn when
        present.
        """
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
        retain_after = min(primary_lsn, bak_lsn)
        keep = list(self.read_transactions(after_lsn=retain_after))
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
