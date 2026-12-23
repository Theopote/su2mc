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
import uuid
from pathlib import Path

_MOVEFILE_REPLACE_EXISTING = 0x1
_MOVEFILE_WRITE_THROUGH = 0x8

# Live types only (C-10). Legacy dead types may still appear in old WAL files.
WAL_RECORD_TYPES = frozenset({"batch_issued", "batch_ack", "scene_job"})
DEAD_WAL_RECORD_TYPES = frozenset({"undo_applied", "checkpoint"})
SCENE_JOB_STATES = frozenset({"computing", "complete", "failed"})
CHECKPOINT_TX_INTERVAL = 1024
CHECKPOINT_WAL_BYTES = 16 * 1024 * 1024


def peek_wal_lsn(text: str):
    """Best-effort LSN extract from a corrupt JSON line (C-02 residual / J-04).

    R7-16 / R8-01: only accept a top-level `"lsn"` (object brace depth == 1).
    Real WAL lines put business fields (and nested `{` in operations/results)
    before `lsn`, so a fixed 240-char / no-brace window never matches them.
    """
    i = 0
    n = len(text)
    while i < n and text[i].isspace():
        i += 1
    if i >= n or text[i] != "{":
        return None
    depth = 0
    in_string = False
    escape = False
    while i < n:
        ch = text[i]
        if in_string:
            if escape:
                escape = False
            elif ch == "\\":
                escape = True
            elif ch == '"':
                in_string = False
            i += 1
            continue
        if ch == '"':
            if depth == 1 and text.startswith('"lsn"', i):
                j = i + 5
                while j < n and text[j].isspace():
                    j += 1
                if j >= n or text[j] != ":":
                    return None
                j += 1
                while j < n and text[j].isspace():
                    j += 1
                start = j
                while j < n and text[j].isdigit():
                    j += 1
                if j == start:
                    return None
                try:
                    return int(text[start:j])
                except ValueError:
                    return None
            in_string = True
            i += 1
            continue
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth <= 0:
                return None
        i += 1
    return None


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
    value = json.loads(Path(path).read_bytes())
    if not isinstance(value, dict):
        raise ValueError("Core state snapshot must be an object")
    if value.get("format") != 1:
        raise ValueError("Unsupported core state format")
    return value


def _promote_backup_file(source: Path, backup: Path) -> int:
    """Promote an already-fsynced primary snapshot to .bak without full-file copy when possible."""
    size = source.stat().st_size
    backup_temporary = backup.with_suffix(backup.suffix + ".tmp")
    if backup_temporary.exists():
        try:
            backup_temporary.unlink()
        except OSError:
            pass
    try:
        # Hard-link points to the immutable previous inode; the new primary replaces source via a fresh .tmp inode.
        os.link(source, backup_temporary)
    except OSError:
        with source.open("rb") as src, backup_temporary.open("wb") as dst:
            shutil.copyfileobj(src, dst)
            dst.flush()
            os.fsync(dst.fileno())
    replace_snapshot_file(backup_temporary, backup)
    _fsync_directory(backup)
    return size


# Bounded cache of last known-good primary snapshot (resolved path -> (size, sha256))
# so checkpoint promotion verifies intact bytes in C (~50ms for 100 MB) instead of full JSON parse (~4s).
_KNOWN_GOOD_PRIMARY: dict[str, tuple[int, str]] = {}
_KNOWN_GOOD_MAX_ENTRIES = 16


def _file_sha256(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def _remember_known_good_primary(path: Path, size: int, digest: str) -> None:
    key = str(path.resolve())
    _KNOWN_GOOD_PRIMARY.pop(key, None)
    _KNOWN_GOOD_PRIMARY[key] = (size, digest)
    while len(_KNOWN_GOOD_PRIMARY) > _KNOWN_GOOD_MAX_ENTRIES:
        _KNOWN_GOOD_PRIMARY.pop(next(iter(_KNOWN_GOOD_PRIMARY)))


def _primary_matches_known_good(path: Path) -> bool:
    key = str(path.resolve())
    expected = _KNOWN_GOOD_PRIMARY.get(key)
    if expected is None:
        return False
    expected_size, expected_digest = expected
    try:
        if path.stat().st_size != expected_size:
            return False
        return _file_sha256(path) == expected_digest
    except OSError:
        return False


def write_snapshot(
    path: Path,
    value: dict,
    preserve_backup: bool = False,
    *,
    tmp_tag: str | None = None,
    min_replace_lsn: int | None = None,
    known_primary_lsn: int | None = None,
) -> dict:
    """Atomically write a format-1 snapshot with optional .bak backup.

    S-2: ``tmp_tag`` makes the staging name unique so concurrent writers cannot
    clobber the same ``.tmp``. ``min_replace_lsn`` + ``known_primary_lsn`` skip
    replace when a newer checkpoint is already published (stale async writer).
    """
    path = Path(path)
    started = time.perf_counter()
    # Cheap monotonic guard before encode — avoids writing a doomed 100MB+ blob.
    if (
        min_replace_lsn is not None
        and known_primary_lsn is not None
        and int(known_primary_lsn) > int(min_replace_lsn)
    ):
        logging.warning(
            "Skipping snapshot write for %s; known primary lsn=%s > candidate lsn=%s",
            path,
            known_primary_lsn,
            min_replace_lsn,
        )
        return {
            "snapshot_bytes": 0,
            "snapshot_ms": 0.0,
            "checkpoint_encode_ms": 0.0,
            "checkpoint_write_ms": 0.0,
            "checkpoint_fsync_ms": 0.0,
            "checkpoint_replace_ms": 0.0,
            "backup_validate_ms": 0.0,
            "backup_bytes": 0,
            "backup_ms": 0.0,
            "persist_bytes": 0,
            "persist_ms": round((time.perf_counter() - started) * 1000.0, 3),
            "snapshot_skipped": True,
            "snapshot_skip_reason": "stale_lsn",
        }
    encode_started = time.perf_counter()
    path.parent.mkdir(parents=True, exist_ok=True)
    payload = json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":"))
    encoded = payload.encode("utf-8")
    payload_bytes = len(encoded)
    encoded_digest = hashlib.sha256(encoded).hexdigest()
    encode_ms = (time.perf_counter() - encode_started) * 1000.0
    stamp = tmp_tag or f"{os.getpid()}.{uuid.uuid4().hex[:10]}"
    temporary = path.with_name(f"{path.name}.{stamp}.tmp")
    write_started = time.perf_counter()
    try:
        with temporary.open("wb") as stream:
            stream.write(encoded)
            stream.flush()
            write_only_ms = (time.perf_counter() - write_started) * 1000.0
            fsync_started = time.perf_counter()
            os.fsync(stream.fileno())
            fsync_ms = (time.perf_counter() - fsync_started) * 1000.0
    except Exception:
        try:
            temporary.unlink(missing_ok=True)
        except OSError:
            pass
        raise
    write_ms = write_only_ms + fsync_ms

    backup = path.with_name(path.name + ".bak")
    backup_bytes = 0
    backup_ms = 0.0
    backup_validate_ms = 0.0
    # Only promote current primary → bak when it is known-good (not recovery).
    # C-05: verify primary integrity before promoting so a corrupt primary cannot overwrite a healthy bak.
    # Fast-path SHA-256 check avoids re-parsing 100 MB JSON while still catching any 1-bit disk corruption.
    if path.exists() and not preserve_backup:
        backup_started = time.perf_counter()
        try:
            validate_started = time.perf_counter()
            if not _primary_matches_known_good(path):
                load_snapshot(path)
            backup_validate_ms = (time.perf_counter() - validate_started) * 1000.0
        except (OSError, ValueError, TypeError, json.JSONDecodeError) as error:
            logging.warning(
                "Skipping bak promote for %s; primary failed validation: %s",
                path,
                error,
            )
            backup_validate_ms = (time.perf_counter() - backup_started) * 1000.0
        else:
            backup_bytes = _promote_backup_file(path, backup)
            backup_ms = (time.perf_counter() - backup_started) * 1000.0

    replace_started = time.perf_counter()
    replace_snapshot_file(temporary, path)
    _fsync_directory(path)
    _remember_known_good_primary(path, payload_bytes, encoded_digest)
    replace_ms = (time.perf_counter() - replace_started) * 1000.0
    elapsed_ms = (time.perf_counter() - started) * 1000.0
    return {
        "snapshot_bytes": payload_bytes,
        "snapshot_ms": round(elapsed_ms - backup_ms, 3),
        "checkpoint_encode_ms": round(encode_ms, 3),
        "checkpoint_write_ms": round(write_ms, 3),
        "checkpoint_fsync_ms": round(fsync_ms, 3),
        "checkpoint_replace_ms": round(replace_ms, 3),
        "backup_validate_ms": round(backup_validate_ms, 3),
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
    # C-10: reject dead types on write/validate before the live allow-list check.
    if kind in DEAD_WAL_RECORD_TYPES:
        raise PersistenceError(f"Dead WAL record type rejected on write: {kind}")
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
        # C-09: require session_id so replay session gates cannot be bypassed.
        if "session_id" not in record:
            raise PersistenceError("batch_ack requires session_id")
    elif kind == "scene_job":
        if not isinstance(record.get("session_id"), str) or not record["session_id"]:
            raise PersistenceError("scene_job requires session_id")
        if not isinstance(record.get("request_id"), str) or not record["request_id"]:
            raise PersistenceError("scene_job requires request_id")
        if record.get("state") not in SCENE_JOB_STATES:
            raise PersistenceError("scene_job requires state computing|complete|failed")
        if record.get("state") == "failed" and "error" in record and record["error"] is not None:
            if not isinstance(record["error"], str):
                raise PersistenceError("scene_job error must be a string")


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
        self._unreconciled_wal_offset = None
        self._cached_primary_lsn = None
        self._cached_bak_lsn = None
        self.metrics = {
            "snapshot_bytes": 0,
            "snapshot_ms": 0.0,
            "snapshot_calls": 0,
            "backup_bytes": 0,
            "backup_ms": 0.0,
            "wal_bytes": 0,
            "wal_ms": 0.0,
            "wal_calls": 0,
            "wal_scan_ms": 0.0,
            "wal_scan_calls": 0,
            "wal_scan_bytes": 0,
            "wal_encode_ms": 0.0,
            "wal_write_ms": 0.0,
            "wal_fsync_ms": 0.0,
            "checkpoint_encode_ms": 0.0,
            "checkpoint_write_ms": 0.0,
            "compact_ms": 0.0,
            "compact_bytes": 0,
            "compact_calls": 0,
        }
        self.last = {}
        self.init_error = None
        # Engine passes repair=False and maps PersistenceError into recovery_error.
        if self.wal_path and self.wal_path.exists() and repair:
            self.repair_wal_tail()

    def wal_size(self) -> int:
        if not self.wal_path or not self.wal_path.exists():
            return 0
        return self.wal_path.stat().st_size

    def _record_scan_stats(self, raw_len: int, started: float):
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        self.metrics["wal_scan_ms"] = round(self.metrics["wal_scan_ms"] + elapsed_ms, 3)
        self.metrics["wal_scan_calls"] += 1
        self.metrics["wal_scan_bytes"] += raw_len

    def _scan_records(
        self,
        raw: bytes,
        after_lsn: int = 0,
        strict: bool = True,
        allow_any_start: bool = False,
    ):
        """Parse WAL bytes. Returns (records, valid_end_offset, torn_tail).

        Torn = incomplete trailing record (no newline / truncated JSON at EOF).
        Complete line with bad checksum/fields at EOF raises when strict=True.
        """
        records = []
        offset = 0
        expected_lsn = None if allow_any_start else after_lsn + 1
        seen_lsn = {}
        length = len(raw)
        # Last non-whitespace byte index + 1; avoids per-line raw[line_end:].strip() copies.
        content_end = length
        while content_end > 0 and raw[content_end - 1] in b" \t\r\n":
            content_end -= 1
        while offset < length:
            nl = raw.find(b"\n", offset)
            if nl < 0:
                # Trailing incomplete record (no newline) — torn.
                return records, offset, True
            line_bytes = raw[offset:nl]
            line_end = nl + 1
            if not line_bytes.strip():
                offset = line_end
                continue
            at_eof = line_end >= content_end
            try:
                text = line_bytes.decode("utf-8")
                record = json.loads(text)
            except (UnicodeDecodeError, json.JSONDecodeError) as error:
                # C-02 residual: if we can peek LSN and it is checkpoint-covered, skip.
                try:
                    peek_text = line_bytes.decode("utf-8", errors="replace")
                except Exception:
                    peek_text = ""
                peeked = peek_wal_lsn(peek_text)
                if peeked is not None and peeked <= after_lsn:
                    logging.warning(
                        "Skipping checkpoint-covered corrupt WAL line at offset %s (peeked lsn %s)",
                        offset,
                        peeked,
                    )
                    offset = line_end
                    continue
                if at_eof:
                    # Complete line that fails to parse is corrupt, not torn.
                    # Incomplete UTF-8/JSON without newline already handled above;
                    # a newline-terminated garbage line at EOF is hard corruption.
                    if strict:
                        raise PersistenceError(
                            f"WAL corrupt complete record at offset {offset}: {error}"
                        ) from error
                    return records, offset, True
                if strict:
                    raise PersistenceError(
                        f"WAL mid-file corruption at offset {offset}: {error}"
                    ) from error
                return records, offset, True
            if not isinstance(record, dict) or "lsn" not in record or "type" not in record:
                if at_eof and strict:
                    raise PersistenceError(f"WAL corrupt complete record at offset {offset}")
                if at_eof:
                    return records, offset, True
                if strict:
                    raise PersistenceError(f"WAL invalid record at offset {offset}")
                return records, offset, True
            try:
                lsn = int(record["lsn"])
            except (TypeError, ValueError) as error:
                if strict:
                    raise PersistenceError(f"WAL invalid LSN at offset {offset}") from error
                return records, offset, True
            # C-02: checkpoint-covered rows are obsolete — skip without checksum/field checks.
            if lsn <= after_lsn:
                offset = line_end
                continue
            kind = record.get("type")
            # C-10: legacy dead types — skip with warning; do not accept on new appends.
            # R7-01: still advance expected_lsn / seen_lsn so live–dead–live WAL does not
            # false-gap and refuse recovery/compact.
            if kind in DEAD_WAL_RECORD_TYPES:
                logging.warning(
                    "Skipping dead WAL record type %s at lsn %s in %s",
                    kind, lsn, self.wal_path,
                )
                if lsn in seen_lsn:
                    prev = seen_lsn[lsn]
                    if business_fingerprint(prev) != business_fingerprint(record):
                        raise PersistenceError(
                            f"WAL duplicate LSN {lsn} with conflicting content"
                        )
                    offset = line_end
                    continue
                if expected_lsn is None:
                    expected_lsn = lsn
                elif strict and lsn != expected_lsn:
                    raise PersistenceError(
                        f"WAL LSN gap: expected {expected_lsn}, got {lsn} at offset {offset}"
                    )
                seen_lsn[lsn] = record
                expected_lsn = lsn + 1
                offset = line_end
                continue
            checksum = record.get("checksum")
            body = {key: value for key, value in record.items() if key != "checksum"}
            if checksum != record_checksum(body):
                if at_eof and strict:
                    raise PersistenceError(f"WAL checksum mismatch at offset {offset}")
                if at_eof:
                    return records, offset, True
                if strict:
                    raise PersistenceError(f"WAL checksum mismatch at offset {offset}")
                return records, offset, True
            try:
                _validate_record_fields(record)
            except PersistenceError:
                if at_eof and strict:
                    raise
                if at_eof:
                    return records, offset, True
                raise
            if lsn in seen_lsn:
                prev = seen_lsn[lsn]
                if business_fingerprint(prev) != business_fingerprint(record):
                    raise PersistenceError(
                        f"WAL duplicate LSN {lsn} with conflicting content"
                    )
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
        self._last_scan_max_lsn = max(seen_lsn) if seen_lsn else 0
        return records, offset, False

    def clear_append_block(self):
        """C-06 / R10-02: clear append lock only after any unreconciled WAL tail is removed.

        Always repair when an unreconciled offset is set — do not compare size to a possibly
        stale offset (e.g. after compact rewrote the file) and silently drop the latch.
        """
        if self._unreconciled_wal_offset is not None:
            self.repair_wal_tail()
            return
        self.append_blocked = False

    def repair_wal_tail(self):
        """Truncate incomplete/unreconciled trailing record; refuse mid-file corruption."""
        if not self.wal_path or not self.wal_path.exists():
            self.valid_end_offset = 0
            self.next_lsn = max(self.next_lsn, self.checkpoint_lsn + 1)
            self._unreconciled_wal_offset = None
            self.append_blocked = False
            return
        # R10-02: if a prior append failed after write and rollback truncate also failed,
        # physically truncate back to the pre-append offset before unlatching so unapplied
        # records cannot remain in the WAL and break restart replay.
        if self._unreconciled_wal_offset is not None:
            target = self._unreconciled_wal_offset
            try:
                if self.wal_path.stat().st_size > target:
                    logging.warning(
                        "Truncating unreconciled failed-append WAL tail in %s to %s bytes",
                        self.wal_path, target,
                    )
                    with self.wal_path.open("r+b") as stream:
                        stream.truncate(target)
                        stream.flush()
                        os.fsync(stream.fileno())
                    _fsync_directory(self.wal_path)
            except OSError as exc:
                raise PersistenceError(
                    f"Could not truncate unreconciled WAL tail in {self.wal_path}: {exc}"
                ) from exc
            self._unreconciled_wal_offset = None
        scan_started = time.perf_counter()
        raw = self.wal_path.read_bytes()
        self._record_scan_stats(len(raw), scan_started)
        if not raw:
            self.valid_end_offset = 0
            self.next_lsn = max(self.next_lsn, self.checkpoint_lsn + 1)
            self.append_blocked = False
            return
        # Scan with checkpoint floor so covered corrupt rows do not hard-fail (C-02).
        records, valid_end, torn = self._scan_records(
            raw, after_lsn=self.checkpoint_lsn, strict=True, allow_any_start=True
        )
        size = len(raw)
        if size > valid_end:
            if not torn:
                raise PersistenceError(
                    f"WAL length {size} exceeds valid end {valid_end} without torn tail"
                )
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
        last = max(self.checkpoint_lsn, int(getattr(self, "_last_scan_max_lsn", 0) or 0))
        if records:
            last = max(last, int(records[-1]["lsn"]))
        self.next_lsn = last + 1
        # Successful repair means length/LSN are consistent again (C-06).
        self.append_blocked = False

    def load_snapshot(self) -> dict:
        if not self.state_path:
            raise PersistenceError("No state path configured")
        value = load_snapshot(self.state_path)
        self.checkpoint_lsn = int(value.get("checkpoint_lsn", 0))
        self.next_lsn = max(self.next_lsn, self.checkpoint_lsn + 1)
        # Cache must mirror confirmed on-disk LSNs after restart.
        self._cached_primary_lsn = self.checkpoint_lsn
        bak = self.state_path.with_name(self.state_path.name + ".bak")
        if bak.exists():
            try:
                self._cached_bak_lsn = int(load_snapshot(bak).get("checkpoint_lsn", 0))
            except (OSError, ValueError, json.JSONDecodeError, TypeError):
                self._cached_bak_lsn = None
        else:
            self._cached_bak_lsn = None
        if self.wal_path and self.wal_path.exists():
            self.repair_wal_tail()
        return value

    def invalidate_lsn_cache(self):
        self._cached_primary_lsn = None
        self._cached_bak_lsn = None

    def promote_primary_to_bak(self) -> dict:
        """C-16 / PERF-02: promote validated primary → bak without a second encode.

        Use known-good SHA validation when possible (avoid re-parsing 100MB JSON).
        Always copy to a distinct inode: this path keeps primary in place, so a
        hard-link would make in-place primary corruption destroy bak too.
        """
        empty = {
            "bak_promote_ms": 0.0,
            "bak_promote_validate_ms": 0.0,
            "bak_promote_copy_ms": 0.0,
            "bak_promote_bytes": 0,
        }
        if not self.state_path or not self.state_path.exists():
            return empty
        started = time.perf_counter()
        backup = self.state_path.with_name(self.state_path.name + ".bak")
        validate_started = time.perf_counter()
        try:
            if not _primary_matches_known_good(self.state_path):
                load_snapshot(self.state_path)
                size = self.state_path.stat().st_size
                _remember_known_good_primary(self.state_path, size, _file_sha256(self.state_path))
        except (OSError, ValueError, TypeError, json.JSONDecodeError) as error:
            logging.warning(
                "Skipping bak promote for %s; primary failed validation: %s",
                self.state_path,
                error,
            )
            return empty
        validate_ms = (time.perf_counter() - validate_started) * 1000.0
        backup_temporary = backup.with_suffix(backup.suffix + ".tmp")
        if backup_temporary.exists():
            try:
                backup_temporary.unlink()
            except OSError:
                pass
        copy_started = time.perf_counter()
        with self.state_path.open("rb") as source, backup_temporary.open("wb") as target:
            shutil.copyfileobj(source, target)
            target.flush()
            os.fsync(target.fileno())
        promote_bytes = self.state_path.stat().st_size
        replace_snapshot_file(backup_temporary, backup)
        _fsync_directory(backup)
        copy_ms = (time.perf_counter() - copy_started) * 1000.0
        self._cached_bak_lsn = self._cached_primary_lsn
        return {
            "bak_promote_ms": round((time.perf_counter() - started) * 1000.0, 3),
            "bak_promote_validate_ms": round(validate_ms, 3),
            "bak_promote_copy_ms": round(copy_ms, 3),
            "bak_promote_bytes": promote_bytes,
        }

    def write_snapshot(
        self,
        value: dict,
        preserve_backup: bool = False,
        *,
        tmp_tag: str | None = None,
        min_replace_lsn: int | None = None,
    ) -> dict:
        if not self.state_path:
            return {
                "snapshot_bytes": 0,
                "snapshot_ms": 0.0,
                "checkpoint_encode_ms": 0.0,
                "checkpoint_write_ms": 0.0,
                "backup_bytes": 0,
                "backup_ms": 0.0,
                "persist_bytes": 0,
                "persist_ms": 0.0,
            }
        value = dict(value)
        value.setdefault("checkpoint_lsn", self.checkpoint_lsn)
        previous_primary = self._cached_primary_lsn
        candidate_lsn = int(value.get("checkpoint_lsn", self.checkpoint_lsn) or 0)
        try:
            stats = write_snapshot(
                self.state_path,
                value,
                preserve_backup=preserve_backup,
                tmp_tag=tmp_tag,
                min_replace_lsn=min_replace_lsn if min_replace_lsn is not None else candidate_lsn,
                known_primary_lsn=previous_primary,
            )
        except Exception:
            self.invalidate_lsn_cache()
            raise
        if stats.get("snapshot_skipped"):
            self._record_snapshot_stats(stats)
            return stats
        stamped = candidate_lsn
        self._cached_primary_lsn = stamped
        if (
            not preserve_backup
            and previous_primary is not None
            and int(stats.get("backup_bytes", 0) or 0) > 0
        ):
            # Primary→bak promotion actually ran: new bak carries the prior primary LSN.
            self._cached_bak_lsn = previous_primary
        # When bak LSN is unknown / promote skipped (C-05), leave cache unchanged.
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
        self.metrics["checkpoint_encode_ms"] = round(
            self.metrics["checkpoint_encode_ms"] + stats.get("checkpoint_encode_ms", 0.0), 3
        )
        self.metrics["checkpoint_write_ms"] = round(
            self.metrics["checkpoint_write_ms"] + stats.get("checkpoint_write_ms", 0.0), 3
        )
        self.last = dict(stats)

    def _ensure_wal_ready_for_append(self):
        """Hot path: skip full scan when size matches known valid_end_offset."""
        if not self.wal_path.exists():
            self.valid_end_offset = 0
            return
        size = self.wal_path.stat().st_size
        if size == self.valid_end_offset:
            return
        # Unexpected length: prior crash, external edit, or first append after open.
        self.repair_wal_tail()

    def append_transaction(self, record: dict) -> dict:
        """Append one JSONL WAL record. Assigns lsn if missing (after any repair)."""
        if not self.wal_path:
            raise PersistenceError("No WAL path configured")
        # D9P-02: try one repair before staying latched forever after a prior write failure.
        if self.append_blocked:
            try:
                self.repair_wal_tail()
            except PersistenceError as repair_error:
                raise PersistenceError(
                    "WAL append blocked after unverified write failure"
                ) from repair_error
            if self.append_blocked:
                raise PersistenceError("WAL append blocked after unverified write failure")
        started = time.perf_counter()
        body = dict(record)
        _validate_record_fields(body)

        self.wal_path.parent.mkdir(parents=True, exist_ok=True)
        created = not self.wal_path.exists()
        self._ensure_wal_ready_for_append()
        if created and self.wal_path.exists():
            # File may still be missing until first open; directory fsync after create below.
            pass

        # Assign LSN only after repair so next_lsn cannot be stale.
        if "lsn" in body:
            lsn = int(body["lsn"])
            if lsn != self.next_lsn:
                raise PersistenceError(f"WAL LSN gap: expected {self.next_lsn}, got {lsn}")
        else:
            lsn = self.next_lsn
            body["lsn"] = lsn

        encode_started = time.perf_counter()
        checksum_body = {key: value for key, value in body.items() if key != "checksum"}
        body["checksum"] = record_checksum(checksum_body)
        line = json.dumps(body, ensure_ascii=False, allow_nan=False, separators=(",", ":")) + "\n"
        encoded = line.encode("utf-8")
        encode_ms = (time.perf_counter() - encode_started) * 1000.0

        pre_len = self.wal_path.stat().st_size if self.wal_path.exists() else 0
        if pre_len != self.valid_end_offset and self.wal_path.exists():
            # Race: size changed after ensure; repair again.
            self.repair_wal_tail()
            pre_len = self.wal_path.stat().st_size if self.wal_path.exists() else 0
            lsn = self.next_lsn
            body["lsn"] = lsn
            checksum_body = {key: value for key, value in body.items() if key != "checksum"}
            body["checksum"] = record_checksum(checksum_body)
            line = json.dumps(body, ensure_ascii=False, allow_nan=False, separators=(",", ":")) + "\n"
            encoded = line.encode("utf-8")

        entered_write = False
        write_ms = 0.0
        fsync_ms = 0.0
        try:
            with self.wal_path.open("ab") as stream:
                entered_write = True
                write_started = time.perf_counter()
                stream.write(encoded)
                stream.flush()
                write_ms = (time.perf_counter() - write_started) * 1000.0
                fsync_started = time.perf_counter()
                os.fsync(stream.fileno())
                fsync_ms = (time.perf_counter() - fsync_started) * 1000.0
            if created:
                _fsync_directory(self.wal_path)
        except Exception:
            if entered_write or (
                self.wal_path.exists() and self.wal_path.stat().st_size > pre_len
            ):
                try:
                    with self.wal_path.open("r+b") as stream:
                        stream.truncate(pre_len)
                        stream.flush()
                        os.fsync(stream.fileno())
                    if self.wal_path.stat().st_size != pre_len:
                        self.append_blocked = True
                        self._unreconciled_wal_offset = (
                            pre_len
                            if self._unreconciled_wal_offset is None
                            else min(self._unreconciled_wal_offset, pre_len)
                        )
                except OSError:
                    self.append_blocked = True
                    self._unreconciled_wal_offset = (
                        pre_len
                        if self._unreconciled_wal_offset is None
                        else min(self._unreconciled_wal_offset, pre_len)
                    )
            raise
        self.next_lsn = lsn + 1
        self.valid_end_offset = pre_len + len(encoded)
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        self.metrics["wal_bytes"] += len(encoded)
        self.metrics["wal_ms"] = round(self.metrics["wal_ms"] + elapsed_ms, 3)
        self.metrics["wal_calls"] += 1
        self.metrics["wal_encode_ms"] = round(self.metrics["wal_encode_ms"] + encode_ms, 3)
        self.metrics["wal_write_ms"] = round(self.metrics["wal_write_ms"] + write_ms, 3)
        self.metrics["wal_fsync_ms"] = round(self.metrics["wal_fsync_ms"] + fsync_ms, 3)
        self.last = {
            "wal_bytes": len(encoded),
            "wal_ms": round(elapsed_ms, 3),
            "wal_encode_ms": round(encode_ms, 3),
            "wal_write_ms": round(write_ms, 3),
            "wal_fsync_ms": round(fsync_ms, 3),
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
        return (kind, record.get("lsn"))

    def checkpoint(
        self,
        snapshot_value: dict,
        up_to_lsn: int | None = None,
        last_applied_lsn: int | None = None,
        preserve_backup: bool = False,
        compact: bool = True,
    ) -> dict:
        """Write snapshot with checkpoint_lsn; optionally compact WAL."""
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
        stats = self.write_snapshot(value, preserve_backup=preserve_backup)
        self.checkpoint_lsn = up_to_lsn
        if compact:
            compact_stats = self.compact_wal(up_to_lsn)
            stats = {**stats, **compact_stats}
        return stats

    def compact_wal(self, up_to_lsn: int) -> dict:
        """Drop WAL records with lsn <= retain floor after a durable snapshot."""
        if not self.wal_path or not self.state_path:
            return {"compact_ms": 0.0, "compact_bytes": 0}
        # R10-02: truncate any unreconciled failed-append tail BEFORE rewrite. Otherwise
        # compact copies the ghost into the new WAL and leaves `_unreconciled_wal_offset`
        # pointing at a pre-compact byte position (stale). clear_append_block would then
        # either keep the ghost or truncate legitimate retained rows.
        if self._unreconciled_wal_offset is not None or self.append_blocked:
            self.repair_wal_tail()
        started = time.perf_counter()
        up_to_lsn = int(up_to_lsn)
        primary_lsn = self._cached_primary_lsn
        if primary_lsn is None and self.state_path.exists():
            try:
                primary_lsn = int(load_snapshot(self.state_path).get("checkpoint_lsn", 0))
                self._cached_primary_lsn = primary_lsn
            except (OSError, ValueError, json.JSONDecodeError, TypeError):
                raise PersistenceError("Cannot compact WAL without a readable primary snapshot")
        if primary_lsn is None:
            raise PersistenceError("Cannot compact WAL without a readable primary snapshot")
        primary_lsn = int(primary_lsn)
        if up_to_lsn > primary_lsn:
            raise PersistenceError(
                f"Refusing to compact WAL to {up_to_lsn} beyond durable snapshot LSN {primary_lsn}"
            )
        bak = self.state_path.with_name(self.state_path.name + ".bak")
        bak_lsn = self._cached_bak_lsn
        if bak_lsn is None:
            bak_lsn = primary_lsn
            if bak.exists():
                try:
                    bak_lsn = int(load_snapshot(bak).get("checkpoint_lsn", 0))
                    self._cached_bak_lsn = bak_lsn
                except (OSError, ValueError, json.JSONDecodeError, TypeError) as err:
                    logging.warning(
                        "Backup snapshot %s unreadable during WAL compaction (%s); using primary LSN %s",
                        bak, err, primary_lsn,
                    )
                    bak_lsn = primary_lsn
                    self._cached_bak_lsn = None
        else:
            bak_lsn = int(bak_lsn)
        retain_after = min(primary_lsn, bak_lsn, up_to_lsn)
        keep = list(self.read_transactions(after_lsn=retain_after, strict=True))
        temporary = self.wal_path.with_suffix(self.wal_path.suffix + ".tmp")
        written = 0
        with temporary.open("wb") as stream:
            for record in keep:
                line = json.dumps(record, ensure_ascii=False, allow_nan=False, separators=(",", ":")) + "\n"
                data = line.encode("utf-8")
                stream.write(data)
                written += len(data)
            stream.flush()
            os.fsync(stream.fileno())
        replace_snapshot_file(temporary, self.wal_path)
        _fsync_directory(self.wal_path)
        self.checkpoint_lsn = max(self.checkpoint_lsn, retain_after)
        self.next_lsn = max(self.next_lsn, (keep[-1]["lsn"] + 1) if keep else retain_after + 1)
        self.valid_end_offset = self.wal_path.stat().st_size if self.wal_path.exists() else 0
        compact_ms = (time.perf_counter() - started) * 1000.0
        self.metrics["compact_ms"] = round(self.metrics["compact_ms"] + compact_ms, 3)
        self.metrics["compact_bytes"] += written
        self.metrics["compact_calls"] += 1
        return {"compact_ms": round(compact_ms, 3), "compact_bytes": written}
