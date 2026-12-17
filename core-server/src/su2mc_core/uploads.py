"""Ordered retryable scene uploads, staged on disk and computed off the HTTP thread."""
import hashlib
import logging
import os
import re
import time
import json
import sqlite3
import tempfile
import shutil
import weakref
import threading
from collections.abc import Mapping
from io import StringIO
from pathlib import Path
from .engine import Conflict, RECOVERY_REQUIRED
from .lifecycle import process_alive
from .staging_file import StagingFile, STAGING_CORRUPT, STAGING_WRITE_FAILED

MAX_UPLOAD_BYTES = 64 * 1024 * 1024
MAX_UPLOAD_PARTS = 1024
UPLOAD_TTL_SECONDS = 300
# Hung-but-alive voxelize watchdog (dead threads are reaped immediately).
# Large scenes can take several minutes; override with SU2MC_COMPUTE_TIMEOUT_SEC.
def _compute_stale_seconds():
    raw = os.environ.get("SU2MC_COMPUTE_TIMEOUT_SEC", "900")
    try:
        return max(60, int(raw))
    except (TypeError, ValueError):
        return 900


COMPUTE_STALE_SECONDS = _compute_stale_seconds()
SCENE_STAGING_CORRUPT = "SCENE_STAGING_CORRUPT"
SCENE_WRITE_FAILED = "SCENE_WRITE_FAILED"
SCENE_BUSY = "SCENE_BUSY"
# R7-03: machine-readable codes for restart-from-zero Conflicts (no blanket-clear).
SCENE_UPLOAD_RESTARTED = "SCENE_UPLOAD_RESTARTED"
SCENE_SEGMENT_OUT_OF_ORDER = "SCENE_SEGMENT_OUT_OF_ORDER"
SCENE_UPLOAD_EXPIRED = "SCENE_UPLOAD_EXPIRED"
SCENE_UPLOAD_INCOMPLETE = "SCENE_UPLOAD_INCOMPLETE"


_JSON_STRUCT_RE = re.compile(r'["\\{}\[\]]')
_JSON_STR_RE = re.compile(r'["\\]')


def _check_cancel(cancel):
    if cancel is not None and cancel.is_set():
        raise ValueError("Voxel computation cancelled")


class StreamJsonReader:
    def __init__(self, stream, cancel=None):
        self.stream = stream
        self.buffer = ""
        self.offset = 0
        self.cancel = cancel

    def _fill(self):
        if self.offset < len(self.buffer):
            return True
        _check_cancel(self.cancel)
        self.buffer = self.stream.read(65536)
        self.offset = 0
        return bool(self.buffer)

    def peek(self):
        return self.buffer[self.offset] if self._fill() else ""

    def take(self):
        value = self.peek()
        if value:
            self.offset += 1
        return value

    def whitespace(self):
        while self.peek() and self.peek().isspace():
            self.take()

    def expect(self, expected):
        self.whitespace()
        if self.take() != expected:
            raise ValueError(f"Expected {expected!r} in scene JSON")

    def value(self):
        self.whitespace()
        first = self.peek()
        if not first:
            raise ValueError("Incomplete scene JSON")
        if first in ("{", "["):
            opener = self.take()
            depth = 1
            pieces = StringIO()
            pieces.write(opener)
            quoted = False
            escaped = False
            while depth:
                if not self._fill():
                    raise ValueError("Incomplete scene JSON")
                buf = self.buffer
                pos = self.offset
                pattern = _JSON_STR_RE if quoted else _JSON_STRUCT_RE
                match = pattern.search(buf, pos)
                if match is None:
                    pieces.write(buf[pos:])
                    self.offset = len(buf)
                    if quoted:
                        escaped = False
                    continue
                idx = match.start()
                char = buf[idx]
                pieces.write(buf[pos:idx + 1])
                self.offset = idx + 1
                if quoted:
                    if idx > pos:
                        escaped = False
                    if escaped:
                        escaped = False
                    elif char == "\\":
                        escaped = True
                    elif char == '"':
                        quoted = False
                elif char == '"':
                    quoted = True
                elif char in ("{", "["):
                    depth += 1
                elif char in ("}", "]"):
                    depth -= 1
            return json.loads(pieces.getvalue())
        if first == '"':
            pieces = StringIO()
            pieces.write(self.take())
            escaped = False
            while True:
                if not self._fill():
                    raise ValueError("Incomplete JSON string")
                buf = self.buffer
                pos = self.offset
                match = _JSON_STR_RE.search(buf, pos)
                if match is None:
                    pieces.write(buf[pos:])
                    self.offset = len(buf)
                    escaped = False
                    continue
                idx = match.start()
                char = buf[idx]
                pieces.write(buf[pos:idx + 1])
                self.offset = idx + 1
                if idx > pos:
                    escaped = False
                if escaped:
                    escaped = False
                elif char == "\\":
                    escaped = True
                elif char == '"':
                    break
            return json.loads(pieces.getvalue())
        pieces = []
        while self.peek() and self.peek() not in ",]} \t\r\n":
            pieces.append(self.take())
        return json.loads("".join(pieces))

    def object_items(self):
        self.expect("{")
        self.whitespace()
        if self.peek() == "}":
            self.take()
            return
        while True:
            key = self.value()
            if not isinstance(key, str):
                raise ValueError("JSON object key must be a string")
            self.expect(":")
            yield key, self.value()
            self.whitespace()
            delimiter = self.take()
            if delimiter == "}":
                return
            if delimiter != ",":
                raise ValueError("Invalid scene JSON object")

    def scene_items(self):
        self.expect("{")
        self.whitespace()
        if self.peek() == "}":
            self.take()
            self.whitespace()
            if self.peek():
                raise ValueError("Trailing scene JSON data")
            return
        while True:
            key = self.value()
            if not isinstance(key, str):
                raise ValueError("Scene field name must be a string")
            self.expect(":")
            yield key, self.object_items() if key in ("meshes", "instances", "mesh_colors") else self.value()
            self.whitespace()
            delimiter = self.take()
            if delimiter == "}":
                self.whitespace()
                if self.peek():
                    raise ValueError("Trailing scene JSON data")
                return
            if delimiter != ",":
                raise ValueError("Invalid scene JSON object")


def load_scene(stream):
    return {
        key: dict(value) if key in ("meshes", "instances", "mesh_colors") else value
        for key, value in StreamJsonReader(stream).scene_items()
    }


def _json_text(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False)


def _key_bytes(value):
    return value.encode("utf-8", "surrogatepass")


class _StagedSection(Mapping):
    def __init__(self, connection, section, cancel):
        self.connection = connection
        self.section = section
        self.cancel = cancel

    def __getitem__(self, key):
        _check_cancel(self.cancel)
        if not isinstance(key, str):
            raise KeyError(key)
        row = self.connection.execute(
            "SELECT value FROM entries WHERE section=? AND key=?",
            (self.section, _key_bytes(key)),
        ).fetchone()
        if row is None:
            raise KeyError(key)
        return json.loads(row[0])

    def __iter__(self):
        rows = self.connection.execute(
            "SELECT key FROM entries WHERE section=? ORDER BY ordinal", (self.section,)
        )
        for (key,) in rows:
            _check_cancel(self.cancel)
            yield key.decode("utf-8", "surrogatepass")

    def __contains__(self, key):
        _check_cancel(self.cancel)
        return isinstance(key, str) and self.connection.execute(
            "SELECT 1 FROM entries WHERE section=? AND key=?",
            (self.section, _key_bytes(key)),
        ).fetchone() is not None

    def __len__(self):
        _check_cancel(self.cancel)
        return self.connection.execute(
            "SELECT COUNT(*) FROM entries WHERE section=?", (self.section,)
        ).fetchone()[0]


class StagedScene(Mapping):
    """Disk-backed scene input; only one JSON member is decoded at a time."""

    def __init__(self, stream, cancel=None):
        self.connection = sqlite3.connect("")
        self.cancel = cancel
        ready = False
        try:
            self.connection.executescript("""
                CREATE TABLE fields (key BLOB PRIMARY KEY, ordinal INTEGER NOT NULL,
                                     section INTEGER NOT NULL, value TEXT);
                CREATE TABLE entries (section BLOB NOT NULL, key BLOB NOT NULL,
                                      ordinal INTEGER NOT NULL, value TEXT NOT NULL,
                                      PRIMARY KEY (section, key));
            """)
            for ordinal, (key, value) in enumerate(StreamJsonReader(stream, cancel).scene_items()):
                field = _key_bytes(key)
                section = key in ("meshes", "instances", "mesh_colors")
                if section:
                    self.connection.execute("DELETE FROM entries WHERE section=?", (field,))
                    for index, (member, item) in enumerate(value):
                        _check_cancel(self.cancel)
                        self.connection.execute(
                            "INSERT INTO entries VALUES (?,?,?,?) "
                            "ON CONFLICT(section,key) DO UPDATE SET value=excluded.value",
                            (field, _key_bytes(member), index, _json_text(item)),
                        )
                self.connection.execute(
                    "INSERT INTO fields VALUES (?,?,?,?) "
                    "ON CONFLICT(key) DO UPDATE SET section=excluded.section,value=excluded.value",
                    (field, ordinal, int(section), None if section else _json_text(value)),
                )
            ready = True
        finally:
            if not ready:
                self.connection.close()

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.connection.close()

    def __getitem__(self, key):
        _check_cancel(self.cancel)
        if not isinstance(key, str):
            raise KeyError(key)
        field = _key_bytes(key)
        row = self.connection.execute(
            "SELECT section,value FROM fields WHERE key=?", (field,)
        ).fetchone()
        if row is None:
            raise KeyError(key)
        return _StagedSection(self.connection, field, self.cancel) if row[0] else json.loads(row[1])

    def __iter__(self):
        for (key,) in self.connection.execute("SELECT key FROM fields ORDER BY ordinal"):
            yield key.decode("utf-8", "surrogatepass")

    def __len__(self):
        return self.connection.execute("SELECT COUNT(*) FROM fields").fetchone()[0]

    def fingerprint(self):
        digest = hashlib.sha256()
        digest.update(b"{")
        for index, (key, section, value) in enumerate(
            self.connection.execute("SELECT key,section,value FROM fields ORDER BY key")
        ):
            _check_cancel(self.cancel)
            if index:
                digest.update(b",")
            digest.update(_json_text(key.decode("utf-8", "surrogatepass")).encode())
            digest.update(b":")
            if section:
                digest.update(b"{")
                for member_index, (member, item) in enumerate(self.connection.execute(
                    "SELECT key,value FROM entries WHERE section=? ORDER BY key", (key,)
                )):
                    _check_cancel(self.cancel)
                    if member_index:
                        digest.update(b",")
                    digest.update(_json_text(member.decode("utf-8", "surrogatepass")).encode())
                    digest.update(b":")
                    digest.update(item.encode())
                digest.update(b"}")
            else:
                digest.update(value.encode())
        digest.update(b"}")
        return digest.hexdigest()


def cleanup_abandoned(root):
    # Only remove directories bearing our marker, older than a day, whose
    # creating process is gone. Never infer ownership from the name alone.
    for directory in Path(root).glob('su2mc-upload-*'):
        marker = directory / 'owner.json'
        try:
            if directory.is_symlink() or directory.is_junction() or not directory.is_dir():
                continue
            owner = json.loads(marker.read_text('utf-8'))
            if not isinstance(owner,dict) or owner.get('format') != 'su2mc-upload-v1' or type(owner.get('pid')) is not int or owner['pid'] <= 0:
                continue
            if time.time() - marker.stat().st_mtime > 86400 and not process_alive(owner['pid']):
                shutil.rmtree(directory)
        except (OSError, ValueError):
            continue


class SceneUploads:
    def __init__(self, engine):
        self.engine=engine
        self.lock=threading.RLock()
        cleanup_abandoned(tempfile.gettempdir())
        self.directory=Path(tempfile.mkdtemp(prefix='su2mc-upload-'))
        (self.directory/'owner.json').write_text(json.dumps({'format':'su2mc-upload-v1','pid':os.getpid()}),encoding='utf-8')
        self._cleanup=weakref.finalize(self,shutil.rmtree,self.directory,ignore_errors=True)
        self.path=self.directory/'scene.json'
        self.identity=None
        self.hashes=[]
        self.total_bytes=0
        self.started=False
        self.last_activity=0
        self.cancel_event=threading.Event()
        self.staging_corrupt=False
        self._staging=StagingFile(self.path)
        self._active_readers=0
        self.commit_bind_generation=None
        # R13-stuck: track live voxelize worker so orphaned computing can be reaped.
        self._voxelize_thread = None
        self._voxelize_started_at = None
        self._voxelize_token = None
        self._voxelize_generation = None
        self._voxelize_identity = None

    def close(self):
        with self.lock:
            self.cancel_event.set()
            worker = self._voxelize_thread
        if worker is not None and worker.is_alive():
            worker.join(timeout=2.0)
        self._cleanup()

    def _sync_staging_flag(self):
        self.staging_corrupt = self._staging.corrupt

    def summary(self):
        """Lightweight staging identity for /v1/status (memory only; no file scan/hash)."""
        with self.lock:
            self._sync_staging_flag()
            if self.identity is None:
                return {
                    "session_id": None,
                    "request_id": None,
                    "status": None,
                    "next_index": 0,
                    "started": False,
                }
            session_id, request_id = self.identity
            next_index = len(self.hashes)
            started = bool(self.started)
            if self.staging_corrupt:
                status = "corrupt"
            elif self.last_activity and (time.monotonic() - self.last_activity) > UPLOAD_TTL_SECONDS:
                # Mirror part/commit TTL: idle receiving staging is expired.
                if not self._scene_computing():
                    status = "expired"
                else:
                    status = "present"
            else:
                status = "present"
            return {
                "session_id": session_id,
                "request_id": request_id,
                "status": status,
                "next_index": next_index,
                "started": started,
            }

    def _wipe_receiving(self):
        """Wipe receiving-stage file; never call while compute holds the staging file."""
        try:
            self._staging.wipe(
                code=SCENE_STAGING_CORRUPT,
                message="Scene staging file clear failed; cancel required before retry",
            )
        finally:
            self._sync_staging_flag()

    def _clear_receiving(self):
        """EC-R14 twin: wipe disk first; only then clear memory identity."""
        self._wipe_receiving()
        self.identity = None
        self.hashes = []
        self.total_bytes = 0
        self.started = False
        self.commit_bind_generation = None

    def _reset_receiving(self, identity):
        """Wipe disk first; only then adopt a new upload identity."""
        self._wipe_receiving()
        self.identity = identity
        self.hashes = []
        self.total_bytes = 0
        self.started = False
        self.commit_bind_generation = None

    def _scene_computing(self):
        job = self.engine.scene_job
        return bool((job and job.get("state") == "computing") or self._active_readers > 0)

    def _register_voxelize_thread(self, thread, identity, token, generation):
        self._voxelize_thread = thread
        self._voxelize_started_at = time.monotonic()
        self._voxelize_token = token
        self._voxelize_generation = generation
        self._voxelize_identity = identity

    def _clear_voxelize_handle(self):
        self._voxelize_thread = None
        self._voxelize_started_at = None
        self._voxelize_token = None
        self._voxelize_generation = None
        self._voxelize_identity = None

    def reap_stale_computing(self):
        """Fail-closed when computing has no live worker, or exceeds timeout.

        Dead / handle-less workers are demoted immediately. Alive-but-hung workers
        are cancelled first; a later reap force-demotes after ``COMPUTE_STALE_SECONDS``.
        Call only when ``uploads.lock`` is not already held (status/commit/cancel entry).
        Returns True when a job was demoted to failed.
        """
        with self.lock:
            job = self.engine.scene_job
            if not job or job.get("state") != "computing":
                if self._voxelize_thread is not None and not self._voxelize_thread.is_alive():
                    self._clear_voxelize_handle()
                return False
            thread = self._voxelize_thread
            started = self._voxelize_started_at
            identity = self._voxelize_identity
            token = self._voxelize_token
            generation = self._voxelize_generation
            now = time.monotonic()
            dead = thread is not None and not thread.is_alive()
            # Upload-path orphan: Computing with no live thread/reader/lock.
            # Token may be missing after restart/handle clear — still demote.
            # Skip live scene_direct (R14-03) via direct_cancel_events only.
            job_identity = (job.get("session_id"), job.get("request_id"))
            direct_active = job_identity in getattr(
                self.engine, "direct_cancel_events", {}
            )
            orphan = (
                thread is None
                and self._active_readers == 0
                and not self.engine.computing.locked()
                and not direct_active
            )
            timed_out = started is not None and (now - started) >= COMPUTE_STALE_SECONDS
            if not dead and not orphan and not timed_out:
                return False
            if identity is None:
                session_id = job.get("session_id")
                request_id = job.get("request_id")
                if not session_id or not request_id:
                    return False
                identity = (session_id, request_id)
            # Prefer upload handle token; fall back to engine token after handle loss.
            if token is None:
                token = getattr(self.engine, "_active_worker_token", None)
            # Hung-but-alive: signal cancel once; force-demote only when already cancelled
            # past the stale window (or dead/orphan). Avoid racing a late complete receipt.
            if timed_out and not dead and not orphan and thread is not None and thread.is_alive():
                if self.cancel_event is not None and not self.cancel_event.is_set():
                    self.cancel_event.set()
                    logging.warning(
                        "Signalled cancel for timed-out voxelize session=%s request=%s "
                        "after %ss",
                        identity[0],
                        identity[1],
                        COMPUTE_STALE_SECONDS,
                    )
                    return False
            if dead:
                reason = "Voxelize worker exited without finishing; submit the scene again"
            elif orphan:
                reason = "Voxelize worker handle lost while computing; submit the scene again"
            else:
                reason = (
                    f"Voxelize worker timed out after {COMPUTE_STALE_SECONDS}s; "
                    "submit the scene again"
                )
            if self.cancel_event is not None:
                self.cancel_event.set()
            gen = generation if generation is not None else self.engine.bind_generation
            with self.engine.lock:
                job2 = self.engine.scene_job
                if not job2 or job2.get("state") != "computing":
                    self._clear_voxelize_handle()
                    return False
                outcome = self.engine.finalize_scene_job_after_worker(
                    identity,
                    gen,
                    {"state": "failed", "error": reason},
                    worker_token=token,
                )
                # Poison the active token so a late worker complete cannot overwrite failed.
                if outcome == "published":
                    self.engine._active_worker_token = f"reaped:{time.monotonic_ns()}"
                else:
                    # Token mismatch / stale finalize must not leave computing forever.
                    forced = self.engine._force_fail_computing_identity(identity, reason)
                    if forced:
                        self.engine._active_worker_token = f"reaped:{time.monotonic_ns()}"
                        outcome = "published"
                    else:
                        logging.warning(
                            "Reap finalize did not publish session=%s request=%s "
                            "outcome=%s; computing may remain stuck",
                            identity[0],
                            identity[1],
                            outcome,
                        )
            self._clear_voxelize_handle()
            logging.warning(
                "Reaped stale computing job session=%s request=%s reason=%s outcome=%s",
                identity[0],
                identity[1],
                reason,
                outcome,
            )
            return outcome == "published"

    def _scene_complete_for(self, identity):
        job = self.engine.scene_job
        return bool(
            job
            and job.get("state") == "complete"
            and job.get("session_id") == identity[0]
            and job.get("request_id") == identity[1]
        )

    def _busy_conflict(self):
        raise Conflict("Scene computing; retry shortly", code=SCENE_BUSY)

    def _require_writable(self):
        self._sync_staging_flag()
        self._staging.require_writable(
            code=SCENE_STAGING_CORRUPT,
            message="Scene staging corrupt; cancel then resend from segment zero",
        )

    def _verify_staging_integrity(self):
        """D14-03: commit must fail closed if staging bytes were truncated/isolated."""
        self._sync_staging_flag()
        if self.staging_corrupt:
            raise Conflict(
                "Scene staging corrupt; cancel then resend from segment zero",
                code=SCENE_STAGING_CORRUPT,
            )
        try:
            size = self.path.stat().st_size
        except OSError as exc:
            self.staging_corrupt = True
            if hasattr(self, "_staging"):
                self._staging.corrupt = True
            raise Conflict(
                "Scene staging unreadable; cancel then resend from segment zero",
                code=SCENE_STAGING_CORRUPT,
            ) from exc
        if size != self.total_bytes:
            self.staging_corrupt = True
            if hasattr(self, "_staging"):
                self._staging.corrupt = True
            raise Conflict(
                "Scene staging file size mismatch; cancel then resend from segment zero",
                code=SCENE_STAGING_CORRUPT,
            )

    def part(self, data):
        identity=(data['session_id'],data['request_id'])
        index=data['index']; text=data['text']
        if not isinstance(identity[1],str) or not 1<=len(identity[1])<=80 or type(index) is not int or index<0 or not isinstance(text,str):
            raise ValueError('Invalid scene segment')
        self.engine.check(identity[0])
        with self.lock:
            computing = self._scene_computing()
            # E27-R01: TTL must not treat started (post-COMPLETE retention) as live compute.
            if self.identity and time.monotonic()-self.last_activity > UPLOAD_TTL_SECONDS:
                if computing:
                    self._busy_conflict()
                self._clear_receiving()
            if identity!=self.identity:
                if computing:
                    self._busy_conflict()
                if index!=0:
                    raise Conflict(
                        'Upload restarted; resend from segment zero',
                        code=SCENE_UPLOAD_RESTARTED,
                    )
                cleanup_abandoned(tempfile.gettempdir())
                self._reset_receiving(identity)
            self._require_writable()
            self.last_activity=time.monotonic()
            encoded = text.encode('utf-8')
            fingerprint = hashlib.sha256(encoded).hexdigest()
            if index<len(self.hashes):
                if fingerprint!=self.hashes[index]: raise Conflict('Scene segment changed')
            elif index==len(self.hashes) and not self.started:
                if self.total_bytes+len(encoded)>MAX_UPLOAD_BYTES:
                    raise ValueError(f'Scene upload exceeds {MAX_UPLOAD_BYTES//1024//1024} MiB')
                if len(self.hashes)>=MAX_UPLOAD_PARTS:
                    raise ValueError(f'Scene upload exceeds {MAX_UPLOAD_PARTS} parts')
                self._sync_staging_flag()
                try:
                    self._staging.append(
                        encoded,
                        write_failed_code=SCENE_WRITE_FAILED,
                        corrupt_code=SCENE_STAGING_CORRUPT,
                        fail_mid_after=getattr(self, "_fail_mid_append_after", None),
                        fail_next=bool(getattr(self, "_fail_next_append", False)),
                        expected_offset=self.total_bytes,
                    )
                finally:
                    self._sync_staging_flag()
                    if hasattr(self, "_fail_mid_append_after"):
                        self._fail_mid_append_after = None
                    if getattr(self, "_fail_next_append", False):
                        self._fail_next_append = False
                self.hashes.append(fingerprint)
                self.total_bytes+=len(encoded)
            else:
                raise Conflict(
                    'Scene segments must arrive in order',
                    code=SCENE_SEGMENT_OUT_OF_ORDER,
                )
            return {'received':index}

    def commit(self,data):
        # Reap before taking locks — watchdog acquires uploads.lock then engine.lock.
        self.reap_stale_computing()
        identity=(data['session_id'],data['request_id'])
        with self.lock, self.engine.lock:
            self.engine.check(identity[0])
            parts = data.get('parts')
            parts_ok = type(parts) is int and parts == len(self.hashes) and bool(self.hashes)
            # E27-R02/R07 + R7-14: COMPLETE receipt replay only within the same bind_generation.
            if self._scene_complete_for(identity) and self.started and self.identity == identity:
                if (
                    self.commit_bind_generation is not None
                    and self.commit_bind_generation != self.engine.bind_generation
                ):
                    raise Conflict(
                        'Scene upload superseded by rebind; resend from segment zero',
                        code=SCENE_UPLOAD_RESTARTED,
                    )
                if not parts_ok:
                    raise Conflict('Scene upload incomplete', code=SCENE_UPLOAD_INCOMPLETE)
                return self.engine.status()
            job = self.engine.scene_job
            same_computing = bool(
                job
                and job.get("state") == "computing"
                and job.get("session_id") == identity[0]
                and job.get("request_id") == identity[1]
                and self.started
                and self.identity == identity
            )
            # E27-R07/R10: mid-compute same-identity commit returns current status (not expired).
            # Require current SceneUploads staging identity to avoid cross-scene confusion.
            if same_computing and parts_ok:
                return self.engine.status()
            if (
                self.identity is not None
                and time.monotonic() - self.last_activity > UPLOAD_TTL_SECONDS
            ):
                if self._scene_computing():
                    self._busy_conflict()
                raise Conflict(
                    'Scene upload expired; resend from segment zero',
                    code=SCENE_UPLOAD_EXPIRED,
                )
            self._require_writable()
            if identity!=self.identity or not parts_ok:
                raise Conflict('Scene upload incomplete', code=SCENE_UPLOAD_INCOMPLETE)
            if not self.started or (
                job and job.get('state')=='failed'
                and job.get('session_id')==identity[0]
                and job.get('request_id')==identity[1]
            ):
                # D14-03: re-check disk size vs remembered bytes before starting voxelize.
                self._verify_staging_integrity()
                if self.engine.computing.locked() or (job and job.get('state')=='computing'):
                    self._busy_conflict()
                # R11-01 / E30-A-R02: durable Computing WAL + runtime worker_token.
                cancel_event = threading.Event()
                try:
                    worker_generation, worker_token = self.engine._begin_computing_job(
                        identity[0], identity[1]
                    )
                except Exception as persist_error:
                    raise Conflict(
                        f'Scene job could not be persisted; retry commit ({persist_error})',
                        code=SCENE_WRITE_FAILED,
                    ) from persist_error
                self.started = True
                self.commit_bind_generation = worker_generation
                self.cancel_event = cancel_event
                try:
                    worker = threading.Thread(
                        target=self.compute,
                        args=(identity, self.cancel_event, worker_generation, worker_token),
                        name='su2mc-voxelize',
                        daemon=True,
                    )
                    self._register_voxelize_thread(
                        worker, identity, worker_token, worker_generation
                    )
                    worker.start()
                except Exception as start_error:
                    self._clear_voxelize_handle()
                    # E30-A01: Worker never ran — still must leave computing if Failed WAL dies.
                    outcome = self.engine.finalize_scene_job_after_worker(
                        identity,
                        worker_generation,
                        {
                            'state': 'failed',
                            'error': f'Failed to start voxelize worker: {start_error}',
                        },
                        worker_token=worker_token,
                    )
                    if outcome == 'recovery':
                        raise Conflict(
                            f'Core recovery failed; rebind and synchronize selection ({self.engine.recovery_error})',
                            code=RECOVERY_REQUIRED,
                        ) from start_error
                    # Keep staging; durable failed allows commit retry via same identity.
                    raise Conflict(
                        f'Scene worker could not start; retry commit ({start_error})',
                        code=SCENE_WRITE_FAILED,
                    ) from start_error
            elif self.started:
                raise Conflict(
                    'Scene upload superseded; resend from segment zero',
                    code=SCENE_UPLOAD_RESTARTED,
                )
            return self.engine.status()

    def cancel(self,data):
        """Cancel in-flight scene upload or voxelize for a request_id.

        Does not revoke or clear desired/acknowledged. Matching receiving
        staging is wiped; matching computing jobs are signalled. Missing or
        already-finished identities succeed idempotently for SketchUp retry.
        """
        # Reap before taking locks — watchdog acquires uploads.lock then engine.lock.
        self.reap_stale_computing()
        identity=(data['session_id'],data['request_id'])
        with self.lock, self.engine.lock:
            self.engine.check(identity[0])
            job=self.engine.scene_job
            if self.staging_corrupt and (
                self.identity is None or identity == self.identity
            ):
                # Allow cancel to clear corrupt receiving staging after compute release.
                if not self._scene_computing():
                    self._clear_receiving()
                    return self.engine.status()
            if self.engine.cancel_scene(data):
                return self.engine.status()
            same_job = bool(
                job
                and job.get('session_id') == identity[0]
                and job.get('request_id') == identity[1]
            )
            # R8-06: completed same-identity cancel must keep commit-replay anchors.
            if same_job and job.get('state') == 'complete':
                return self.engine.status()
            # R8-06: another identity is computing — do not report false success.
            if self._scene_computing() and not same_job:
                self._busy_conflict()
            if (
                same_job
                and job.get('state') == 'computing'
                and self.identity == identity
            ):
                self.cancel_event.set()
                return self.engine.status()
            # E30-A01: failed / receipt-recovery is not live computing — allow staging clear.
            if (
                same_job
                and job.get('state') == 'failed'
                and self.identity == identity
            ):
                self._clear_receiving()
                return self.engine.status()
            # Mid-upload / not yet computing: clear receiving for this identity.
            if self.identity == identity and not self._scene_computing():
                self._clear_receiving()
                if same_job and job.get('state') != 'complete':
                    self.engine.persist_scene_job({
                        'session_id': identity[0],
                        'request_id': identity[1],
                        'state': 'failed',
                        'error': 'Voxel computation cancelled',
                    })
                return self.engine.status()
            # Gone / finished / foreign id — idempotent success (do not touch other uploads).
            return self.engine.status()

    def compute(self, identity, cancel, bind_generation=None, worker_token=None):
        if bind_generation is None:
            bind_generation = self.engine.bind_generation
        with self.lock:
            self._active_readers += 1
        try:
            with self.path.open(encoding='utf-8') as stream, StagedScene(stream, cancel) as data:
                if (data['session_id'], data['request_id']) != identity:
                    raise ValueError('Scene identity mismatch')
                self.engine.scene(
                    data,
                    cancel=cancel,
                    fingerprint=data.fingerprint(),
                    bind_generation=bind_generation,
                    worker_token=worker_token,
                )
            state = {'state': 'complete'}
        except Exception as error:
            state = {'state': 'failed', 'error': str(error)}
        finally:
            with self.lock:
                self._active_readers = max(0, self._active_readers - 1)
        receipt_durable = False
        with self.engine.lock:
            # E30-A01/A02: publish only if this worker still owns computing; else recovery.
            outcome = self.engine.finalize_scene_job_after_worker(
                identity, bind_generation, state, worker_token=worker_token
            )
            receipt_durable = outcome == 'published' and state.get('state') == 'complete'
            if outcome == 'published' and state.get('state') == 'complete':
                job = self.engine.scene_job
                receipt_durable = bool(
                    job
                    and job.get('state') == 'complete'
                    and job.get('session_id') == identity[0]
                    and job.get('request_id') == identity[1]
                )
        # Wipe staging only after a durable complete receipt (not memory-only).
        with self.lock:
            if self._voxelize_token == worker_token:
                self._clear_voxelize_handle()
            self.last_activity = time.monotonic()
            job = self.engine.scene_job
            if (
                receipt_durable
                and state.get('state') == 'complete'
                and job
                and job.get('state') == 'complete'
                and job.get('session_id') == identity[0]
                and job.get('request_id') == identity[1]
            ):
                if self.identity == identity and self.started:
                    try:
                        self._wipe_receiving()
                    except Conflict:
                        pass
