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
from su2mc_core.server import handler_factory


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
