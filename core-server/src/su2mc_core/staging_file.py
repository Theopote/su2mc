"""Shared durable staging-file append / wipe helpers for Scene and Payload uploads."""

from __future__ import annotations

import os
from pathlib import Path

from .engine import Conflict

STAGING_WRITE_FAILED = "STAGING_WRITE_FAILED"
STAGING_CORRUPT = "STAGING_CORRUPT"


class StagingFile:
    """Append-before-length / truncate-on-fail staging file (WalDisk-style)."""

    def __init__(self, path: Path):
        self.path = path
        self.corrupt = False

    def require_writable(self, *, code: str = STAGING_CORRUPT, message: str | None = None) -> None:
        if self.corrupt:
            raise Conflict(
                message or "Staging corrupt; cancel then resend from segment zero",
                code=code,
            )

    def wipe(self, *, code: str = STAGING_CORRUPT, message: str | None = None) -> None:
        try:
            self.path.write_bytes(b"")
        except OSError as exc:
            self.corrupt = True
            raise Conflict(
                message or "Staging file clear failed; cancel required before retry",
                code=code,
            ) from exc
        self.corrupt = False

    def truncate_to(self, prior: int) -> None:
        if prior == 0 and not self.path.exists():
            return
        with self.path.open("r+b") as stream:
            stream.truncate(prior)
            stream.flush()
            os.fsync(stream.fileno())

    def append(
        self,
        encoded: bytes,
        *,
        write_failed_code: str = STAGING_WRITE_FAILED,
        corrupt_code: str = STAGING_CORRUPT,
        fail_mid_after: int | None = None,
        fail_next: bool = False,
        truncate_fn=None,
        expected_offset: int | None = None,
    ) -> None:
        """Append bytes; on OSError truncate to prior size and do not update caller hashes."""
        self.require_writable(code=corrupt_code)
        prior = self.path.stat().st_size if self.path.is_file() else 0
        # D18-02: reconcile disk length against caller's expected byte offset before appending.
        if expected_offset is not None and prior != expected_offset:
            self.corrupt = True
            raise Conflict(
                f"Staging file size mismatch on disk ({prior} != {expected_offset}); cancel then resend from segment zero",
                code=corrupt_code,
            )
        try:
            with self.path.open("ab") as stream:
                if isinstance(fail_mid_after, int) and 0 < fail_mid_after < len(encoded):
                    stream.write(encoded[:fail_mid_after])
                    stream.flush()
                    raise OSError("injected mid-append failure")
                stream.write(encoded)
                stream.flush()
                if fail_next:
                    raise OSError("injected staging append failure")
        except OSError as exc:
            try:
                if truncate_fn is not None:
                    truncate_fn(prior)
                else:
                    self.truncate_to(prior)
            except OSError as truncate_error:
                self.corrupt = True
                raise Conflict(
                    "Staging corrupt after failed append rollback; cancel then resend from segment zero",
                    code=corrupt_code,
                ) from truncate_error
            raise Conflict(
                f"Staging segment write failed; rolled back: {exc}",
                code=write_failed_code,
            ) from exc