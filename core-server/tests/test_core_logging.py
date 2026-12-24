"""Core rolling file log setup (operator triage for stuck/error sync)."""

from __future__ import annotations

import logging
import tempfile
import unittest
from pathlib import Path

from su2mc_core.server import configure_logging


class CoreLoggingTests(unittest.TestCase):
    @staticmethod
    def _close_root_handlers():
        root = logging.getLogger()
        for handler in list(root.handlers):
            root.removeHandler(handler)
            try:
                handler.flush()
                handler.close()
            except Exception:
                pass

    def tearDown(self):
        self._close_root_handlers()

    def test_configure_logging_writes_rotating_core_log(self):
        with tempfile.TemporaryDirectory() as directory:
            data_dir = Path(directory)
            log_path = configure_logging(data_dir)
            self.assertEqual(log_path, data_dir / "core.log")
            logging.info("triage-probe %s", "ok")
            for handler in logging.getLogger().handlers:
                handler.flush()
            text = log_path.read_text(encoding="utf-8")
            self.assertIn("triage-probe ok", text)
            self.assertIn("su2mc-core", text)
            # Windows: release RotatingFileHandler before TemporaryDirectory deletes.
            self._close_root_handlers()

    def test_configure_logging_without_console_uses_only_file_handler(self):
        with tempfile.TemporaryDirectory() as directory:
            data_dir = Path(directory)
            log_path = configure_logging(data_dir, console=False)
            handlers = logging.getLogger().handlers
            self.assertEqual(len(handlers), 1)
            logging.info("file-only-probe")
            handlers[0].flush()
            lines = log_path.read_text(encoding="utf-8").splitlines()
            self.assertEqual(len(lines), 1)
            self.assertIn("file-only-probe", lines[0])
            self._close_root_handlers()


if __name__ == "__main__":
    unittest.main()
