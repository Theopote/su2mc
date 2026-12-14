"""E30-D5.3 D5-T02: repeatable long-run counters (bounded growth under steady load).

Reuses E30-C SimWorld / sample_resources. Default CI is a short loop; set
SU2MC_E30D53_STABILITY=long for a heavier run.
"""

from __future__ import annotations

import os
import sys
import tempfile
import threading
import unittest
from pathlib import Path

from su2mc_core.engine import Engine

_TESTS = Path(__file__).resolve().parent
if str(_TESTS) not in sys.path:
    sys.path.insert(0, str(_TESTS))

from scene_fixtures import box_mesh, translated  # noqa: E402
from test_e30c_long_sync import SimWorld, drain_with_world, sample_resources  # noqa: E402


def _scene(engine: Engine, request_id: str, *, base: int, tx: float, ty: float, tz: float,
           block: str = "minecraft:white_concrete", replace: bool = False,
           session: str = "session"):
    engine.scene({
        "session_id": session,
        "request_id": request_id,
        "base_revision": base,
        "replace": replace,
        "scale": 1,
        "origin": [0, 0, 0],
        "block": block,
        "meshes": {"cube": box_mesh(1.0)},
        "instances": {
            request_id: translated(tx, ty, tz, "cube"),
        },
        "deleted": [],
    })


class E30D53StabilityTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.engine = Engine(state_path=self.path)
        self.engine.bind({
            "session_id": "session",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        self.world = SimWorld()
        self.samples: list[dict] = []

    def tearDown(self):
        self.tmp.cleanup()

    def _snap(self, label: str, op_i: int):
        self.samples.append(sample_resources(self.engine, self.path, label, op_i))

    def test_d5_t02_steady_load_bounded_growth(self):
        heavy = os.environ.get("SU2MC_E30D53_STABILITY", "").lower() in ("1", "long", "yes")
        cycles = 24 if heavy else 8
        # Incremental sync waves
        _scene(self.engine, "base", base=0, tx=0, ty=0, tz=0, replace=True)
        drain_with_world(self.engine, "session", self.world)
        self._snap("after_base", 0)

        for i in range(1, cycles + 1):
            rev = self.engine.revision
            _scene(
                self.engine,
                f"wave-{i}",
                base=rev,
                tx=float(i % 4),
                ty=0,
                tz=float(i // 4),
                block="minecraft:orange_concrete" if i % 2 else "minecraft:white_concrete",
            )
            drain_with_world(self.engine, "session", self.world)
            if i % 2 == 0:
                # Pause / resume style: status poll only.
                _ = self.engine.status()
            if i % 3 == 0 and self.engine.acknowledged:
                pos = next(iter(self.engine.acknowledged))
                self.engine.undo({
                    "session_id": "session",
                    "positions": [list(pos)],
                    "epoch": int(self.engine.revoke_epoch),
                    "undo_id": f"undo-{i}",
                })
                drain_with_world(self.engine, "session", self.world)
            self._snap(f"wave-{i}", i)

        # Core restart mid-run
        mid = sample_resources(self.engine, self.path, "pre_restart", cycles)
        restored = Engine(state_path=self.path)
        restored.bind({
            "session_id": "session2",
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
        })
        world2 = SimWorld()
        # Re-seed desired via one incremental scene after rebind.
        _scene(
            restored, "post-restart", base=restored.revision, tx=2, ty=0, tz=2,
            replace=False, session="session2",
        )
        drain_with_world(restored, "session2", world2)
        after = sample_resources(restored, self.path, "post_restart", cycles + 1)
        self.samples.extend([mid, after])

        # Bounded growth: compare early steady samples vs late (not single-sample leak).
        early = self.samples[1:3]
        late = self.samples[-3:]
        self.assertTrue(early and late)

        def avg(key: str, rows: list[dict]) -> float:
            vals = [float(r.get(key) or 0) for r in rows]
            return sum(vals) / max(len(vals), 1)

        # Mesh / unit caches must not grow unboundedly vs early steady state.
        self.assertLessEqual(
            avg("mesh_geometry_hashes", late),
            max(avg("mesh_geometry_hashes", early) * 4 + 8, 32),
            "mesh_geometry_hashes unbounded growth",
        )
        self.assertLessEqual(
            avg("unit_cache", late),
            max(avg("unit_cache", early) * 4 + 8, 64),
            "instance unit cache unbounded growth",
        )
        self.assertLessEqual(
            avg("material_cache", late),
            max(avg("material_cache", early) * 4 + 16, 128),
            "material cache unbounded growth",
        )
        # WAL/snapshot should stay in the same order of magnitude across steady waves.
        early_wal = avg("wal_bytes", early)
        late_wal = avg("wal_bytes", late)
        if early_wal > 0:
            self.assertLessEqual(late_wal, early_wal * 20 + 1_000_000, "WAL growth unbounded")
        # Worker/thread count: no leaked non-daemon explosion from Core loops.
        alive = [t for t in threading.enumerate() if t.is_alive() and not t.daemon]
        self.assertLessEqual(len(alive), 8, f"too many non-daemon threads: {alive}")
        # Duplicate request / undo identity stays bounded.
        self.assertLessEqual(
            len(restored.processed_undo_ids),
            cycles + 4,
            "processed_undo_ids grew beyond expected cycle count",
        )
        # Pending dispatch must drain under steady load.
        self.assertEqual(len(restored.remaining), 0)
        self.assertIsNone(restored.inflight)


if __name__ == "__main__":
    unittest.main()
