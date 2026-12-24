import json
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from su2mc_core.engine import Engine
from su2mc_core.server import cleanup_runtime_junk, handler_factory


class StartupTests(unittest.TestCase):
    def test_failed_bind_preserves_existing_pairing(self):
        with tempfile.TemporaryDirectory() as directory, socket.socket() as occupied:
            occupied.bind(('127.0.0.1', 0))
            occupied.listen()
            path = Path(directory) / 'connection.json'
            original = json.dumps({'port': 12345, 'token': 'a' * 48})
            path.write_text(original, encoding='utf-8')
            result = subprocess.run(
                [sys.executable, '-m', 'su2mc_core.server', '--port',
                 str(occupied.getsockname()[1]), '--data-dir', directory],
                capture_output=True, text=True, timeout=10)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('check-connection.cmd', result.stderr)
            self.assertEqual(path.read_text('utf-8'), original)

    def test_deferred_bootstrap_serves_starting_status_and_blocks_mutations(self):
        with tempfile.TemporaryDirectory() as directory:
            engine = Engine(state_path=Path(directory) / 'core-state.json', defer_restore=True)
            token = 'tok-startup-test'
            server = ThreadingHTTPServer(('127.0.0.1', 0), handler_factory(engine, token))
            port = server.server_address[1]
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                req = Request(
                    f'http://127.0.0.1:{port}/v1/status',
                    headers={'Authorization': f'Bearer {token}'},
                )
                with urlopen(req, timeout=5) as resp:
                    self.assertEqual(resp.status, 200)
                    body = json.loads(resp.read().decode('utf-8'))
                    self.assertTrue(body['starting'])
                    self.assertEqual(body['status'], 'starting')

                bind_req = Request(
                    f'http://127.0.0.1:{port}/v1/bind',
                    data=b'{}',
                    headers={
                        'Authorization': f'Bearer {token}',
                        'Content-Type': 'application/json',
                    },
                    method='POST',
                )
                with self.assertRaises(HTTPError) as ctx:
                    urlopen(bind_req, timeout=5)
                self.assertEqual(ctx.exception.code, 503)
                err_body = json.loads(ctx.exception.read().decode('utf-8'))
                self.assertEqual(err_body['code'], 'CORE_STARTING')

                engine.finish_bootstrap()
                with urlopen(req, timeout=5) as resp:
                    self.assertEqual(resp.status, 200)
                    body = json.loads(resp.read().decode('utf-8'))
                    self.assertFalse(body.get('starting', False))
            finally:
                server.shutdown()
                server.server_close()

    def test_cleanup_runtime_junk_removes_tmp_and_forensics_but_keeps_live_files(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            live_state = root / 'core-state.json'
            live_bak = root / 'core-state.json.bak'
            live_conn = root / 'connection.json'
            junk_tmp = root / 'core-state.json.tmp'
            junk_corrupt = root / 'core-state.json.corrupt-123'
            junk_quarantine = root / 'core-runtime.wal.quarantine.456'
            for p in (live_state, live_bak, live_conn, junk_tmp, junk_corrupt, junk_quarantine):
                p.write_text('{}', encoding='utf-8')

            cleanup_runtime_junk(root, keep_forensics=False)

            self.assertTrue(live_state.exists())
            self.assertTrue(live_bak.exists())
            self.assertTrue(live_conn.exists())
            self.assertFalse(junk_tmp.exists())
            self.assertFalse(junk_corrupt.exists())
            self.assertFalse(junk_quarantine.exists())

    def test_non_loopback_host_header_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            engine = Engine(state_path=Path(directory) / 'core-state.json')
            token = 'tok-host-test'
            server = ThreadingHTTPServer(('127.0.0.1', 0), handler_factory(engine, token))
            port = server.server_address[1]
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                good = Request(
                    f'http://127.0.0.1:{port}/v1/health',
                    headers={'Authorization': f'Bearer {token}', 'Host': f'localhost:{port}'},
                )
                with urlopen(good, timeout=5) as response:
                    self.assertEqual(response.status, 200)
                bad = Request(
                    f'http://127.0.0.1:{port}/v1/health',
                    headers={'Authorization': f'Bearer {token}', 'Host': 'evil.example:28761'},
                )
                with self.assertRaises(HTTPError) as ctx:
                    urlopen(bad, timeout=5)
                self.assertEqual(ctx.exception.code, 403)
            finally:
                server.shutdown()
                server.server_close()
