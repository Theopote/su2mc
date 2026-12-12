"""E30-D2: Core restart windows + ACK recovery paths (0.10.43)."""

from __future__ import annotations

import copy
import json
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path
from unittest.mock import patch

from su2mc_core.engine import Engine

_TESTS = Path(__file__).resolve().parent
if str(_TESTS) not in sys.path:
    sys.path.insert(0, str(_TESTS))

from scene_fixtures import scene_payload, translated  # noqa: E402
from test_e29_incremental import unit_cube_mesh  # noqa: E402
from test_e30c_long_sync import SimWorld, COLOR  # noqa: E402


def _bind(path: Path, session="rst") -> Engine:
    engine = Engine(state_path=path)
    engine.bind({
        "session_id": session,
        "world_id": "w",
        "dimension": "minecraft:overworld",
        "anchor": [0, 80, 0],
        "build_min_y": -64,
        "build_max_y": 319,
        "owned": [],
    })
    return engine


def _scene(engine, session, request_id, instances, meshes, *, replace=False, deleted=None):
    body = scene_payload(
        session,
        request_id,
        engine.revision,
        {"meshes": meshes if replace or meshes else {}, "instances": instances},
        replace=replace,
        **COLOR,
    )
    if deleted is not None:
        body["deleted"] = deleted
    if replace:
        body["meshes"] = meshes
    engine.scene(body)
    return body


class RestartWindowTests(unittest.TestCase):
    """Matrix windows: durable state survives Engine reload at each stage."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.session = "rst"
        self.meshes = {"cube": unit_cube_mesh()}
        self.instances = {
            "a": translated(0, 0, 0, "cube"),
            "b": translated(3, 0, 0, "cube"),
        }

    def tearDown(self):
        self.tmp.cleanup()

    def test_after_scene_checkpoint(self):
        engine = _bind(self.path, self.session)
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        rev = engine.revision
        desired = dict(engine.desired)
        seq = engine.sequence
        restored = Engine(state_path=self.path)
        self.assertEqual(restored.revision, rev)
        self.assertEqual(restored.desired, desired)
        self.assertEqual(restored.sequence, seq)
        self.assertIsNone(restored.inflight)
        self.assertEqual(restored.bind_generation, engine.bind_generation)

    def test_batch_issued_inflight_survives(self):
        engine = _bind(self.path, self.session)
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch = engine.batch(self.session)
        self.assertEqual(batch.get("type"), "batch")
        batch_id = batch["batch_id"]
        seq = batch["sequence"]
        restored = Engine(state_path=self.path)
        self.assertIsNotNone(restored.inflight)
        self.assertEqual(restored.inflight["batch_id"], batch_id)
        self.assertEqual(restored.sequence, seq)
        self.assertEqual(restored.revision, engine.revision)

    def test_mc_built_ack_not_sent_then_ack_inflight(self):
        """Path 1: restore → ACK original Inflight → Owned/Ack converge."""
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch = engine.batch(self.session)
        ops = list(batch["operations"])
        results = world.execute(ops)
        rev = engine.revision
        desired = dict(engine.desired)
        restored = Engine(state_path=self.path)
        self.assertEqual(restored.revision, rev)
        self.assertEqual(restored.desired, desired)
        self.assertIsNotNone(restored.inflight)
        self.assertEqual(restored.inflight["batch_id"], batch["batch_id"])
        # Direct ACK of restored inflight — not Owned rebind.
        restored.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        self.assertIsNone(restored.inflight)
        world.assert_full_convergence(restored)

    def test_ack_wal_written_idempotent_replay(self):
        """Path 4: ACK persisted; replay is idempotent (no double revision)."""
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch = engine.batch(self.session)
        ops = list(batch["operations"])
        results = world.execute(ops)
        engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        rev = engine.revision
        ack_map = dict(engine.acknowledged)
        seq_map = dict(engine.acknowledged_seq)
        # Idempotent ACK on live engine.
        engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        self.assertEqual(engine.revision, rev)
        self.assertEqual(engine.acknowledged, ack_map)
        restored = Engine(state_path=self.path)
        self.assertEqual(restored.revision, rev)
        self.assertEqual(restored.acknowledged, ack_map)
        self.assertEqual(restored.acknowledged_seq, seq_map)
        # Idempotent after restore.
        restored.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        self.assertEqual(restored.revision, rev)
        self.assertEqual(restored.acknowledged, ack_map)

    def test_retired_late_ack_after_restart(self):
        """Path 2: restore → ACK Retired → seq orphan write."""
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch_a = engine.batch(self.session)
        ops_a = list(batch_a["operations"])
        results_a = world.execute(ops_a)
        # Delete a while batch A is still inflight → retires A.
        instances = {k: v for k, v in self.instances.items() if k != "a"}
        _scene(engine, self.session, "del-a", instances, {}, deleted=["a"])
        self.assertIn(batch_a["batch_id"], engine.retired)
        left = {
            tuple(op["pos"])
            for op in ops_a
            if op.get("op") == "set" and tuple(op["pos"]) not in engine.desired
        }
        self.assertTrue(left)
        restored = Engine(state_path=self.path)
        self.assertIn(batch_a["batch_id"], restored.retired)
        restored.ack({
            "session_id": self.session,
            "batch_id": batch_a["batch_id"],
            "results": results_a,
        })
        for pos in left:
            self.assertEqual(restored.acknowledged.get(pos), world.owned.get(pos))
            self.assertEqual(restored.acknowledged_seq.get(pos), batch_a["sequence"])

    def test_owned_rebind_raises_seq_floor(self):
        """Path 3: full Owned rebind converges and lifts seq floors."""
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch = engine.batch(self.session)
        ops = list(batch["operations"])
        results = world.execute(ops)
        engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        before_seq = dict(engine.acknowledged_seq)
        engine.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": world.owned_payload(),
        })
        self.assertEqual(dict(engine.acknowledged), dict(world.owned))
        for pos, seq in before_seq.items():
            self.assertGreaterEqual(engine.acknowledged_seq.get(pos, 0), seq)
            self.assertGreaterEqual(
                engine.acknowledged_seq.get(pos, 0),
                engine.sequence,
            )

    def test_empty_owned_rebind_rejects_prebind_retired_ack(self):
        """E30-D-R03: empty Owned rebind must not be reversed by pre-bind retired SET."""
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", {"a": self.instances["a"]}, self.meshes, replace=True)
        batch = engine.batch(self.session)
        ops = list(batch["operations"])
        results = world.execute(ops)
        engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        pos = next(iter(engine.acknowledged))
        # Craft a retired SET that would re-claim after empty Owned if floors were dropped.
        pre_gen = engine.bind_generation
        late_id = "prebind-set"
        engine.retired[late_id] = {
            "batch_id": late_id,
            "sequence": engine.sequence + 10,
            "bind_generation": pre_gen,
            "operations": [{
                "op": "set",
                "pos": list(pos),
                "block": "minecraft:orange_concrete",
            }],
        }
        engine.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": [],
        })
        self.assertEqual(engine.acknowledged, {})
        self.assertGreater(engine.bind_generation, pre_gen)
        # Same-session Owned rebind clears retired; reinject with stale generation.
        engine.retired[late_id] = {
            "batch_id": late_id,
            "sequence": engine.sequence + 10,
            "bind_generation": pre_gen,
            "operations": [{
                "op": "set",
                "pos": list(pos),
                "block": "minecraft:orange_concrete",
            }],
        }
        from su2mc_core.engine import Conflict
        with self.assertRaises(Conflict):
            engine.ack({
                "session_id": self.session,
                "batch_id": late_id,
                "results": ["ok"],
            })
        self.assertNotIn(pos, engine.acknowledged)
        # Tombstone floor from bind drop still blocks older synthetic SET without gen.
        older_id = "older-no-gen"
        floor = engine.acknowledged_seq.get(pos, 0)
        engine.retired[older_id] = {
            "batch_id": older_id,
            "sequence": max(floor - 1, 0),
            "operations": [{
                "op": "set",
                "pos": list(pos),
                "block": "minecraft:orange_concrete",
            }],
        }
        engine.ack({
            "session_id": self.session,
            "batch_id": older_id,
            "results": ["ok"],
        })
        self.assertNotIn(pos, engine.acknowledged)

    def test_computing_wal_demotes_on_restore(self):
        engine = _bind(self.path, self.session)
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        # Inject a computing scene_job into durable state.
        engine.scene_job = {
            "session_id": self.session,
            "request_id": "mid-compute",
            "state": "computing",
            "base_revision": engine.revision,
        }
        engine.persist_scene_job()
        restored = Engine(state_path=self.path)
        job = restored.scene_job
        self.assertIsNotNone(job)
        self.assertNotEqual(job.get("state"), "computing")
        self.assertEqual(restored.revision, engine.revision)
        self.assertEqual(restored.desired, engine.desired)

    def test_bak_promote_interrupted_recovers_primary(self):
        engine = _bind(self.path, self.session)
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        rev = engine.revision
        desired = dict(engine.desired)
        # Force a checkpoint with bak promote, then interrupt during promote.
        real_promote = engine.store.promote_primary_to_bak

        def boom():
            real_promote()
            raise OSError("promote interrupted after copy")

        with patch.object(engine.store, "promote_primary_to_bak", side_effect=boom):
            with self.assertRaises(OSError):
                engine._durable_checkpoint(promote_bak=True)
        # Primary snapshot should still load.
        restored = Engine(state_path=self.path)
        self.assertEqual(restored.revision, rev)
        self.assertEqual(restored.desired, desired)


class SubprocessRestartTests(unittest.TestCase):
    """At least one real process kill → new process Engine(state_path=…)."""

    def test_subprocess_kill_preserves_inflight_for_ack(self):
        tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        try:
            path = Path(tmp.name) / "core-state.json"
            marker = Path(tmp.name) / "batch.json"
            writer = textwrap.dedent(f"""
                import json, sys
                from pathlib import Path
                sys.path.insert(0, {str(_TESTS)!r})
                from su2mc_core.engine import Engine
                from scene_fixtures import scene_payload, translated
                from test_e29_incremental import unit_cube_mesh
                from test_e30c_long_sync import COLOR

                path = Path({str(path)!r})
                marker = Path({str(marker)!r})
                engine = Engine(state_path=path)
                engine.bind({{
                    "session_id": "sub",
                    "world_id": "w",
                    "dimension": "minecraft:overworld",
                    "anchor": [0, 80, 0],
                    "build_min_y": -64,
                    "build_max_y": 319,
                    "owned": [],
                }})
                meshes = {{"cube": unit_cube_mesh()}}
                instances = {{
                    "a": translated(0, 0, 0, "cube"),
                    "b": translated(3, 0, 0, "cube"),
                }}
                body = scene_payload(
                    "sub", "init", 0,
                    {{"meshes": meshes, "instances": instances}},
                    replace=True, **COLOR,
                )
                engine.scene(body)
                batch = engine.batch("sub")
                marker.write_text(json.dumps({{
                    "batch_id": batch["batch_id"],
                    "sequence": batch["sequence"],
                    "revision": engine.revision,
                    "operations": batch["operations"],
                    "desired": [[list(p), b] for p, b in engine.desired.items()],
                }}), encoding="utf-8")
                # Process exits without ACK — simulates kill after batch issued.
            """)
            proc = subprocess.run(
                [sys.executable, "-c", writer],
                cwd=str(_TESTS.parent),
                capture_output=True,
                text=True,
                timeout=60,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            meta = json.loads(marker.read_text(encoding="utf-8"))
            # New process loads durable state and ACKs original inflight.
            reader = textwrap.dedent(f"""
                import json, sys
                from pathlib import Path
                sys.path.insert(0, {str(_TESTS)!r})
                from su2mc_core.engine import Engine
                from test_e30c_long_sync import SimWorld

                path = Path({str(path)!r})
                meta = json.loads(Path({str(marker)!r}).read_text(encoding="utf-8"))
                engine = Engine(state_path=path)
                assert engine.inflight is not None, "inflight missing after subprocess exit"
                assert engine.inflight["batch_id"] == meta["batch_id"]
                assert engine.revision == meta["revision"]
                world = SimWorld()
                results = world.execute(meta["operations"])
                engine.ack({{
                    "session_id": "sub",
                    "batch_id": meta["batch_id"],
                    "results": results,
                }})
                world.assert_full_convergence(engine)
                Path({str(marker)!r}).write_text(json.dumps({{
                    **meta,
                    "acked": True,
                    "owned": len(engine.acknowledged),
                    "seq_floor": min(engine.acknowledged_seq.values()) if engine.acknowledged_seq else 0,
                }}), encoding="utf-8")
            """)
            proc2 = subprocess.run(
                [sys.executable, "-c", reader],
                cwd=str(_TESTS.parent),
                capture_output=True,
                text=True,
                timeout=60,
            )
            self.assertEqual(proc2.returncode, 0, proc2.stderr)
            final = json.loads(marker.read_text(encoding="utf-8"))
            self.assertTrue(final.get("acked"))
            self.assertGreater(final.get("owned", 0), 0)
        finally:
            tmp.cleanup()


class AuthorityIdentityTests(unittest.TestCase):
    """Revision / Desired / Revoked / sequence / inflight identity after restart."""

    def test_undo_epoch_and_revoked_survive_restart(self):
        tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        try:
            path = Path(tmp.name) / "core-state.json"
            session = "rst"
            engine = _bind(path, session)
            meshes = {"cube": unit_cube_mesh()}
            instances = {"a": translated(0, 0, 0, "cube")}
            world = SimWorld()
            _scene(engine, session, "init", instances, meshes, replace=True)
            batch = engine.batch(session)
            ops = list(batch["operations"])
            results = world.execute(ops)
            engine.ack({
                "session_id": session,
                "batch_id": batch["batch_id"],
                "results": results,
            })
            pos = next(iter(engine.acknowledged))
            engine.undo({
                "session_id": session,
                "positions": [list(pos)],
                "undo_id": "rst-undo",
            })
            epoch = engine.revoke_epoch
            revoked = set(engine.revoked)
            seq = engine.sequence
            rev = engine.revision
            restored = Engine(state_path=path)
            self.assertEqual(restored.revoke_epoch, epoch)
            self.assertEqual(restored.revoked, revoked)
            self.assertEqual(restored.sequence, seq)
            self.assertEqual(restored.revision, rev)
            self.assertNotIn(pos, restored.acknowledged)
            self.assertGreaterEqual(restored.acknowledged_seq.get(pos, 0), seq)
        finally:
            tmp.cleanup()




class OwnedRebindInflightTests(unittest.TestCase):
    """E30-D-R07: Owned rebind must clear inflight and never re-dispatch old gen."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.path = Path(self.tmp.name) / "core-state.json"
        self.session = "rst"
        self.meshes = {"cube": unit_cube_mesh()}
        self.instances = {
            "a": translated(0, 0, 0, "cube"),
            "b": translated(3, 0, 0, "cube"),
        }

    def tearDown(self):
        self.tmp.cleanup()

    def _drain(self, engine, world, limit=20):
        for _ in range(limit):
            batch = engine.batch(self.session)
            if batch.get("type") != "batch":
                return
            ops = list(batch["operations"])
            results = world.execute(ops)
            engine.ack({
                "session_id": self.session,
                "batch_id": batch["batch_id"],
                "results": results,
            })

    def test_owned_rebind_clears_inflight_empty_owned(self):
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch = engine.batch(self.session)
        self.assertEqual(batch.get("type"), "batch")
        old_id = batch["batch_id"]
        old_gen = batch.get("bind_generation", engine.bind_generation)
        self.assertIsNotNone(engine.inflight)
        engine.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": [],
        })
        self.assertIsNone(engine.inflight)
        self.assertGreater(engine.bind_generation, old_gen)
        nxt = engine.batch(self.session)
        self.assertEqual(nxt.get("type"), "batch")
        self.assertNotEqual(nxt["batch_id"], old_id)
        self.assertEqual(nxt.get("bind_generation"), engine.bind_generation)
        self._drain(engine, world)
        self.assertTrue(engine.acknowledged)

    def test_owned_rebind_partial_owned_rebuilds_queue(self):
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", {"a": self.instances["a"]}, self.meshes, replace=True)
        batch = engine.batch(self.session)
        ops = list(batch["operations"])
        results = world.execute(ops)
        engine.ack({
            "session_id": self.session,
            "batch_id": batch["batch_id"],
            "results": results,
        })
        # Expand scene so a new inflight exists.
        _scene(engine, self.session, "add-b", self.instances, self.meshes, replace=False)
        batch2 = engine.batch(self.session)
        self.assertEqual(batch2.get("type"), "batch")
        old_id = batch2["batch_id"]
        # Partial owned: keep only what world built so far.
        engine.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": world.owned_payload(),
        })
        self.assertIsNone(engine.inflight)
        self.assertEqual(dict(engine.acknowledged), dict(world.owned))
        nxt = engine.batch(self.session)
        self.assertEqual(nxt.get("type"), "batch")
        self.assertNotEqual(nxt["batch_id"], old_id)
        self.assertEqual(nxt.get("bind_generation"), engine.bind_generation)
        self._drain(engine, world)
        for pos in engine.desired:
            self.assertIn(pos, engine.acknowledged)

    def test_owned_rebind_full_owned_idle(self):
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", {"a": self.instances["a"]}, self.meshes, replace=True)
        self._drain(engine, world)
        # Force a spurious inflight by issuing batch after convergence should be idle...
        # Re-issue scene identical then batch may be idle; craft inflight via second instance then rebind full.
        _scene(engine, self.session, "add-b", self.instances, self.meshes, replace=False)
        batch = engine.batch(self.session)
        self.assertEqual(batch.get("type"), "batch")
        # Execute + prepare full owned including new cells after execute, but rebind before ACK.
        ops = list(batch["operations"])
        results = world.execute(ops)
        # Owned snapshot includes newly placed blocks even though Core has not ACKed.
        engine.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": world.owned_payload(),
        })
        self.assertIsNone(engine.inflight)
        self.assertEqual(dict(engine.acknowledged), dict(world.owned))
        nxt = engine.batch(self.session)
        # Fully owned relative to desired → idle (or empty remaining).
        if nxt.get("type") == "batch":
            self._drain(engine, world)
        status = engine.status()
        self.assertEqual(status.get("remaining", status.get("pending", 0)), 0)

    def test_owned_rebind_survives_core_restart(self):
        engine = _bind(self.path, self.session)
        world = SimWorld()
        _scene(engine, self.session, "init", self.instances, self.meshes, replace=True)
        batch = engine.batch(self.session)
        old_id = batch["batch_id"]
        engine.bind({
            "session_id": self.session,
            "world_id": "w",
            "dimension": "minecraft:overworld",
            "anchor": [0, 80, 0],
            "build_min_y": -64,
            "build_max_y": 319,
            "owned": [],
        })
        gen = engine.bind_generation
        self.assertIsNone(engine.inflight)
        restored = Engine(state_path=self.path)
        self.assertIsNone(restored.inflight)
        self.assertEqual(restored.bind_generation, gen)
        nxt = restored.batch(self.session)
        self.assertEqual(nxt.get("type"), "batch")
        self.assertNotEqual(nxt["batch_id"], old_id)
        self.assertEqual(nxt.get("bind_generation"), gen)
        self._drain(restored, world)


if __name__ == "__main__":
    unittest.main()
