"""Authenticated loopback HTTP bridge. Run with Python 3.12."""

import argparse
import hmac
import json
import logging
import os
import threading
import secrets
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from logging.handlers import RotatingFileHandler
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from .engine import Conflict, Engine
from . import __version__
from .uploads import SceneUploads, cleanup_abandoned
from .payload_uploads import PayloadUploads, cleanup_abandoned_payloads
from .lifecycle import process_alive

MAX_BODY = 8 * 1024 * 1024
MAX_REVERSE_BODY = 32 * 1024 * 1024
LOG_FORMAT = "%(asctime)s %(levelname)s su2mc-core: %(message)s"


def configure_logging(data_dir: Path, *, console: bool = True) -> Path:
    """Rotating ~/.su2mc/core.log (plus optional console stream) for triage."""
    data_dir.mkdir(parents=True, exist_ok=True)
    log_path = data_dir / "core.log"
    root = logging.getLogger()
    root.setLevel(logging.INFO)
    formatter = logging.Formatter(LOG_FORMAT)
    # Replace handlers so re-entry (tests / relaunch) does not duplicate streams.
    for handler in list(root.handlers):
        root.removeHandler(handler)
        try:
            handler.close()
        except Exception:
            pass
    if console:
        stream = logging.StreamHandler()
        stream.setFormatter(formatter)
        root.addHandler(stream)
    file_handler = RotatingFileHandler(
        log_path,
        maxBytes=2_000_000,
        backupCount=3,
        encoding="utf-8",
    )
    file_handler.setFormatter(formatter)
    root.addHandler(file_handler)
    return log_path


def _is_loopback_host(host: str | None) -> bool:
    if not host:
        return True
    value = host.strip().lower()
    if value.startswith("["):
        end = value.find("]")
        if end < 0:
            return False
        name = value[1:end]
        rest = value[end + 1:]
        if rest and (not rest.startswith(":") or not rest[1:].isdigit()):
            return False
        return name == "::1"
    if ":" in value:
        name, port = value.rsplit(":", 1)
        if not port.isdigit():
            return False
    else:
        name = value
    return name in ("127.0.0.1", "localhost")


def handler_factory(engine, token):
    uploads = SceneUploads(engine)
    payloads = PayloadUploads(engine)
    class Handler(BaseHTTPRequestHandler):
        def setup(self):
            super().setup()
            self.connection.settimeout(30)

        def log_message(self, format, *args):
            # Do not log tokens, source geometry or query strings.
            pass

        def reply(self, code, value):
            try:
                value = {**value, 'core_version': __version__}
                payload = json.dumps(value, ensure_ascii=False, allow_nan=False).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(payload)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(payload)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                # Client gone mid-write (common on Windows when SU cancels a slow status).
                pass

        def dispatch(self, post=False):
            try:
                auth = self.headers.get("Authorization", "")
                if not auth.isascii() or not hmac.compare_digest(auth, "Bearer " + token):
                    self.reply(401, {"error": "Invalid pairing token"})
                    return
                # SketchUp's native HTTP layer can attach Origin when invoked
                # from HtmlDialog. Bearer authentication is still mandatory.
                # A web page cannot send these headers without a CORS preflight,
                # which this server does not accept.
                if not _is_loopback_host(self.headers.get("Host")):
                    self.reply(403, {"error": "Invalid Host header"})
                    return
                if self.headers.get("Origin") and self.headers.get("X-SU2MC-Client") != "sketchup":
                    self.reply(403, {"error": "Browser requests are not accepted"})
                    return
                route = urlsplit(self.path)
                if getattr(engine, "starting", False):
                    if not post and route.path in ("/v1/health", "/v1/status"):
                        self.reply(200, {
                            "status": "starting",
                            "starting": True,
                            "ready": False,
                            "bound": False,
                            "binding": None,
                            "scene_upload": {"status": "idle"},
                            "staging_status": "idle",
                        })
                        return
                    self.reply(503, {
                        "error": "Core is restoring saved state; retry shortly",
                        "code": "CORE_STARTING",
                        "starting": True,
                    })
                    return
                if post:
                    if self.headers.get("Transfer-Encoding"):
                        raise ValueError("Chunked requests are not supported")
                    size = int(self.headers.get("Content-Length", "0"))
                    body_limit = MAX_REVERSE_BODY if route.path == "/v1/reverse" else MAX_BODY
                    if not 0 < size <= body_limit:
                        # ED-00D: same terminal code MC already stops on for payload capacity.
                        limit_mib = body_limit // (1024 * 1024)
                        self.reply(413, {
                            "error": f"Request exceeds {limit_mib} MiB or is empty",
                            "code": "PAYLOAD_TOO_LARGE",
                        })
                        return
                    def _reject_constant(token_value):
                        raise ValueError(f"Non-finite JSON constant not allowed: {token_value}")

                    data = json.loads(self.rfile.read(size), parse_constant=_reject_constant)
                    routes = {
                        "/v1/scene/part": uploads.part,
                        "/v1/scene/commit": uploads.commit,
                        "/v1/scene/cancel": uploads.cancel,
                        "/v1/payload/part": payloads.part,
                        "/v1/payload/cancel": payloads.cancel,
                        "/v1/bind/commit": payloads.commit_bind,
                        "/v1/undo/commit": payloads.commit_undo,
                        "/v1/bind": engine.bind,
                        "/v1/unbind": engine.unbind,
                        "/v1/scene": engine.scene_direct,
                        "/v1/ack": engine.ack,
                        "/v1/ack-next": engine.ack_next,
                        "/v1/heartbeat": engine.heartbeat,
                        "/v1/reverse": engine.reverse_upload,
                        "/v1/reverse/ack": engine.reverse_ack,
                        "/v1/undo": engine.undo,
                    }
                    if route.path not in routes:
                        self.reply(404, {"error": "Unknown endpoint"})
                        return
                    # MC-only traffic must also reap stuck computing (SU status may be down).
                    if route.path in ("/v1/heartbeat", "/v1/ack", "/v1/ack-next", "/v1/bind", "/v1/bind/commit", "/v1/scene"):
                        self.uploads.reap_stale_computing()
                    result = routes[route.path](data)
                elif route.path in ("/v1/health", "/v1/status"):
                    # Separate locks: never nest uploads.lock inside engine.lock (commit order).
                    # Reap orphaned/hung computing before surfacing status to clients.
                    if route.path == "/v1/status":
                        self.uploads.reap_stale_computing()
                    result = engine.status()
                    upload = self.uploads.summary()
                    result["scene_upload"] = upload
                    result["staging_status"] = upload.get("status")
                elif route.path == "/v1/batch":
                    self.uploads.reap_stale_computing()
                    result = engine.batch(parse_qs(route.query).get("session", [""])[0])
                elif route.path == '/v1/reverse':
                    result = engine.reverse_get(parse_qs(route.query).get('session', [''])[0])
                else:
                    self.reply(404, {"error": "Unknown endpoint"})
                    return
                self.reply(200, result)
            except Conflict as exc:
                body = {"error": str(exc)}
                code = getattr(exc, "code", None)
                if code:
                    body["code"] = code
                self.reply(409, body)
            except TimeoutError as exc:
                self.reply(504, {"error": str(exc)})
            except (ValueError, KeyError, TypeError, IndexError, AttributeError) as exc:
                self.reply(400, {"error": str(exc)})
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                # Client gone mid-write (common on Windows when SU cancels a slow status).
                pass
            except Exception:
                logging.exception("Request failed")
                self.reply(500, {"error": "Internal error; see core console"})

        def do_GET(self):
            self.dispatch()

        def do_POST(self):
            self.dispatch(True)

    Handler.uploads = uploads
    Handler.payloads = payloads
    return Handler


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--parent-pid", type=int, default=None)
    parser.add_argument("--port", type=int, default=28761)
    parser.add_argument("--data-dir", type=Path, default=Path.home() / ".su2mc")
    parser.add_argument("--no-console-log", action="store_true")
    args = parser.parse_args()
    args.data_dir.mkdir(parents=True, exist_ok=True)
    log_path = configure_logging(args.data_dir, console=not args.no_console_log)
    config_file = args.data_dir / "connection.json"
    token = None
    if config_file.exists():
        try:
            raw_cfg = json.loads(config_file.read_text("utf-8"))
            if isinstance(raw_cfg, dict) and isinstance(raw_cfg.get("token"), str) and raw_cfg["token"]:
                token = raw_cfg["token"]
        except (OSError, ValueError, TypeError) as exc:
            logging.warning("Existing connection.json is unreadable (%s); generating a fresh token", exc)
    if not token:
        token = secrets.token_hex(24)
    if not 1 <= args.port <= 65535:
        parser.error('--port must be between 1 and 65535')
    # Bind the loopback port before loading a potentially large core-state.json so
    # duplicate launches fail fast and clients immediately receive `starting: true`.
    engine = Engine(state_path=args.data_dir / "core-state.json", defer_restore=True)
    try:
        server = ThreadingHTTPServer(("127.0.0.1", args.port), handler_factory(engine, token))
    except OSError:
        parser.exit(1, f'Cannot listen on 127.0.0.1:{args.port}. Run check-connection.cmd; another core may already be running.\n')
    # Publish only after binding succeeds; a failed second launch must not
    # redirect both clients away from a running core.
    try:
        temporary = config_file.with_suffix('.json.tmp')
        payload = json.dumps({"port": args.port, "token": token}, indent=2).encode("utf-8")
        if os.name != "nt":
            fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, 'wb') as handle:
                handle.write(payload)
            os.chmod(temporary, 0o600)
        else:
            temporary.write_bytes(payload)
        temporary.replace(config_file)
    except OSError:
        server.server_close()
        raise
    server.daemon_threads = True
    threading.Thread(
        target=engine.finish_bootstrap,
        name="su2mc-bootstrap",
        daemon=True,
    ).start()
    print(f"SU2MC core listening on 127.0.0.1:{args.port}")
    print(f"Pairing file: {config_file.resolve()}")
    print(f"Log file: {log_path.resolve()}")
    print("Select this file in SketchUp; Minecraft reads it from your home directory.")
    print("Large models: segmented uploads and background voxelization. Keep this console open.", flush=True)
    logging.info(
        "Core %s ready; data directory %s; loopback port %s; log %s",
        __version__,
        args.data_dir.resolve(),
        args.port,
        log_path.resolve(),
    )
    stopped = threading.Event()
    def watch_owner():
        while not stopped.wait(2):
            try:
                published = json.loads(config_file.read_text('utf-8'))
                replaced = isinstance(published, dict) and (
                    published.get('port') != args.port
                    or published.get('token') != token
                )
            except (OSError, ValueError, TypeError, AttributeError):
                replaced = False
            if replaced or (args.parent_pid is not None and not process_alive(args.parent_pid)):
                server.shutdown()
                return
    threading.Thread(target=watch_owner, name='su2mc-owner', daemon=True).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        stopped.set()
        server.server_close()
        server.RequestHandlerClass.uploads.close()
        server.RequestHandlerClass.payloads.close()
        cleanup_runtime_junk(args.data_dir, keep_forensics=bool(engine.recovery_error))


def cleanup_runtime_junk(data_dir: Path, keep_forensics: bool = False) -> None:
    """Remove orphaned SU2MC temp/staging junk on clean Core shutdown without touching live state."""
    import tempfile
    try:
        cleanup_abandoned(tempfile.gettempdir())
    except Exception:
        pass
    try:
        cleanup_abandoned_payloads(tempfile.gettempdir())
    except Exception:
        pass
    try:
        if not data_dir.is_dir():
            return
        for entry in data_dir.iterdir():
            if not entry.is_file():
                continue
            name = entry.name
            is_tmp = name.endswith(".tmp")
            is_forensic = (not keep_forensics) and (
                ".corrupt-" in name or ".quarantine." in name
            )
            if is_tmp or is_forensic:
                try:
                    entry.unlink()
                except OSError:
                    pass
    except OSError:
        pass


if __name__ == "__main__":
    main()
