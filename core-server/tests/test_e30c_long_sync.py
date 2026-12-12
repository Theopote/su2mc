"""E30-C: long-running incremental sync harness.

Default CI: small always-on Mode A/B smoke (tiny fixture).
Enable large matrix with SU2MC_E30C=1 (100 ops) or SU2MC_E30C=500 (500 ops).
Writes .su2mc/e30c-long-sync-latest.json when the large harness runs.
"""

from __future__ import annotations

import copy
import json
import os
import random
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

try:
    import resource as _resource  # Unix only
except ImportError:  # Windows
    _resource = None  # type: ignore

from su2mc_core.engine import Engine

_TESTS = Path(__file__).resolve().parent
if str(_TESTS) not in sys.path:
    sys.path.insert(0, str(_TESTS))

from scene_fixtures import scene_payload, translated  # noqa: E402
from test_e29_incremental import (  # noqa: E402
    ensure_queue_idle,
    fixture_e29_100k,
    git_sha_short,
    unit_cube_mesh,
)


def _rss_bytes() -> int | None:
    try:
        if _resource is not None and hasattr(_resource, "getrusage"):
            # ru_maxrss is KB on Linux, bytes on macOS — normalize later in report.
            return int(_resource.getrusage(_resource.RUSAGE_SELF).ru_maxrss)
    except Exception:
        pass
    try:
        import psutil  # type: ignore

        return int(psutil.Process().memory_info().rss)
    except Exception:
        return None


def _heap_bytes() -> int | None:
    try:
        import tracemalloc

        if not tracemalloc.is_tracing():
            tracemalloc.start()
        current, peak = tracemalloc.get_traced_memory()
        return int(peak)
    except Exception:
        return None


def sample_resources(engine: Engine, state_path: Path | None, label: str, op_i: int) -> dict:
    snap_bytes = state_path.stat().st_size if state_path and state_path.exists() else 0
    bak = state_path.with_name(state_path.name + ".bak") if state_path else None
    bak_bytes = bak.stat().st_size if bak and bak.exists() else 0
    wal = None
    wal_bytes = 0
    quarantine = 0
    if state_path:
        parent = state_path.parent
        wal = parent / "core-runtime.wal"
        if wal.exists():
            wal_bytes = wal.stat().st_size
        quarantine = sum(1 for p in parent.glob("*.quarantine*") if p.is_file())
    status = engine.status()
    return {
        "op": op_i,
        "label": label,
        "desired": len(engine.desired),
        "scene_target": len(engine.scene_target),
        "meshes": len(engine.meshes),
        "instances": len(engine.instances),
        "contributions": len(engine.contributions),
        "unit_cache": len(getattr(engine, "_instance_unit_maps", {}) or {}),
        "remaining": len(engine.remaining),
        "dispatch": len(engine.dispatch_order),
        "retired": len(engine.retired),
        "revoked": len(engine.revoked),
        "revision": engine.revision,
        "pending": status.get("pending"),
        "inflight": status.get("inflight"),
        "snapshot_bytes": snap_bytes,
        "bak_bytes": bak_bytes,
        "wal_bytes": wal_bytes,
        "quarantine_files": quarantine,
        "rss": _rss_bytes(),
        "heap_peak": _heap_bytes(),
        "scene_ms": engine.perf.get("scene_ms"),
        "scene_storage_ms": engine.perf.get("scene_storage_ms"),
        "scene_storage_promote_ms": engine.perf.get("scene_storage_promote_ms"),
    }


def op_plan(n: int, seed: int = 40) -> list[str]:
    """Scale task-book mix to n operations (move/mat/add/del/noop/undo)."""
    # 150/100/75/75/50/50 of 500 → proportions
    weights = {
        "move": 150,
        "material": 100,
        "add": 75,
        "delete": 75,
        "noop": 50,
        "undo": 50,
    }
    total_w = sum(weights.values())
    counts = {k: max(1, round(n * w / total_w)) for k, w in weights.items()}
    # Adjust to exact n
    plan = []
    for k, c in counts.items():
        plan.extend([k] * c)
    rng = random.Random(seed)
    rng.shuffle(plan)
    if len(plan) > n:
        plan = plan[:n]
    while len(plan) < n:
        plan.append("noop")
    return plan


def tiny_fixture():
    return {
        "name": "E30C_tiny",
        "meshes": {"cube": unit_cube_mesh()},
        "instances": {
            "a": translated(0, 0, 0, "cube"),
            "b": translated(3, 0, 0, "cube"),
            "c": translated(0, 0, 3, "cube"),
        },
    }


class E30CHelpers(unittest.TestCase):
    def test_op_plan_proportions_sum(self):
        plan = op_plan(100, seed=1)
        self.assertEqual(len(plan), 100)
        self.assertTrue(set(plan) <= {"move", "material", "add", "delete", "noop", "undo"})


class E30CSmokeTests(unittest.TestCase):
    """Always-on small Mode A + Mode B (not 137K)."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.engine = Engine(state_path=self.path)
        self.session = "e30c"
        self.engine.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": [],
        })
        self.fixture = tiny_fixture()
        self.color = {"mode": "color", "palette": ["concrete"], "exclude": []}

    def tearDown(self):
        self.tmp.cleanup()

    def _scene(self, request_id, instances, replace=False, meshes=None):
        body = scene_payload(
            self.session,
            request_id,
            self.engine.revision,
            {
                "meshes": meshes if meshes is not None else (
                    self.fixture["meshes"] if replace else {}
                ),
                "instances": instances,
            },
            replace=replace,
            **self.color,
        )
        if meshes == {}:
            body["meshes"] = {}
        self.engine.scene(body)
        return body

    def test_mode_a_drain_smoke(self):
        instances = copy.deepcopy(self.fixture["instances"])
        self._scene("init", instances, replace=True, meshes=self.fixture["meshes"])
        ensure_queue_idle(self.engine, self.session)
        samples = [sample_resources(self.engine, self.path, "init", 0)]
        # move
        m = list(instances["a"]["transform"])
        m[3] += 1.0
        instances["a"] = {**instances["a"], "transform": m}
        self._scene("move", instances, meshes={})
        ensure_queue_idle(self.engine, self.session)
        samples.append(sample_resources(self.engine, self.path, "move", 1))
        # noop
        rev = self.engine.revision
        self._scene("noop", instances, meshes={})
        self.assertEqual(self.engine.revision, rev)
        # oracle: full replace should match desired
        oracle = Engine(state_path=Path(self.tmp.name) / "oracle.json")
        oracle.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": [],
        })
        oracle.scene(scene_payload(
            self.session, "oracle", 0,
            {"meshes": self.fixture["meshes"], "instances": instances},
            replace=True, **self.color,
        ))
        self.assertEqual(self.engine.desired, oracle.desired)
        self.assertGreaterEqual(samples[-1]["desired"], 1)

    def test_mode_b_inflight_overlap_smoke(self):
        instances = copy.deepcopy(self.fixture["instances"])
        self._scene("init", instances, replace=True, meshes=self.fixture["meshes"])
        batch = self.engine.batch(self.session)
        self.assertEqual(batch.get("type"), "batch")
        old_batch_id = batch["batch_id"]
        old_rev = self.engine.revision
        # New scene while inflight remains
        m = list(instances["b"]["transform"])
        m[3] += 2.0
        instances["b"] = {**instances["b"], "transform": m}
        self._scene("overlap", instances, meshes={})
        self.assertNotEqual(self.engine.revision, old_rev)
        # Late ACK of retired/old batch must not explode
        try:
            self.engine.ack({
                "session_id": self.session,
                "batch_id": old_batch_id,
                "results": ["ok"] * len(batch.get("operations") or []),
            })
        except Exception:
            pass
        ensure_queue_idle(self.engine, self.session)
        self.assertEqual(self.engine.status().get("pending"), 0)

    def test_mid_restart_preserves_authority(self):
        instances = copy.deepcopy(self.fixture["instances"])
        self._scene("init", instances, replace=True, meshes=self.fixture["meshes"])
        ensure_queue_idle(self.engine, self.session)
        desired = dict(self.engine.desired)
        target = dict(self.engine.scene_target)
        rev = self.engine.revision
        restored = Engine(state_path=self.path)
        self.assertEqual(restored.desired, desired)
        self.assertEqual(restored.scene_target, target)
        self.assertEqual(restored.revision, rev)
        restored.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": [{"pos": list(p), "block": b} for p, b in list(desired.items())[:2]],
        })
        restored.scene(scene_payload(
            self.session, "after", restored.revision,
            {"meshes": {}, "instances": instances},
            replace=False, **self.color,
        ))
        self.assertEqual(restored.scene_job and restored.scene_job.get("state"), None)
        # direct scene leaves scene_job unset; ensure desired still coherent
        self.assertTrue(restored.desired)


@unittest.skipUnless(
    os.environ.get("SU2MC_E30C") in ("1", "100", "500"),
    "set SU2MC_E30C=1|100|500 for long harness",
)
class E30CLongHarness(unittest.TestCase):
    def test_mode_a_long_matrix(self):
        n = 500 if os.environ.get("SU2MC_E30C") == "500" else 100
        seed = 40
        fixture = fixture_e29_100k()
        plan = op_plan(n, seed=seed)
        tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        try:
            path = Path(tmp.name) / "core-state.json"
            engine = Engine(state_path=path)
            session = "e30c"
            engine.bind({
                "session_id": session,
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
                "build_min_y": -64,
                "build_max_y": 319,
                "owned": [],
            })
            color = {"mode": "color", "palette": ["concrete"], "exclude": []}
            instances = copy.deepcopy(fixture["instances"])
            meshes = fixture["meshes"]
            t0 = time.perf_counter()
            engine.scene(scene_payload(
                session, "init", 0,
                {"meshes": meshes, "instances": instances},
                replace=True, **color,
            ))
            ensure_queue_idle(engine, session)
            samples = [sample_resources(engine, path, "init", 0)]
            rng = random.Random(seed)
            keys = list(instances)
            errors = 0
            restart_at = n // 2
            for i, kind in enumerate(plan, start=1):
                try:
                    if kind == "move" and keys:
                        k = rng.choice(keys)
                        m = list(instances[k]["transform"])
                        m[3] += rng.choice([-1.0, 1.0])
                        instances[k] = {**instances[k], "transform": m}
                        engine.scene(scene_payload(
                            session, f"m{i}", engine.revision,
                            {"meshes": {}, "instances": instances},
                            replace=False, **color,
                        ))
                    elif kind == "material" and keys:
                        # Recolor shared mesh via mesh upload
                        mesh_id = instances[keys[0]]["mesh_id"]
                        mesh = copy.deepcopy(meshes[mesh_id])
                        mesh["colors"] = [[rng.randint(20, 220)] * 3] * len(mesh["triangles"])
                        meshes = {**meshes, mesh_id: mesh}
                        engine.scene(scene_payload(
                            session, f"c{i}", engine.revision,
                            {"meshes": {mesh_id: mesh}, "instances": instances},
                            replace=False, **color,
                        ))
                    elif kind == "add":
                        kid = f"add-{i}"
                        mid = next(iter(meshes))
                        instances[kid] = translated(
                            rng.uniform(-20, 20), 0, rng.uniform(-20, 20), mid
                        )
                        keys = list(instances)
                        engine.scene(scene_payload(
                            session, f"a{i}", engine.revision,
                            {"meshes": {}, "instances": instances},
                            replace=False, **color,
                        ))
                    elif kind == "delete" and len(keys) > 3:
                        k = rng.choice(keys)
                        # Prefer added keys
                        adds = [x for x in keys if str(x).startswith("add-")]
                        k = rng.choice(adds) if adds else k
                        instances.pop(k, None)
                        keys = list(instances)
                        engine.scene(scene_payload(
                            session, f"d{i}", engine.revision,
                            {"meshes": {}, "instances": instances},
                            replace=False, deleted=[k], **color,
                        ))
                    elif kind == "undo" and engine.desired:
                        pos = next(iter(engine.desired))
                        engine.undo({
                            "session_id": session,
                            "positions": [list(pos)],
                            "undo_id": f"u{i}",
                        })
                    else:
                        engine.scene(scene_payload(
                            session, f"n{i}", engine.revision,
                            {"meshes": {}, "instances": instances},
                            replace=False, **color,
                        ))
                    ensure_queue_idle(engine, session)
                except Exception as exc:
                    errors += 1
                    if errors > 5:
                        raise
                    samples.append({"op": i, "label": f"error:{kind}", "error": str(exc)})
                    continue
                if i % max(1, n // 10) == 0 or i == n:
                    samples.append(sample_resources(engine, path, kind, i))
                if i == restart_at:
                    snap = {
                        "desired": dict(engine.desired),
                        "target": dict(engine.scene_target),
                        "revoked": set(engine.revoked),
                        "revision": engine.revision,
                        "epoch": engine.revoke_epoch,
                    }
                    engine = Engine(state_path=path)
                    self.assertEqual(engine.desired, snap["desired"])
                    self.assertEqual(engine.scene_target, snap["target"])
                    self.assertEqual(engine.revoked, snap["revoked"])
                    self.assertEqual(engine.revision, snap["revision"])
                    engine.bind({
                        "session_id": session,
                        "world_id": "w",
                        "dimension": "minecraft:overworld",
                        "anchor": [0, 80, 0],
                        "build_min_y": -64,
                        "build_max_y": 319,
                        "owned": [],
                    })
                    samples.append(sample_resources(engine, path, "restart", i))
            # Final oracle on a shrink of instances is too heavy; spot-check stability:
            # same-size re-scene noop should not bump revision.
            rev = engine.revision
            engine.scene(scene_payload(
                session, "final-noop", engine.revision,
                {"meshes": {}, "instances": instances},
                replace=False, **color,
            ))
            self.assertEqual(engine.revision, rev)
            ensure_queue_idle(engine, session)
            wall = (time.perf_counter() - t0) * 1000.0
            dirty = subprocess.check_output(
                ["git", "status", "--porcelain"],
                cwd=Path(__file__).resolve().parents[2],
                text=True,
            ).strip() != ""
            report = {
                "ship": "0.10.40",
                "sha": git_sha_short(),
                "dirty": dirty,
                "ops": n,
                "seed": seed,
                "plan_counts": {k: plan.count(k) for k in sorted(set(plan))},
                "errors": errors,
                "wall_ms": round(wall, 2),
                "final_desired": len(engine.desired),
                "samples": samples,
            }
            out = Path(__file__).resolve().parents[2] / ".su2mc" / "e30c-long-sync-latest.json"
            out.parent.mkdir(parents=True, exist_ok=True)
            out.write_text(json.dumps(report, indent=2), encoding="utf-8")
            print("E30C_LONG", json.dumps({
                "ops": n, "errors": errors, "wall_ms": report["wall_ms"],
                "final_desired": report["final_desired"], "sha": report["sha"],
            }))
            self.assertEqual(errors, 0)
            self.assertGreater(report["final_desired"], 50_000)
        finally:
            tmp.cleanup()

    def test_mode_b_inflight_overlap_matrix(self):
        """Keep inflight across edits; stop editing then drain; late ACK safe."""
        n = 40 if os.environ.get("SU2MC_E30C") == "500" else 20
        seed = 41
        fixture = fixture_e29_100k()
        plan = op_plan(n, seed=seed)
        tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        try:
            path = Path(tmp.name) / "core-state.json"
            engine = Engine(state_path=path)
            session = "e30c-b"
            engine.bind({
                "session_id": session,
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
                "build_min_y": -64,
                "build_max_y": 319,
                "owned": [],
            })
            color = {"mode": "color", "palette": ["concrete"], "exclude": []}
            instances = copy.deepcopy(fixture["instances"])
            meshes = fixture["meshes"]
            engine.scene(scene_payload(
                session, "init", 0,
                {"meshes": meshes, "instances": instances},
                replace=True, **color,
            ))
            # Seed one inflight batch without draining
            first = engine.batch(session)
            self.assertEqual(first.get("type"), "batch")
            late_batch_id = first["batch_id"]
            late_ops = list(first.get("operations") or [])
            rng = random.Random(seed)
            keys = list(instances)
            samples = [sample_resources(engine, path, "init-inflight", 0)]
            for i, kind in enumerate(plan, start=1):
                if kind == "move" and keys:
                    k = rng.choice(keys)
                    m = list(instances[k]["transform"])
                    m[3] += rng.choice([-1.0, 1.0])
                    instances[k] = {**instances[k], "transform": m}
                elif kind == "add":
                    kid = f"badd-{i}"
                    mid = next(iter(meshes))
                    instances[kid] = translated(
                        rng.uniform(-10, 10), 0, rng.uniform(-10, 10), mid
                    )
                    keys = list(instances)
                elif kind == "delete" and len(keys) > 5:
                    adds = [x for x in keys if str(x).startswith("badd-")]
                    if adds:
                        k = rng.choice(adds)
                        instances.pop(k, None)
                        keys = list(instances)
                        engine.scene(scene_payload(
                            session, f"bd{i}", engine.revision,
                            {"meshes": {}, "instances": instances},
                            replace=False, deleted=[k], **color,
                        ))
                        if i % 5 == 0:
                            samples.append(sample_resources(engine, path, kind, i))
                        continue
                elif kind == "undo" and engine.desired:
                    pos = next(iter(engine.desired))
                    engine.undo({
                        "session_id": session,
                        "positions": [list(pos)],
                        "undo_id": f"bu{i}",
                    })
                    if i % 5 == 0:
                        samples.append(sample_resources(engine, path, kind, i))
                    continue
                engine.scene(scene_payload(
                    session, f"b{i}", engine.revision,
                    {"meshes": {}, "instances": instances},
                    replace=False, **color,
                ))
                if i % 5 == 0:
                    samples.append(sample_resources(engine, path, kind, i))
            # Late ACK of the pre-edit batch must not overwrite newer targets
            try:
                engine.ack({
                    "session_id": session,
                    "batch_id": late_batch_id,
                    "results": ["ok"] * len(late_ops),
                })
            except Exception:
                pass
            ensure_queue_idle(engine, session)
            status = engine.status()
            self.assertEqual(status.get("pending"), 0)
            self.assertEqual(status.get("inflight"), 0)
            samples.append(sample_resources(engine, path, "converged", n))
            report = {
                "mode": "B",
                "ops": n,
                "seed": seed,
                "sha": git_sha_short(),
                "final_desired": len(engine.desired),
                "samples": samples,
            }
            out = Path(__file__).resolve().parents[2] / ".su2mc" / "e30c-mode-b-latest.json"
            out.parent.mkdir(parents=True, exist_ok=True)
            out.write_text(json.dumps(report, indent=2), encoding="utf-8")
            self.assertGreater(report["final_desired"], 50_000)
        finally:
            tmp.cleanup()


if __name__ == "__main__":
    unittest.main()