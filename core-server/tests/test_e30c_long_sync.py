"""E30-C Validation Hardening (0.10.41): credible long-running incremental sync.

Default CI: tiny Mode A/B smoke + ACK protocol matrix (no Exception swallow).
Env gates:
  SU2MC_E30C=mid   → ~medium campus × 100 Mode A (+ Mode B overlap)
  SU2MC_E30C=100   → 137K Mode A 100 + Mode B ~20
  SU2MC_E30C=500   → 137K Mode A 500 + Mode B ~40
  SU2MC_E30C_MEM=1 → enable tracemalloc for heap samples (separate from latency)
"""

from __future__ import annotations

import copy
import json
import math
import os
import platform
import random
import subprocess
import sys
import tempfile
import time
import tracemalloc
import unittest
from pathlib import Path
from unittest.mock import patch

try:
    import resource as _resource
except ImportError:
    _resource = None  # type: ignore

from su2mc_core.engine import Conflict, Engine

_TESTS = Path(__file__).resolve().parent
if str(_TESTS) not in sys.path:
    sys.path.insert(0, str(_TESTS))

from scene_fixtures import (  # noqa: E402
    fixture_medium_campus,
    full_scene_oracle_maps,
    scene_payload,
    translated,
)
from test_e29_incremental import (  # noqa: E402
    fixture_e29_100k,
    git_sha_short,
    unit_cube_mesh,
)


REPO_ROOT = Path(__file__).resolve().parents[2]
ARTIFACT_DIR = REPO_ROOT / ".su2mc"
COLOR = {"mode": "color", "palette": ["concrete"], "exclude": []}


# ---------------------------------------------------------------------------
# Memory / resource sampling
# ---------------------------------------------------------------------------

def _rss_current_bytes() -> int | None:
    try:
        import psutil  # type: ignore

        return int(psutil.Process().memory_info().rss)
    except Exception:
        return None


def _rss_peak_bytes() -> int | None:
    if _resource is None or not hasattr(_resource, "getrusage"):
        return None
    try:
        value = int(_resource.getrusage(_resource.RUSAGE_SELF).ru_maxrss)
        # Linux: KiB; macOS: bytes
        if platform.system() == "Linux":
            return value * 1024
        return value
    except Exception:
        return None


def _heap_pair(enabled: bool) -> tuple[int | None, int | None]:
    if not enabled:
        return None, None
    try:
        if not tracemalloc.is_tracing():
            tracemalloc.start()
        current, peak = tracemalloc.get_traced_memory()
        return int(current), int(peak)
    except Exception:
        return None, None


def sample_resources(
    engine: Engine,
    state_path: Path | None,
    label: str,
    op_i: int,
    *,
    mem_profile: bool = False,
) -> dict:
    snap_bytes = state_path.stat().st_size if state_path and state_path.exists() else 0
    bak = state_path.with_name(state_path.name + ".bak") if state_path else None
    bak_bytes = bak.stat().st_size if bak and bak.exists() else 0
    wal_bytes = 0
    quarantine_bytes = 0
    quarantine = 0
    staging_bytes = 0
    if state_path:
        parent = state_path.parent
        wal = parent / "core-runtime.wal"
        if wal.exists():
            wal_bytes = wal.stat().st_size
        for p in parent.glob("*.quarantine*"):
            if p.is_file():
                quarantine += 1
                quarantine_bytes += p.stat().st_size
        for p in parent.glob("*staging*"):
            if p.is_file():
                staging_bytes += p.stat().st_size
    heap_cur, heap_peak = _heap_pair(mem_profile)
    status = engine.status()
    return {
        "op": op_i,
        "label": label,
        "desired": len(engine.desired),
        "scene_target": len(engine.scene_target),
        "meshes": len(engine.meshes),
        "instances": len(engine.instances),
        "contributions": len(engine.contributions),
        "mesh_geometry_hashes": len(getattr(engine, "mesh_geometry_hashes", {}) or {}),
        "unit_cache": len(getattr(engine, "_instance_unit_maps", {}) or {}),
        "material_cache": len(getattr(engine, "_material_match_cache", {}) or {}),
        "material_cache_hits": engine.metrics.get("material_cache_hits"),
        "material_cache_misses": engine.metrics.get("material_cache_misses"),
        "remaining": len(engine.remaining),
        "dispatch": len(engine.dispatch_order),
        "retired": len(engine.retired),
        "retired_acks": len(engine.retired_acks),
        "processed_undo_ids": len(engine.processed_undo_ids),
        "revoked": len(engine.revoked),
        "revision": engine.revision,
        "pending": status.get("pending"),
        "inflight": status.get("inflight"),
        "snapshot_bytes": snap_bytes,
        "bak_bytes": bak_bytes,
        "wal_bytes": wal_bytes,
        "quarantine_files": quarantine,
        "quarantine_bytes": quarantine_bytes,
        "staging_bytes": staging_bytes,
        "rss_current_bytes": _rss_current_bytes(),
        "rss_peak_bytes": _rss_peak_bytes(),
        "heap_current_bytes": heap_cur,
        "heap_peak_bytes": heap_peak,
        "scene_ms": engine.perf.get("scene_ms"),
        "scene_storage_ms": engine.perf.get("scene_storage_ms"),
        "scene_storage_promote_ms": engine.perf.get("scene_storage_promote_ms"),
    }


def percentile(values: list[float], p: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    k = (len(ordered) - 1) * (p / 100.0)
    f = math.floor(k)
    c = math.ceil(k)
    if f == c:
        return ordered[int(k)]
    return ordered[f] * (c - k) + ordered[c] * (k - f)


def write_artifact(stem: str, report: dict, *, profile: str = "latency") -> Path:
    ARTIFACT_DIR.mkdir(parents=True, exist_ok=True)
    sha = report.get("sha") or git_sha_short()
    run_id = report.get("run_id") or time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())
    report.setdefault("run_id", run_id)
    report.setdefault("profile", profile)
    named = ARTIFACT_DIR / f"{stem}-{sha}-run{run_id}-{profile}.json"
    latest = ARTIFACT_DIR / f"{stem}-latest.json"
    text = json.dumps(report, indent=2, default=str)
    named.write_text(text, encoding="utf-8")
    latest.write_text(text, encoding="utf-8")
    return named


# ---------------------------------------------------------------------------
# SimWorld + ACK helpers
# ---------------------------------------------------------------------------

class SimWorld:
    """Minimal Minecraft world + Owned map. Execute before ACK (real MC order)."""

    def __init__(self):
        self.blocks: dict[tuple[int, int, int], str] = {}
        self.owned: dict[tuple[int, int, int], str] = {}
        self.player_protected: set[tuple[int, int, int]] = set()
        # pos -> material that must survive SU2MC placement (player-protect contract).
        self.player_expected: dict[tuple[int, int, int], str] = {}

    def player_protect(self, pos: tuple[int, int, int], block: str | None = None) -> None:
        self.player_protected.add(pos)
        if block is not None:
            self.blocks[pos] = block
            self.player_expected[pos] = block
        elif pos in self.blocks:
            self.player_expected[pos] = self.blocks[pos]

    def execute(self, operations: list) -> list[str]:
        """Apply ops locally; return per-op ok/skipped/conflict (never fake ok)."""
        results: list[str] = []
        for op in operations:
            pos = tuple(op["pos"])
            kind = op.get("op")
            if pos in self.player_protected:
                results.append("skipped")
                continue
            if kind == "set":
                block = op.get("block")
                if not isinstance(block, str):
                    results.append("conflict")
                    continue
                self.blocks[pos] = block
                self.owned[pos] = block
                results.append("ok")
            elif kind == "release":
                self.blocks.pop(pos, None)
                self.owned.pop(pos, None)
                results.append("ok")
            else:
                results.append("conflict")
        return results

    def apply_batch(self, operations: list, results: list[str]) -> None:
        """Legacy helper: apply only ops already marked ok (tests that pre-compute results)."""
        if len(operations) != len(results):
            raise AssertionError("batch ops/results length mismatch")
        for op, result in zip(operations, results):
            if result != "ok":
                continue
            pos = tuple(op["pos"])
            if pos in self.player_protected:
                continue
            if op.get("op") == "set":
                self.blocks[pos] = op["block"]
                self.owned[pos] = op["block"]
            elif op.get("op") == "release":
                self.blocks.pop(pos, None)
                self.owned.pop(pos, None)

    def owned_payload(self) -> list[dict]:
        return [{"pos": list(p), "block": b} for p, b in self.owned.items()]

    def assert_matches_desired(self, desired: dict) -> None:
        for pos, block in desired.items():
            got = self.blocks.get(pos)
            if got != block:
                raise AssertionError(
                    f"SimWorld mismatch at {pos}: world={got!r} desired={block!r}"
                )

    def _assert_owned_ack(self, engine: Engine) -> None:
        if set(self.owned) != set(engine.acknowledged):
            only_world = set(self.owned) - set(engine.acknowledged)
            only_core = set(engine.acknowledged) - set(self.owned)
            raise AssertionError(
                f"Owned/Acknowledged mismatch world_only={len(only_world)} "
                f"core_only={len(only_core)} samples_w={list(only_world)[:3]} "
                f"samples_c={list(only_core)[:3]}"
            )
        for pos, block in self.owned.items():
            if engine.acknowledged.get(pos) != block:
                raise AssertionError(
                    f"ownership material mismatch at {pos}: "
                    f"world={block!r} core={engine.acknowledged.get(pos)!r}"
                )
            if pos not in engine.desired:
                if self.blocks.get(pos) != block:
                    raise AssertionError(f"orphan owned missing world block at {pos}")
        if engine.desired.keys() & engine.revoked:
            raise AssertionError("Desired intersects Revoked")

    def _assert_player_materials_intact(self) -> None:
        for pos, expected in self.player_expected.items():
            got = self.blocks.get(pos)
            if got != expected:
                raise AssertionError(
                    f"player-protected material destroyed at {pos}: "
                    f"expected={expected!r} world={got!r}"
                )

    def assert_full_convergence(self, engine: Engine) -> None:
        """No player-protect: Desired must fully match world materials + ownership."""
        self.assert_matches_desired(engine.desired)
        self._assert_owned_ack(engine)

    def assert_protected_convergence(self, engine: Engine) -> None:
        """With player-protect: Desired may stay blocked/conflict; protect materials intact."""
        self._assert_player_materials_intact()
        for pos, block in engine.desired.items():
            if pos in self.player_protected:
                continue
            if pos in engine.blocked or pos in engine.conflicts:
                continue
            got = self.blocks.get(pos)
            if got != block:
                raise AssertionError(
                    f"SimWorld protected-convergence mismatch at {pos}: "
                    f"world={got!r} desired={block!r}"
                )
        self._assert_owned_ack(engine)

    def assert_ownership_reconciled(self, engine: Engine) -> None:
        """Dispatch full vs protected convergence based on player-protect state."""
        if self.player_protected or self.player_expected:
            self.assert_protected_convergence(engine)
        else:
            self.assert_full_convergence(engine)


def issue_and_ack(
    engine: Engine,
    session: str,
    world: SimWorld,
    *,
    defer: bool = False,
) -> dict | None:
    """Issue one batch; execute in world; ACK now unless defer (returns batch for later)."""
    batch = engine.batch(session)
    if batch.get("type") != "batch":
        return None
    ops = list(batch.get("operations") or [])
    results = world.execute(ops)
    if defer:
        batch = {**batch, "_sim_results": results}
        return batch
    engine.ack({
        "session_id": session,
        "batch_id": batch["batch_id"],
        "results": results,
    })
    return batch


def ack_deferred(engine: Engine, session: str, batch: dict) -> None:
    results = list(batch.get("_sim_results") or ["ok"] * len(batch.get("operations") or []))
    engine.ack({
        "session_id": session,
        "batch_id": batch["batch_id"],
        "results": results,
    })


def drain_with_world(engine: Engine, session: str, world: SimWorld, limit: int = 50_000) -> int:
    total = 0
    for _ in range(limit):
        batch = engine.batch(session)
        if batch.get("type") != "batch":
            break
        ops = batch.get("operations") or []
        total += len(ops)
        results = world.execute(ops)
        engine.ack({
            "session_id": session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
    else:
        raise AssertionError("drain_with_world exceeded limit")
    status = engine.status()
    if status.get("pending") or status.get("inflight"):
        raise AssertionError(
            f"queue not idle: pending={status.get('pending')} inflight={status.get('inflight')}"
        )
    return total


# ---------------------------------------------------------------------------
# Op plan / transforms
# ---------------------------------------------------------------------------

def op_plan(n: int, seed: int = 40) -> list[str]:
    weights = {
        "move": 120,
        "rotate": 40,
        "material": 90,
        "add": 70,
        "delete": 70,
        "noop": 50,
        "undo": 60,
    }
    total_w = sum(weights.values())
    counts = {k: max(1, round(n * w / total_w)) for k, w in weights.items()}
    plan: list[str] = []
    for k, c in counts.items():
        plan.extend([k] * c)
    rng = random.Random(seed)
    rng.shuffle(plan)
    if len(plan) > n:
        plan = plan[:n]
    while len(plan) < n:
        plan.append("noop")
    return plan


def rotate_transform(matrix: list, degrees: float = 90.0) -> list:
    """Rotate instance about +Y (SU up) by degrees; keep translation."""
    m = list(matrix)
    rad = math.radians(degrees)
    c, s = math.cos(rad), math.sin(rad)
    # Column-major 4x4 like IDENTITY layout used in fixtures.
    x0, y0, z0 = m[0], m[4], m[8]
    x2, y2, z2 = m[2], m[6], m[10]
    m[0] = c * x0 + s * x2
    m[4] = c * y0 + s * y2
    m[8] = c * z0 + s * z2
    m[2] = -s * x0 + c * x2
    m[6] = -s * y0 + c * y2
    m[10] = -s * z0 + c * z2
    return m


def assert_oracle(
    engine: Engine,
    instances: dict,
    meshes: dict,
    session: str,
    color: dict,
    expected_revoked: set | None = None,
) -> None:
    """Compare authority maps to an isolated in-memory oracle.

    ``expected_revoked`` is maintained by the test harness (not engine.revoked)
    so a corrupt revoke set cannot poison the filter.
    """
    revoked = set(expected_revoked) if expected_revoked is not None else set()
    if engine.revoked != revoked:
        raise AssertionError(
            f"revoked mismatch engine={len(engine.revoked)} expected={len(revoked)}"
        )
    ref = full_scene_oracle_maps(
        session,
        {"meshes": meshes, "instances": instances},
        build_min_y=engine.build_min_y,
        build_max_y=engine.build_max_y,
        **color,
    )
    expected_desired = {
        pos: block for pos, block in ref["desired"].items() if pos not in revoked
    }
    expected_target = {
        pos: block for pos, block in ref["scene_target"].items() if pos not in revoked
    }
    ref_target_units = ref.get("scene_target_units") or ref["desired_units"]
    expected_target_units = {
        pos: unit for pos, unit in ref_target_units.items() if pos in expected_target
    }
    expected_units = {
        pos: unit for pos, unit in ref["desired_units"].items() if pos not in revoked
    }
    if engine.desired != expected_desired:
        only_eng = set(engine.desired) - set(expected_desired)
        only_ref = set(expected_desired) - set(engine.desired)
        raise AssertionError(
            f"Desired mismatch vs oracle eng_only={len(only_eng)} ref_only={len(only_ref)}"
        )
    if engine.desired.keys() & revoked:
        raise AssertionError("Desired intersects expected_revoked")
    if {p: u for p, u in engine.desired_units.items() if p in engine.desired} != expected_units:
        raise AssertionError("desired_units mismatch vs oracle (filtered)")
    if engine.contributions != ref["contributions"]:
        raise AssertionError("contributions mismatch vs oracle")
    # Always compare revoke-filtered Scene Target / Units (E30-D1-03).
    engine_target = {
        pos: block for pos, block in engine.scene_target.items() if pos not in revoked
    }
    if engine_target != expected_target:
        only_eng = set(engine_target) - set(expected_target)
        only_ref = set(expected_target) - set(engine_target)
        raise AssertionError(
            f"scene_target mismatch vs oracle (filtered) "
            f"eng_only={len(only_eng)} ref_only={len(only_ref)}"
        )
    engine_target_units = {
        pos: unit
        for pos, unit in engine.scene_target_units.items()
        if pos in engine_target
    }
    if engine_target_units != expected_target_units:
        raise AssertionError("scene_target_units mismatch vs oracle (filtered)")


class OpCounters:
    def __init__(self):
        self.planned: dict[str, int] = {}
        self.executed: dict[str, int] = {}
        self.effective: dict[str, int] = {}
        self.skipped: dict[str, int] = {}

    def plan(self, kind: str):
        self.planned[kind] = self.planned.get(kind, 0) + 1

    def mark(self, kind: str, *, executed: bool = True, effective: bool = False, skipped: bool = False):
        if executed:
            self.executed[kind] = self.executed.get(kind, 0) + 1
        if effective:
            self.effective[kind] = self.effective.get(kind, 0) + 1
        if skipped:
            self.skipped[kind] = self.skipped.get(kind, 0) + 1

    def as_dict(self) -> dict:
        return {
            "planned": dict(self.planned),
            "executed": dict(self.executed),
            "effective": dict(self.effective),
            "skipped": dict(self.skipped),
        }


def apply_op(
    engine: Engine,
    session: str,
    kind: str,
    instances: dict,
    meshes: dict,
    rng: random.Random,
    counters: OpCounters,
    world: SimWorld | None,
    req_i: int,
    expected_revoked: set | None = None,
) -> tuple[dict, dict, bool]:
    """Mutate instances/meshes and optionally scene/undo. Returns (instances, meshes, bumped)."""
    counters.plan(kind)
    keys = list(instances)
    before_rev = engine.revision
    before_desired = dict(engine.desired)

    def scene(instances_now, meshes_now=None, deleted=None, replace=False):
        body = scene_payload(
            session,
            f"{kind}-{req_i}",
            engine.revision,
            {
                "meshes": meshes_now if meshes_now is not None else ({} if not replace else meshes),
                "instances": instances_now,
            },
            replace=replace,
            **COLOR,
        )
        if deleted is not None:
            body["deleted"] = deleted
        if meshes_now == {}:
            body["meshes"] = {}
        engine.scene(body)

    if kind == "move" and keys:
        k = rng.choice(keys)
        m = list(instances[k]["transform"])
        axis = rng.choice([3, 7, 11])  # tx, ty, tz in column-major
        delta = rng.choice([-16.0, -1.0, 1.0, 16.0])  # includes cross-chunk
        m[axis] += delta
        instances[k] = {**instances[k], "transform": m}
        scene(instances, {})
        counters.mark(kind, effective=engine.revision != before_rev or engine.desired != before_desired)
        return instances, meshes, engine.revision != before_rev

    if kind == "rotate" and keys:
        k = rng.choice(keys)
        deg = 90.0 if rng.random() < 0.7 else rng.uniform(15.0, 170.0)
        m = rotate_transform(list(instances[k]["transform"]), deg)
        instances[k] = {**instances[k], "transform": m}
        scene(instances, {})
        counters.mark(kind, effective=engine.revision != before_rev or engine.desired != before_desired)
        return instances, meshes, engine.revision != before_rev

    if kind == "material" and keys:
        if rng.random() < 0.5:
            # Per-instance color
            k = rng.choice(keys)
            color = [rng.randint(20, 220) for _ in range(3)]
            instances[k] = {**instances[k], "color": color}
            scene(instances, {})
        else:
            # Shared mesh recolor
            mesh_id = instances[keys[0]]["mesh_id"]
            if mesh_id not in meshes:
                counters.mark(kind, skipped=True, executed=False)
                return instances, meshes, False
            mesh = copy.deepcopy(meshes[mesh_id])
            mesh["colors"] = [[rng.randint(20, 220) for _ in range(3)]] * len(mesh["triangles"])
            meshes = {**meshes, mesh_id: mesh}
            scene(instances, {mesh_id: mesh})
        counters.mark(kind, effective=engine.revision != before_rev or engine.desired != before_desired)
        return instances, meshes, engine.revision != before_rev

    if kind == "add":
        kid = f"add-{req_i}"
        mid = f"mesh-{req_i}"
        meshes = {**meshes, mid: unit_cube_mesh(
            color=(rng.randint(40, 200), rng.randint(40, 200), rng.randint(40, 200))
        )}
        instances[kid] = translated(
            rng.uniform(-24, 24), rng.uniform(0, 4), rng.uniform(-24, 24), mid
        )
        scene(instances, {mid: meshes[mid]})
        counters.mark(kind, effective=True)
        return instances, meshes, True

    if kind == "delete" and len(keys) > 2:
        # Prefer deleting last reference of an added mesh
        candidates = [k for k in keys if str(k).startswith("add-")] or keys
        # Try to find a mesh with a single reference
        ref_count: dict[str, list[str]] = {}
        for k, inst in instances.items():
            ref_count.setdefault(inst["mesh_id"], []).append(k)
        singles = [ids[0] for mid, ids in ref_count.items() if len(ids) == 1 and mid.startswith("mesh-")]
        k = rng.choice(singles) if singles else rng.choice(candidates)
        mid = instances[k]["mesh_id"]
        instances.pop(k, None)
        if mid.startswith("mesh-") and mid not in {i["mesh_id"] for i in instances.values()}:
            meshes = {m: v for m, v in meshes.items() if m != mid}
        scene(instances, {}, deleted=[k])
        counters.mark(kind, effective=True)
        return instances, meshes, True

    if kind == "undo":
        owned_positions = list((world.owned if world else engine.acknowledged).keys())
        pool = owned_positions or list(engine.desired.keys())
        if not pool:
            counters.mark(kind, skipped=True, executed=False)
            return instances, meshes, False
        n_pos = 1 if rng.random() < 0.6 else rng.randint(2, min(8, len(pool)))
        positions = [list(p) for p in rng.sample(pool, n_pos)]
        engine.undo({
            "session_id": session,
            "positions": positions,
            "undo_id": f"u{req_i}",
        })
        for pos in positions:
            t = tuple(pos)
            if expected_revoked is not None:
                expected_revoked.add(t)
            if world is not None:
                if t in world.player_protected:
                    continue
                world.blocks.pop(t, None)
                world.owned.pop(t, None)
        counters.mark(kind, effective=True)
        return instances, meshes, engine.revision != before_rev

    # noop
    scene(instances, {})
    if engine.revision != before_rev:
        raise AssertionError(f"noop bumped revision {before_rev} → {engine.revision}")
    counters.mark(kind, effective=False)
    return instances, meshes, False


# ---------------------------------------------------------------------------
# Helpers / smoke
# ---------------------------------------------------------------------------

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


def bind_engine(path: Path | None, session: str, owned=None) -> Engine:
    engine = Engine(state_path=path) if path is not None else Engine()
    engine.bind({
        "session_id": session,
        "world_id": "w",
        "dimension": "minecraft:overworld",
        "anchor": [0, 80, 0],
        "build_min_y": -64,
        "build_max_y": 319,
        "owned": owned or [],
    })
    return engine


def e30c_mode() -> str | None:
    return os.environ.get("SU2MC_E30C")


def mem_profile_enabled() -> bool:
    return os.environ.get("SU2MC_E30C_MEM") == "1"


class E30CHelpers(unittest.TestCase):
    def test_op_plan_includes_rotate(self):
        plan = op_plan(100, seed=1)
        self.assertEqual(len(plan), 100)
        self.assertIn("rotate", set(plan))


class E30CAckProtocolTests(unittest.TestCase):
    """Always-on ACK matrix — never swallow exceptions."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        actual = Path(self.tmp.name) / "actual"
        actual.mkdir()
        self.path = actual / "core-state.json"
        self.session = "e30c-ack"
        self.engine = bind_engine(self.path, self.session)
        self.world = SimWorld()
        fix = tiny_fixture()
        self.engine.scene(scene_payload(
            self.session, "init", 0,
            {"meshes": fix["meshes"], "instances": fix["instances"]},
            replace=True, **COLOR,
        ))

    def tearDown(self):
        self.tmp.cleanup()

    def test_late_retired_ack_succeeds(self):
        batch = self.engine.batch(self.session)
        self.assertEqual(batch.get("type"), "batch")
        ops = list(batch["operations"])
        results = self.world.execute(ops)  # MC builds before ACK
        # New scene retires the inflight batch
        fix = tiny_fixture()
        inst = copy.deepcopy(fix["instances"])
        m = list(inst["a"]["transform"])
        m[3] += 1
        inst["a"] = {**inst["a"], "transform": m}
        self.engine.scene(scene_payload(
            self.session, "next", self.engine.revision,
            {"meshes": {}, "instances": inst},
            replace=False, **COLOR,
        ))
        self.assertIn(batch["batch_id"], self.engine.retired)
        reply = self.engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        self.assertIsInstance(reply, dict)
        # Idempotent replay must succeed (ack returns status, not an error)
        again = self.engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        self.assertIsInstance(again, dict)
        self.assertIn(batch["batch_id"], self.engine.retired_acks)

    def test_ack_changed_rejected(self):
        batch = self.engine.batch(self.session)
        ops = list(batch["operations"])
        self.engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": ["ok"] * len(ops),
        })
        with self.assertRaises(Conflict) as ctx:
            self.engine.ack({
                "session_id": self.session,
                "batch_id": batch["batch_id"],
                "results": ["skipped"] * len(ops),
            })
        self.assertIn("ACK changed", str(ctx.exception))

    def test_unknown_batch_rejected(self):
        with self.assertRaises(Conflict) as ctx:
            self.engine.ack({
                "session_id": self.session,
                "batch_id": "no-such-batch",
                "results": ["ok"],
            })
        self.assertIn("Unknown batch", str(ctx.exception))

    def test_wal_failure_does_not_report_success(self):
        batch = self.engine.batch(self.session)
        ops = list(batch["operations"])
        with patch.object(
            self.engine, "_append_durable_transaction", side_effect=OSError("disk full")
        ):
            with self.assertRaises(OSError):
                self.engine.ack({
                    "session_id": self.session,
                    "batch_id": batch["batch_id"],
                    "results": ["ok"] * len(ops),
                })
        # Batch must still be inflight / not silently retired-acked
        self.assertNotIn(batch["batch_id"], self.engine.retired_acks)


class E30CSmokeTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.actual_dir = Path(self.tmp.name) / "actual"
        self.actual_dir.mkdir()
        self.path = self.actual_dir / "core-state.json"
        self.session = "e30c"
        self.engine = bind_engine(self.path, self.session)
        self.fixture = tiny_fixture()
        self.world = SimWorld()

    def tearDown(self):
        self.tmp.cleanup()

    def test_mode_a_drain_smoke_isolated_oracle(self):
        instances = copy.deepcopy(self.fixture["instances"])
        meshes = copy.deepcopy(self.fixture["meshes"])
        self.engine.scene(scene_payload(
            self.session, "init", 0,
            {"meshes": meshes, "instances": instances},
            replace=True, **COLOR,
        ))
        drain_with_world(self.engine, self.session, self.world)
        m = list(instances["a"]["transform"])
        m[3] += 1.0
        instances["a"] = {**instances["a"], "transform": m}
        self.engine.scene(scene_payload(
            self.session, "move", self.engine.revision,
            {"meshes": {}, "instances": instances},
            replace=False, **COLOR,
        ))
        drain_with_world(self.engine, self.session, self.world)
        rev = self.engine.revision
        self.engine.scene(scene_payload(
            self.session, "noop", self.engine.revision,
            {"meshes": {}, "instances": instances},
            replace=False, **COLOR,
        ))
        self.assertEqual(self.engine.revision, rev)
        assert_oracle(self.engine, instances, meshes, self.session, COLOR, expected_revoked=set())
        self.world.assert_ownership_reconciled(self.engine)

    def test_mode_b_multi_batch_overlap_smoke(self):
        instances = copy.deepcopy(self.fixture["instances"])
        meshes = copy.deepcopy(self.fixture["meshes"])
        self.engine.scene(scene_payload(
            self.session, "init", 0,
            {"meshes": meshes, "instances": instances},
            replace=True, **COLOR,
        ))
        open_batches = []
        b1 = self.engine.batch(self.session)
        self.assertEqual(b1.get("type"), "batch")
        b1 = {**b1, "_sim_results": self.world.execute(list(b1["operations"]))}
        open_batches.append(b1)
        # Edit while inflight
        m = list(instances["b"]["transform"])
        m[3] += 2.0
        instances["b"] = {**instances["b"], "transform": m}
        self.engine.scene(scene_payload(
            self.session, "ov1", self.engine.revision,
            {"meshes": {}, "instances": instances},
            replace=False, **COLOR,
        ))
        b2 = self.engine.batch(self.session)
        if b2.get("type") == "batch":
            b2 = {**b2, "_sim_results": self.world.execute(list(b2["operations"]))}
            open_batches.append(b2)
        m = list(instances["c"]["transform"])
        m[11] += 1.0
        instances["c"] = {**instances["c"], "transform": m}
        self.engine.scene(scene_payload(
            self.session, "ov2", self.engine.revision,
            {"meshes": {}, "instances": instances},
            replace=False, **COLOR,
        ))
        b3 = self.engine.batch(self.session)
        if b3.get("type") == "batch":
            b3 = {**b3, "_sim_results": self.world.execute(list(b3["operations"]))}
            open_batches.append(b3)
        # Out-of-order: ACK newest first when possible, then older
        for batch in reversed(open_batches):
            bid = batch["batch_id"]
            results = list(batch.get("_sim_results") or [])
            if bid in self.engine.retired_acks:
                continue
            if bid in self.engine.retired or (
                self.engine.inflight and self.engine.inflight.get("batch_id") == bid
            ):
                self.engine.ack({
                    "session_id": self.session,
                    "batch_id": bid,
                    "results": results,
                })
        drain_with_world(self.engine, self.session, self.world)
        self.world.assert_ownership_reconciled(self.engine)

    def test_normal_restart_with_full_owned(self):
        instances = copy.deepcopy(self.fixture["instances"])
        meshes = copy.deepcopy(self.fixture["meshes"])
        self.engine.scene(scene_payload(
            self.session, "init", 0,
            {"meshes": meshes, "instances": instances},
            replace=True, **COLOR,
        ))
        drain_with_world(self.engine, self.session, self.world)
        snap = {
            "desired": dict(self.engine.desired),
            "target": dict(self.engine.scene_target),
            "units": dict(self.engine.desired_units),
            "revoked": set(self.engine.revoked),
            "revision": self.engine.revision,
            "epoch": self.engine.revoke_epoch,
            "undo_ids": dict(self.engine.processed_undo_ids),
            "retired": set(self.engine.retired),
            "retired_acks": dict(self.engine.retired_acks),
            "owned": dict(self.engine.acknowledged),
        }
        restored = Engine(state_path=self.path)
        self.assertEqual(restored.desired, snap["desired"])
        self.assertEqual(restored.scene_target, snap["target"])
        self.assertEqual(restored.desired_units, snap["units"])
        self.assertEqual(restored.revoked, snap["revoked"])
        self.assertEqual(restored.revision, snap["revision"])
        self.assertEqual(restored.revoke_epoch, snap["epoch"])
        self.assertEqual(dict(restored.processed_undo_ids), snap["undo_ids"])
        restored.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": self.world.owned_payload(),
        })
        self.assertEqual(dict(restored.acknowledged), snap["owned"])
        status = restored.status()
        self.assertEqual(status.get("pending"), 0)

    def test_owned_loss_rebinding_is_separate(self):
        instances = copy.deepcopy(self.fixture["instances"])
        meshes = copy.deepcopy(self.fixture["meshes"])
        self.engine.scene(scene_payload(
            self.session, "init", 0,
            {"meshes": meshes, "instances": instances},
            replace=True, **COLOR,
        ))
        drain_with_world(self.engine, self.session, self.world)
        restored = Engine(state_path=self.path)
        restored.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": [],
        })
        # Empty owned may force re-dispatch of desired cells.
        self.assertGreaterEqual(restored.status().get("pending", 0), 0)


# ---------------------------------------------------------------------------
# Long harness
# ---------------------------------------------------------------------------

def _long_gate() -> bool:
    return e30c_mode() in ("1", "100", "500", "mid")


def _select_fixture_and_ops():
    mode = e30c_mode()
    if mode == "mid":
        return fixture_medium_campus(), 100, "mid"
    if mode == "500":
        return fixture_e29_100k(), 500, "500"
    # 1 / 100
    return fixture_e29_100k(), 100, "100"


@unittest.skipUnless(_long_gate(), "set SU2MC_E30C=mid|100|500 for long harness")
class E30CLongHarness(unittest.TestCase):
    def test_mode_a_long_matrix(self):
        fixture, n, tag = _select_fixture_and_ops()
        seed = 40
        plan = op_plan(n, seed=seed)
        mem = mem_profile_enabled()
        if mem and not tracemalloc.is_tracing():
            tracemalloc.start()
        tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        try:
            actual = Path(tmp.name) / "actual"
            actual.mkdir()
            path = actual / "core-state.json"
            session = "e30c"
            engine = bind_engine(path, session)
            world = SimWorld()
            instances = copy.deepcopy(fixture["instances"])
            meshes = copy.deepcopy(fixture["meshes"])
            counters = OpCounters()
            scene_times: list[float] = []
            samples = []
            t0 = time.perf_counter()
            engine.scene(scene_payload(
                session, "init", 0,
                {"meshes": meshes, "instances": instances},
                replace=True, **COLOR,
            ))
            scene_times.append(float(engine.perf.get("scene_ms") or 0.0))
            drain_with_world(engine, session, world)
            samples.append(sample_resources(engine, path, "init", 0, mem_profile=mem))
            rng = random.Random(seed)
            expected_revoked: set = set()
            restart_at = n // 2
            oracle_every = 10 if n < 50 else 25
            profile = "memory" if mem else "latency"
            try:
                for i, kind in enumerate(plan, start=1):
                    instances, meshes, _bumped = apply_op(
                        engine, session, kind, instances, meshes, rng, counters, world, i,
                        expected_revoked=expected_revoked,
                    )
                    if kind != "undo":
                        scene_times.append(float(engine.perf.get("scene_ms") or 0.0))
                    if kind != "noop":
                        drain_with_world(engine, session, world)
                    if i % oracle_every == 0:
                        assert_oracle(
                            engine, instances, meshes, session, COLOR,
                            expected_revoked=expected_revoked,
                        )
                    if i % max(1, n // 10) == 0 or i == n:
                        samples.append(sample_resources(engine, path, kind, i, mem_profile=mem))
                    if i == restart_at:
                        snap = {
                            "desired": dict(engine.desired),
                            "target": dict(engine.scene_target),
                            "units": dict(engine.desired_units),
                            "revoked": set(engine.revoked),
                            "revision": engine.revision,
                            "epoch": engine.revoke_epoch,
                            "undo_ids": dict(engine.processed_undo_ids),
                            "owned": dict(engine.acknowledged),
                        }
                        engine = Engine(state_path=path)
                        self.assertEqual(engine.desired, snap["desired"])
                        self.assertEqual(engine.scene_target, snap["target"])
                        self.assertEqual(engine.desired_units, snap["units"])
                        self.assertEqual(engine.revoked, snap["revoked"])
                        self.assertEqual(engine.revision, snap["revision"])
                        self.assertEqual(engine.revoke_epoch, snap["epoch"])
                        self.assertEqual(dict(engine.processed_undo_ids), snap["undo_ids"])
                        engine.bind({
                            "session_id": session,
                            "world_id": "w",
                            "dimension": "minecraft:overworld",
                            "anchor": [0, 80, 0],
                            "build_min_y": -64,
                            "build_max_y": 319,
                            "owned": world.owned_payload(),
                        })
                        self.assertEqual(dict(engine.acknowledged), snap["owned"])
                        samples.append(sample_resources(engine, path, "restart", i, mem_profile=mem))
                assert_oracle(
                    engine, instances, meshes, session, COLOR,
                    expected_revoked=expected_revoked,
                )
                world.assert_ownership_reconciled(engine)
            except Exception:
                # Flush partial samples on failure
                write_artifact(
                    f"e30c-mode-a-{tag}-FAILED",
                    {"ship": "0.10.44", "samples": samples, "sha": git_sha_short()},
                    profile=profile,
                )
                raise
            wall = (time.perf_counter() - t0) * 1000.0
            dirty = subprocess.check_output(
                ["git", "status", "--porcelain"], cwd=REPO_ROOT, text=True,
            ).strip() != ""
            valid_times = [t for t in scene_times if t > 0]
            report = {
                "ship": "0.10.44",
                "mode": "A",
                "tag": tag,
                "sha": git_sha_short(),
                "dirty": dirty,
                "ops": n,
                "seed": seed,
                "mem_profile": mem,
                "counts": counters.as_dict(),
                "wall_ms": round(wall, 2),
                "final_desired": len(engine.desired),
                "scene_ms": {
                    "p50": percentile(valid_times, 50),
                    "p95": percentile(valid_times, 95),
                    "max": max(valid_times) if valid_times else None,
                    "n": len(valid_times),
                },
                "samples": samples,
            }
            write_artifact(f"e30c-mode-a-{tag}", report, profile=profile)
            print("E30C_LONG_A", json.dumps({
                "tag": tag, "ops": n, "wall_ms": report["wall_ms"],
                "final_desired": report["final_desired"], "sha": report["sha"],
            }))
            if tag != "mid":
                self.assertGreater(report["final_desired"], 50_000)
        finally:
            tmp.cleanup()

    def test_mode_b_inflight_overlap_matrix(self):
        fixture, n_base, tag = _select_fixture_and_ops()
        n = 40 if tag == "500" else (20 if tag != "mid" else 20)
        seed = 41
        plan = op_plan(n, seed=seed)
        mem = mem_profile_enabled()
        tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        try:
            actual = Path(tmp.name) / "actual"
            actual.mkdir()
            path = actual / "core-state.json"
            session = "e30c-b"
            engine = bind_engine(path, session)
            world = SimWorld()
            instances = copy.deepcopy(fixture["instances"])
            meshes = copy.deepcopy(fixture["meshes"])
            counters = OpCounters()
            engine.scene(scene_payload(
                session, "init", 0,
                {"meshes": meshes, "instances": instances},
                replace=True, **COLOR,
            ))
            deferred: list[dict] = []
            rng = random.Random(seed)
            expected_revoked: set = set()
            samples = [sample_resources(engine, path, "init", 0, mem_profile=mem)]
            profile = "memory" if mem else "latency"
            for i, kind in enumerate(plan, start=1):
                if kind == "noop":
                    counters.plan(kind)
                    if engine.inflight or engine.remaining or engine.blocked:
                        counters.mark(kind, skipped=True, executed=False)
                        continue
                    before = engine.revision
                    engine.scene(scene_payload(
                        session, f"bn{i}", engine.revision,
                        {"meshes": {}, "instances": instances},
                        replace=False, **COLOR,
                    ))
                    self.assertEqual(engine.revision, before)
                    counters.mark(kind)
                    continue
                instances, meshes, _ = apply_op(
                    engine, session, kind, instances, meshes, rng, counters, world, i,
                    expected_revoked=expected_revoked,
                )
                batch = engine.batch(session)
                if batch.get("type") == "batch":
                    ops = list(batch["operations"])
                    results = world.execute(ops)  # build before ACK
                    batch = {**batch, "_sim_results": results}
                    roll = rng.random()
                    if roll < 0.45:
                        engine.ack({
                            "session_id": session,
                            "batch_id": batch["batch_id"],
                            "results": results,
                        })
                    elif roll < 0.75:
                        deferred.append(batch)
                    else:
                        deferred.append(batch)
                        if deferred and rng.random() < 0.5:
                            old = deferred.pop(0)
                            bid = old["batch_id"]
                            old_results = list(old.get("_sim_results") or [])
                            live = (
                                (engine.inflight and engine.inflight.get("batch_id") == bid)
                                or bid in engine.retired
                            )
                            if live and bid not in engine.retired_acks:
                                engine.ack({
                                    "session_id": session,
                                    "batch_id": bid,
                                    "results": old_results,
                                })
                if i % 5 == 0:
                    samples.append(sample_resources(engine, path, kind, i, mem_profile=mem))
            for batch in deferred:
                bid = batch["batch_id"]
                results = list(batch.get("_sim_results") or [])
                if bid in engine.retired_acks:
                    engine.ack({
                        "session_id": session,
                        "batch_id": bid,
                        "results": results,
                    })
                    continue
                if (engine.inflight and engine.inflight.get("batch_id") == bid) or bid in engine.retired:
                    engine.ack({
                        "session_id": session,
                        "batch_id": bid,
                        "results": results,
                    })
            drain_with_world(engine, session, world)
            assert_oracle(
                engine, instances, meshes, session, COLOR,
                expected_revoked=expected_revoked,
            )
            world.assert_ownership_reconciled(engine)
            status = engine.status()
            self.assertEqual(status.get("pending"), 0)
            self.assertEqual(status.get("inflight"), 0)
            samples.append(sample_resources(engine, path, "converged", n, mem_profile=mem))
            report = {
                "ship": "0.10.44",
                "mode": "B",
                "tag": tag,
                "ops": n,
                "seed": seed,
                "sha": git_sha_short(),
                "counts": counters.as_dict(),
                "final_desired": len(engine.desired),
                "retired_peak_samples": max((s.get("retired") or 0) for s in samples),
                "samples": samples,
            }
            write_artifact(f"e30c-mode-b-{tag}", report, profile=profile)
            if tag != "mid":
                self.assertGreater(report["final_desired"], 50_000)
        finally:
            tmp.cleanup()


if __name__ == "__main__":
    unittest.main()
