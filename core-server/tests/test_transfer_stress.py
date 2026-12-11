"""Optional in-process PayloadUploads staging/parse capacity stress (not default CI).

Enable with SU2MC_TRANSFER_STRESS=1.
Calls PayloadUploads.part / commit_bind directly on Engine — no HTTP server.
Uses repeated owned JSON filler to pad bytes (not unique-block construction proof).
For real HTTP transfer timings see test_e29_http_transfer.py (SU2MC_E29_HTTP=1).
Records serialize/part/commit wall time and staging size for 1/4/16/32 MiB.
64 MiB covers capacity reject plus one near-cap success when env is set.
"""

from __future__ import annotations

import json
import os
import tempfile
import time
import unittest
from pathlib import Path

from su2mc_core.engine import Conflict, Engine
from su2mc_core.payload_uploads import PayloadUploads, MAX_PAYLOAD_BYTES


PART = 512 * 1024


def owned_json_approx(target_bytes: int) -> str:
    """Build a valid owned JSON array near target_bytes without huge Python object graphs."""
    entry = '{"pos":[0,80,0],"block":"minecraft:white_concrete"}'
    # Repeat entries until near target; keep valid JSON array.
    sep = ","
    overhead = 2  # []
    per = len(entry) + len(sep)
    count = max(1, (target_bytes - overhead) // per)
    body = sep.join([entry] * count)
    text = "[" + body + "]"
    if len(text) >= target_bytes:
        return text
    pad_need = target_bytes - len(text)
    # Pad last entry with a long unused string field (bind ignores unknown keys).
    pad = "x" * max(0, pad_need - 20)
    last = '{"pos":[1,80,0],"block":"minecraft:white_concrete","pad":"' + pad + '"}'
    return "[" + (sep.join([entry] * (count - 1) + [last]) if count > 1 else last) + "]"


@unittest.skipUnless(os.environ.get("SU2MC_TRANSFER_STRESS") == "1", "set SU2MC_TRANSFER_STRESS=1")
class TransferStressTests(unittest.TestCase):
    def test_payload_sizes_1_4_16_32_mib(self):
        for target_mib in (1, 4, 16, 32):
            with self.subTest(mib=target_mib):
                self._run_bind_upload(target_mib * 1024 * 1024)

    def test_capacity_reject_and_near_cap(self):
        with tempfile.TemporaryDirectory() as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            payloads = PayloadUploads(engine)
            try:
                payloads.part({
                    "session_id": "s", "request_id": "cap", "kind": "bind",
                    "index": 0, "text": "x",
                })
                huge = "y" * MAX_PAYLOAD_BYTES
                with self.assertRaises(Conflict):
                    payloads.part({
                        "session_id": "s", "request_id": "cap", "kind": "bind",
                        "index": 1, "text": huge,
                    })
            finally:
                payloads.close()

        # One successful near-cap case (~60 MiB) when machines can absorb it.
        self._run_bind_upload(60 * 1024 * 1024)

    def _run_bind_upload(self, target_bytes: int):
        with tempfile.TemporaryDirectory() as tmp:
            engine = Engine(state_path=Path(tmp) / "core-state.json")
            payloads = PayloadUploads(engine)
            try:
                t_ser0 = time.perf_counter()
                text = owned_json_approx(target_bytes)
                t_ser = time.perf_counter() - t_ser0
                parts = [text[j:j + PART] for j in range(0, len(text), PART)]
                rid = f"stress-{target_bytes}"
                t_part0 = time.perf_counter()
                for index, part in enumerate(parts):
                    payloads.part({
                        "session_id": "s", "request_id": rid, "kind": "bind",
                        "index": index, "text": part,
                    })
                t_part = time.perf_counter() - t_part0
                staging = payloads.path.stat().st_size if payloads.path.exists() else 0
                t_commit0 = time.perf_counter()
                payloads.commit_bind({
                    "session_id": "s", "request_id": rid, "parts": len(parts),
                    "world_id": "w", "dimension": "minecraft:overworld", "anchor": [0, 80, 0],
                })
                t_commit = time.perf_counter() - t_commit0
                print(
                    f"TRANSFER_STRESS bytes={len(text)} parts={len(parts)} "
                    f"serialize_s={t_ser:.3f} part_s={t_part:.3f} commit_s={t_commit:.3f} "
                    f"staging={staging}"
                )
                self.assertGreaterEqual(len(engine.acknowledged), 1)
            finally:
                payloads.close()


if __name__ == "__main__":
    unittest.main()
