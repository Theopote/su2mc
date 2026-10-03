import json
import socket
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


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
