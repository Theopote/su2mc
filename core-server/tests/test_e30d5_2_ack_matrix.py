"""E30-D5.2 D5-09..12: ACK / ACK-NEXT lost-response and Core restart matrix."""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from su2mc_core.engine import Conflict, Engine, IDENTITY


def cube():
    return {
        "vertices": [
            [0, 0, 0], [1, 0, 0], [1, 1, 0], [0, 1, 0],
            [0, 0, 1], [1, 0, 1], [1, 1, 1], [0, 1, 1],
        ],
        "triangles": [
            [0, 2, 1], [0, 3, 2], [4, 5, 6], [4, 6, 7], [0, 1, 5], [0, 5, 4],
            [1, 2, 6], [1, 6, 5], [2, 3, 7], [2, 7, 6], [3, 0, 4], [3, 4, 7],
        ],
    }


class AckMatrixTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.engine = Engine(state_path=self.path)
        self.engine.bind({
            "session_id": "s",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        # Large desired so ack_next issues a follow-up batch.
        self.engine.ready = True
        self.engine.desired = {(x, 80, 0): "minecraft:stone" for x in range(1200)}
        self.engine.remaining = set(self.engine.desired)
        self.engine.dispatch_order.extend(sorted(self.engine.desired))

    def tearDown(self):
        self.tmp.cleanup()

    def test_d5_09_ack_durable_http_lost_idempotent(self):
        first = self.engine.batch("s")
        ack = {
            "session_id": "s",
            "batch_id": first["batch_id"],
            "results": ["ok"] * len(first["operations"]),
        }
        reply = self.engine.ack_next(ack)
        applied = self.engine.metrics.get("applied", 0)
        # Lost HTTP → client retries same ACK.
        again = self.engine.ack_next(ack)
        self.assertEqual(again["next"], reply["next"])
        self.assertEqual(self.engine.metrics.get("applied", 0), applied)

    def test_d5_10_ack_next_response_lost_keeps_next_batch(self):
        first = self.engine.batch("s")
        ack = {
            "session_id": "s",
            "batch_id": first["batch_id"],
            "results": ["ok"] * len(first["operations"]),
        }
        reply = self.engine.ack_next(ack)
        next_batch = reply["next"]
        self.assertEqual(next_batch.get("type"), "batch")
        # Lost ACK-NEXT response → retry returns same next identity.
        retry = self.engine.ack_next(ack)
        self.assertEqual(retry["next"]["batch_id"], next_batch["batch_id"])
        self.assertEqual(retry["next"]["operations"], next_batch["operations"])

    def test_d5_12_restart_with_inflight_preserves_batch(self):
        first = self.engine.batch("s")
        batch_id = first["batch_id"]
        self.assertIsNotNone(self.engine.inflight)
        restored = Engine(state_path=self.path)
        self.assertIsNotNone(restored.inflight)
        self.assertEqual(restored.inflight["batch_id"], batch_id)
        # ACK after restart converges without duplicate apply.
        restored.ack({
            "session_id": "s",
            "batch_id": batch_id,
            "results": ["ok"] * len(first["operations"]),
        })
        self.assertIsNone(restored.inflight)

    def test_d5_11_changed_ack_rejected_then_fresh_bind_ok(self):
        first = self.engine.batch("s")
        ack = {
            "session_id": "s",
            "batch_id": first["batch_id"],
            "results": ["ok"] * len(first["operations"]),
        }
        self.engine.ack_next(ack)
        with self.assertRaises(Conflict):
            self.engine.ack_next({**ack, "results": ["skipped"] * len(first["operations"])})
        # Rebind owned path still works on fresh engine.
        rebound = Engine(state_path=self.path)
        rebound.bind({
            "session_id": "s2",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "owned": [{"pos": [0, 80, 0], "block": "minecraft:stone"}],
        })
        self.assertEqual(rebound.binding["session_id"], "s2")


if __name__ == "__main__":
    unittest.main()
