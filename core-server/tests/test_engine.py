import copy
import json
import math
import tempfile
import time
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from su2mc_core.engine import BLOCKS, Conflict, Engine, IDENTITY
from su2mc_core.geometry import assign_unit_ids, connected_components, intersects, voxelize
from su2mc_core.server import handler_factory


def cube(size=1):
    return {"vertices": [[0,0,0],[size,0,0],[size,size,0],[0,size,0],
                         [0,0,size],[size,0,size],[size,size,size],[0,size,size]],
            "triangles": [[0,2,1],[0,3,2],[4,5,6],[4,6,7],[0,1,5],[0,5,4],
                          [1,2,6],[1,6,5],[2,3,7],[2,7,6],[3,0,4],[3,4,7]]}


def instance(x=0):
    matrix = list(IDENTITY)
    matrix[3] = x
    return {"mesh_id": "cube", "transform": matrix}


class GeometryTests(unittest.TestCase):
    def test_unit_cube_is_one_block(self):
        self.assertEqual(voxelize(cube(), IDENTITY, 1, [0,0,0], [0,80,0]), {(0,80,-1)})

    def test_three_meter_cube_has_hollow_center(self):
        cells = voxelize(cube(3), IDENTITY, 1, [0,0,0], [0,80,0])
        self.assertEqual(len(cells), 26)
        self.assertNotIn((1,81,-2), cells)

    def test_negative_fractional_translation_uses_floor(self):
        matrix = list(IDENTITY); matrix[3] = -0.25
        cells = voxelize(cube(), matrix, 1, [0,0,0], [0,80,0])
        self.assertEqual(cells, {(-1,80,-1),(0,80,-1)})

    def test_large_triangle_fills_interior_not_only_vertices(self):
        mesh={"vertices":[[0,0,0],[8,0,0],[0,8,0]],"triangles":[[0,1,2]]}
        cells=voxelize(mesh,IDENTITY,1,[0,0,0],[0,80,0])
        self.assertIn((2,80,-3),cells)
        self.assertNotIn((7,80,-8),cells)

    def test_budget_rejects_excess_work(self):
        with self.assertRaisesRegex(ValueError,"work limit"):
            voxelize(cube(100),IDENTITY,1,[0,0,0],[0,0,0],[10])

    def test_degenerate_triangle_is_ignored(self):
        mesh={"vertices":[[0,0,0],[1,0,0],[2,0,0]],"triangles":[[0,1,2]]}
        self.assertEqual(voxelize(mesh,IDENTITY,1,[0,0,0],[0,0,0]),set())

    def test_connected_components_splits_separate_blobs(self):
        cells = {(0, 0, 0), (1, 0, 0), (10, 0, 0), (11, 0, 0)}
        parts = connected_components(cells)
        self.assertEqual(len(parts), 2)
        units = assign_unit_ids("model", cells)
        self.assertEqual(units[(0, 0, 0)], units[(1, 0, 0)])
        self.assertEqual(units[(10, 0, 0)], units[(11, 0, 0)])
        self.assertNotEqual(units[(0, 0, 0)], units[(10, 0, 0)])
        self.assertTrue(units[(0, 0, 0)].startswith("model#"))


class EngineTests(unittest.TestCase):
    def setUp(self):
        self.engine=Engine()
        self.binding={"world_id":"world","session_id":"session","dimension":"minecraft:overworld","anchor":[0,80,0]}
        self.engine.bind(self.binding)
        self.serial=0

    def scene(self, **kwargs):
        self.serial+=1
        data={"session_id":"session","request_id":str(self.serial),"base_revision":self.engine.revision,
              "replace":False,"meshes":{},"instances":{},"deleted":[],"scale":1,
              "origin":[0,0,0],"block":"minecraft:white_concrete"}
        data.update(kwargs)
        return data

    def initial(self, **kwargs):
        data=self.scene(meshes={"cube":cube()},instances={"a":instance()},**kwargs)
        self.engine.scene(data)
        return data

    def drain(self):
        all_ops=[]
        for _ in range(100):
            batch=self.engine.batch("session")
            if batch["type"]=="idle": return all_ops
            all_ops+=batch["operations"]
            self.engine.ack({"session_id":"session","batch_id":batch["batch_id"],"results":["ok"]*len(batch["operations"])})
        self.fail("Queue did not converge")

    def test_fresh_import_clears_prior_acknowledged_and_bumps_import_epoch(self):
        self.engine.scene(self.scene(
            meshes={"cube": cube()},
            instances={"a": instance(0)},
            replace=True,
            fresh_import=True,
        ))
        first = self.engine.batch("session")
        self.assertEqual(first["import_epoch"], 1)
        self.engine.ack({"session_id": "session", "batch_id": first["batch_id"], "results": ["ok"] * len(first["operations"])})
        self.assertGreater(len(self.engine.acknowledged), 0)

        # Second independent import drops prior acknowledged history (never emits release ops) and bumps epoch.
        self.engine.scene(self.scene(
            meshes={"cube": cube()},
            instances={"b": instance(10)},
            replace=True,
            fresh_import=True,
        ))
        self.assertEqual(len(self.engine.acknowledged), 0)
        second = self.engine.batch("session")
        self.assertEqual(second["import_epoch"], 2)
        self.assertTrue(all(op["op"] == "set" for op in second["operations"]))

    def test_no_scene_does_not_delete_existing_world(self):
        binding={**self.binding,"session_id":"new","owned":[{"pos":[0,80,-1],"block":"minecraft:white_concrete"}]}
        self.engine.bind(binding)
        self.assertEqual(self.engine.batch("new")["type"],"idle")

    def test_dispatch_finishes_one_instance_blob_before_next(self):
        """Groups/components appear as complete blobs instead of interleaved chunks."""
        self.engine.scene(self.scene(
            replace=True,
            meshes={"cube": cube()},
            instances={"west": instance(0), "east": instance(64)},
        ))
        self.assertEqual(len(self.engine.desired), 2)
        self.assertEqual(len(set(self.engine.desired_units.values())), 2)
        ops = self.drain()
        positions = [tuple(op["pos"]) for op in ops]
        self.assertEqual(len(positions), 2)
        first_unit = self.engine.desired_units[positions[0]]
        # After first cell's unit is done, remaining cells must not return to it.
        seen_other = False
        for pos in positions[1:]:
            unit = self.engine.desired_units[pos]
            if unit != first_unit:
                seen_other = True
            elif seen_other:
                self.fail(f"unit {first_unit} resumed after another unit started")
        self.assertTrue(seen_other)

    def test_single_instance_splits_disconnected_solids(self):
        """Ungrouped separate solids inside one instance become separate units."""
        mesh = {
            "vertices": [
                [0, 0, 0], [1, 0, 0], [1, 1, 0], [0, 1, 0],
                [0, 0, 1], [1, 0, 1], [1, 1, 1], [0, 1, 1],
                [8, 0, 0], [9, 0, 0], [9, 1, 0], [8, 1, 0],
                [8, 0, 1], [9, 0, 1], [9, 1, 1], [8, 1, 1],
            ],
            "triangles": [
                [0, 2, 1], [0, 3, 2], [4, 5, 6], [4, 6, 7], [0, 1, 5], [0, 5, 4],
                [1, 2, 6], [1, 6, 5], [2, 3, 7], [2, 7, 6], [3, 0, 4], [3, 4, 7],
                [8, 10, 9], [8, 11, 10], [12, 13, 14], [12, 14, 15], [8, 9, 13], [8, 13, 12],
                [9, 10, 14], [9, 14, 13], [10, 11, 15], [10, 15, 14], [11, 8, 12], [11, 12, 15],
            ],
        }
        self.engine.scene(self.scene(
            replace=True,
            meshes={"pair": mesh},
            instances={"loose": {"mesh_id": "pair", "transform": list(IDENTITY)}},
        ))
        units = set(self.engine.desired_units.values())
        self.assertGreaterEqual(len(units), 2)
        self.assertTrue(all(u.startswith("loose#") for u in units))
        # Desired content unchanged vs placement without unit map.
        self.assertEqual(len(self.engine.desired), len(self.engine.desired_units))

    def test_transform_reuses_mesh_and_preserves_old_position(self):
        self.initial(); self.drain()
        self.engine.scene(self.scene(instances={"a":instance(5)}))
        ops=self.drain()
        # Move places the new cell only; old world blocks stay (no auto-release).
        self.assertEqual({(o["op"],tuple(o["pos"])) for o in ops}, {("set",(5,80,-1))})
        self.assertEqual(self.engine.acknowledged.get((0,80,-1)), "minecraft:white_concrete")
        self.assertEqual(self.engine.metrics["mesh_uploads"],1)

    def test_overlapping_instance_delete_preserves_other(self):
        self.engine.scene(self.scene(meshes={"cube":cube()},instances={"a":instance(),"b":instance()}))
        self.drain()
        self.engine.scene(self.scene(deleted=["a"]))
        self.assertEqual(self.drain(),[])
        self.assertEqual(len(self.engine.acknowledged),1)
        self.engine.scene(self.scene(deleted=["b"]))
        self.assertEqual(self.drain(),[])
        self.assertEqual(self.engine.acknowledged, {(0,80,-1): "minecraft:white_concrete"})

    def test_selection_replace_does_not_release_prior_owned(self):
        self.initial(); self.drain()
        self.engine.scene(self.scene(instances={"a":instance(5)}))
        self.drain()
        # Replace with empty selection-equivalent scene: must not walk old owned for release.
        self.engine.scene(self.scene(meshes={}, instances={}, deleted=["a"], replace=True))
        self.assertEqual(self.drain(), [])
        self.assertEqual(self.engine.desired, {})
        self.assertIn((0,80,-1), self.engine.acknowledged)
        self.assertIn((5,80,-1), self.engine.acknowledged)

    def test_duplicate_request_and_batch_ack_are_idempotent(self):
        payload=self.initial(); self.engine.scene(payload)
        self.assertEqual(self.engine.revision,1)
        batch=self.engine.batch("session")
        self.assertEqual(batch,self.engine.batch("session"))
        ack={"session_id":"session","batch_id":batch["batch_id"],"results":["ok"]}
        self.engine.ack(ack); self.engine.ack(ack)
        self.assertEqual(self.engine.metrics["applied"],1)
        with self.assertRaises(Conflict): self.engine.ack({**ack,"results":["conflict"]})

    def test_new_scene_during_inflight_converges_from_actual_ack(self):
        self.initial()
        batch=self.engine.batch("session")
        self.engine.scene(self.scene(instances={"a":instance(2)}))
        current=self.engine.batch("session")
        self.assertNotEqual(current["batch_id"],batch["batch_id"])
        self.engine.ack({"session_id":"session","batch_id":batch["batch_id"],"results":["ok"]})
        # E30-C-R07: late SET for leftover cells records orphan ownership (non-destructive).
        self.assertEqual(self.engine.acknowledged,{(0,80,-1):"minecraft:white_concrete"})
        self.assertNotIn((0,80,-1), self.engine.desired)
        self.assertEqual(self.engine.batch("session"),current)
        self.drain()
        self.assertEqual(
            self.engine.acknowledged,
            {
                (0,80,-1):"minecraft:white_concrete",
                (2,80,-1):"minecraft:white_concrete",
            },
        )

    def test_stale_ack_is_idempotent_and_does_not_block_current_batch(self):
        self.initial()
        stale=self.engine.batch("session")
        self.engine.scene(self.scene(block="minecraft:stone"))
        current=self.engine.batch("session")
        stale_ack={"session_id":"session","batch_id":stale["batch_id"],"results":["ok"]}
        self.engine.ack(stale_ack)
        self.engine.ack(stale_ack)
        self.assertEqual(self.engine.acknowledged,{})
        self.assertEqual(self.engine.batch("session"),current)
        self.engine.ack({"session_id":"session","batch_id":current["batch_id"],"results":["ok"]})
        self.assertEqual(self.engine.acknowledged,{(0,80,-1):"minecraft:stone"})

    def test_conflict_is_not_retried_in_hot_loop(self):
        self.initial(); batch=self.engine.batch("session")
        self.engine.ack({"session_id":"session","batch_id":batch["batch_id"],"results":["conflict"]})
        self.assertEqual(self.engine.batch("session")["type"],"idle")
        self.assertEqual(self.engine.status()["conflicts"],1)
        self.engine.scene(self.scene())
        self.assertEqual(self.engine.batch("session")["type"],"batch")

    def test_unchanged_scene_retries_only_skipped_position(self):
        self.engine.scene(self.scene(meshes={"cube":cube()},instances={
            "a":instance(), "b":instance(5)
        }))
        batch=self.engine.batch('session')
        ack={'session_id':'session','batch_id':batch['batch_id'],'results':['ok','skipped']}
        self.engine.ack(ack); self.engine.ack(ack)
        self.assertEqual(self.engine.status()['skipped'],1)
        self.assertEqual(self.engine.status()['conflicts'],0)
        self.assertEqual(self.engine.status()['pending'],0)
        self.engine.scene(self.scene())
        self.assertEqual(self.engine.status()['pending'],1)
        self.assertEqual(
            self.engine.batch("session")["operations"],
            [{"pos":[5,80,-1],"op":"set","block":"minecraft:white_concrete"}],
        )

    def test_invalid_geometry_does_not_advance_revision(self):
        bad=cube(); bad["triangles"][0][0]=9999
        with self.assertRaises(ValueError): self.engine.scene(self.scene(meshes={"cube":bad},instances={"a":instance()}))
        self.assertEqual(self.engine.revision,0)

    def test_overlapping_instances_do_not_inflate_target_count(self):
        self.engine.scene(self.scene(
            meshes={"cube":cube()},
            instances={"a":instance(),"b":instance()},
        ))
        self.assertEqual(len(self.engine.desired),1)

    def test_stale_release_ack_does_not_force_an_empty_release(self):
        self.initial()
        self.drain()
        # Legacy in-flight release (older builds); still accepted, must not poison force-set.
        # RELEASE must be strictly newer than SET floor (E30-D-R01).
        self.engine.inflight = {
            "type": "batch", "batch_id": "legacy-release", "sequence": self.engine.sequence + 1,
            "session_id": "session", "revision": self.engine.revision,
            "bind_generation": self.engine.bind_generation,
            "operations": [{"pos": [0, 80, -1], "op": "release"}],
        }
        self.engine.scene(self.scene(meshes={"cube":cube()},instances={"a":instance()}))
        self.engine.ack({
            "session_id":"session","batch_id":"legacy-release","results":["ok"]
        })
        pos=(0,80,-1)
        self.assertNotIn(pos, self.engine.forced)
        self.assertNotIn(pos, self.engine.acknowledged)
        self.assertFalse(self.engine.computing.locked())
        ops=self.drain()
        self.assertIn({"pos":[0,80,-1],"op":"set","block":"minecraft:white_concrete"}, ops)
        self.assertEqual(self.engine.acknowledged.get(pos), "minecraft:white_concrete")

    def test_stale_release_ack_with_empty_desired_stays_idle(self):
        self.initial()
        self.drain()
        self.engine.inflight = {
            "type": "batch", "batch_id": "legacy-release-empty", "sequence": self.engine.sequence + 1,
            "session_id": "session", "revision": self.engine.revision,
            "bind_generation": self.engine.bind_generation,
            "operations": [{"pos": [0, 80, -1], "op": "release"}],
        }
        self.engine.scene(self.scene(meshes={},instances={},deleted=["a"],replace=True))
        self.engine.ack({
            "session_id":"session","batch_id":"legacy-release-empty","results":["ok"]
        })
        self.assertNotIn((0,80,-1), self.engine.forced)
        self.assertEqual(self.drain(), [])
        self.assertEqual(self.engine.batch("session")["type"], "idle")

    def test_engine_applies_voxel_and_target_limits_atomically(self):
        with patch('su2mc_core.engine.MAX_VOXEL_WORK', 10):
            with self.assertRaisesRegex(ValueError, 'work limit'):
                self.engine.scene(self.scene(meshes={"cube":cube(100)},instances={"a":instance()}))
        self.assertEqual(self.engine.revision,0)
        self.assertFalse(self.engine.computing.locked())

    def test_scene_can_be_cancelled_or_timed_out(self):
        cancel=threading.Event(); cancel.set()
        with self.assertRaisesRegex(ValueError,'cancelled'):
            self.engine.scene(self.scene(meshes={"cube":cube(4)},instances={"a":instance()}),cancel=cancel)
        with patch('su2mc_core.engine.MAX_SCENE_SECONDS',0):
            with self.assertRaisesRegex(TimeoutError,'timed out'):
                self.engine.scene(self.scene(meshes={"cube":cube(4)},instances={"a":instance()}))
        self.assertEqual(self.engine.revision,0)

    def test_direct_scene_cancels_while_running(self):
        errors=[]
        started=threading.Event()
        def pause_voxelize(*args, **kwargs):
            started.set()
            while not kwargs["cancel"].is_set():
                time.sleep(.01)
            raise ValueError("Voxel computation cancelled")
        with patch('su2mc_core.engine.voxelize', side_effect=pause_voxelize):
            thread=threading.Thread(
                target=lambda: self._capture_error(
                    errors,
                    lambda: self.engine.scene_direct(self.scene(
                        meshes={"cube":cube(10)},instances={"a":instance()}
                    )),
                )
            )
            thread.start()
            self.assertTrue(started.wait(5))
            request_id=self.engine.scene_job["request_id"]
            self.assertFalse(self.engine.cancel_scene({"session_id":"other","request_id":request_id}))
            self.assertTrue(self.engine.cancel_scene({"session_id":"session","request_id":request_id}))
            thread.join(5)
        self.assertFalse(thread.is_alive())
        self.assertTrue(errors)
        self.assertEqual(self.engine.revision,0)
        self.assertEqual(self.engine.scene_job["state"],"failed")

    def test_direct_scene_reserves_job_before_computation(self):
        started=threading.Event()
        release=threading.Event()
        errors=[]
        original_scene=self.engine.scene
        data=self.scene(meshes={"cube":cube()},instances={"a":instance()})
        def delayed_scene(*args, **kwargs):
            started.set()
            if not release.wait(5):
                raise TimeoutError("test timed out")
            return original_scene(*args, **kwargs)
        with patch.object(self.engine,"scene",side_effect=delayed_scene):
            thread=threading.Thread(target=lambda: self._capture_error(
                errors,lambda: self.engine.scene_direct(data)))
            thread.start()
            try:
                self.assertTrue(started.wait(5))
                with self.assertRaises(Conflict):
                    self.engine.scene_direct(self.scene())
                with self.assertRaises(Conflict):
                    self.engine.bind({**self.binding,"session_id":"other"})
                self.assertEqual(self.engine.scene_job["request_id"],data["request_id"])
                self.assertEqual(self.engine.scene_job["state"],"computing")
            finally:
                release.set()
                thread.join(5)
        self.assertFalse(thread.is_alive())
        self.assertEqual(errors,[])
        self.assertEqual(self.engine.scene_job["state"],"complete")

    def test_failed_direct_scene_preserves_original_error_when_persist_fails(self):
        real = Engine.persist_scene_job.__get__(self.engine, Engine)

        def selective(job=None):
            pending = job if job is not None else self.engine.scene_job
            if pending and pending.get("state") == "failed":
                raise OSError("disk unavailable")
            return real(job)

        with patch.object(self.engine, "scene", side_effect=ValueError("invalid scene")), \
                patch.object(self.engine, "persist_scene_job", side_effect=selective), \
                self.assertLogs(level="ERROR"):
            with self.assertRaisesRegex(ValueError, "invalid scene"):
                self.engine.scene_direct(self.scene())

    @staticmethod
    def _capture_error(errors, action):
        try:
            action()
        except Exception as error:
            errors.append(error)

    def test_outdated_session_and_revision_rejected(self):
        self.initial()
        with self.assertRaises(Conflict): self.engine.scene(self.scene(base_revision=0))
        with self.assertRaises(Conflict): self.engine.batch("old-session")

    def test_repeated_stamp_is_idle_without_recomputing(self):
        self.initial(); self.drain(); before=dict(self.engine.metrics)
        self.engine.scene(self.scene())
        self.assertEqual(self.drain(),[])
        self.assertEqual(self.engine.metrics["recomputed_instances"],before["recomputed_instances"])

    def test_changing_block_reuses_geometry(self):
        self.initial(); self.drain()
        before=self.engine.metrics['recomputed_instances']
        self.engine.scene(self.scene(block='minecraft:stone'))
        self.assertEqual(self.drain()[0]['block'],'minecraft:stone')
        self.assertEqual(self.engine.metrics['recomputed_instances'],before)

    def test_failed_position_is_retried_only_by_new_scene_submission(self):
        self.initial()
        batch=self.engine.batch("session")
        self.engine.ack({"session_id":"session","batch_id":batch["batch_id"],"results":["conflict"]})
        self.assertEqual(self.engine.batch("session")["type"],"idle")
        self.engine.scene(self.scene())
        self.assertEqual(len(self.engine.batch("session")["operations"]),1)

    def test_core_state_and_inflight_batch_survive_restart(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "core-state.json"
            first = Engine(state_path=path)
            first.bind(self.binding)
            data = self.scene(meshes={"cube":cube()},instances={"a":instance()})
            data["session_id"] = "session"
            first.scene(data)
            batch = first.batch("session")

            restored = Engine(state_path=path)
            self.assertEqual(restored.desired, {(0,80,-1):"minecraft:white_concrete"})
            self.assertEqual(restored.batch("session"), batch)
            restored.ack({"session_id":"session","batch_id":batch["batch_id"],"results":["ok"]})
            self.assertEqual(restored.acknowledged, restored.desired)

    def test_corrupt_snapshot_is_backed_up_and_rebuilt(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "core-state.json"
            path.write_text("{not-json", encoding="utf-8")
            engine = Engine(state_path=path)
            self.assertIsNone(engine.binding)
            self.assertEqual(
                next(Path(directory).glob("core-state.json.corrupt-*")).read_text("utf-8"),
                "{not-json",
            )
            engine.bind(self.binding)
            self.assertTrue(path.exists())
            engine.persist()
            self.assertTrue(Path(str(path)+".bak").exists())

    def test_snapshot_drops_only_unapproved_positions(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "core-state.json"
            path.write_text(
                '{"format":1,"desired":[[[0,80,0],"minecraft:tnt"],'
                '[[1,80,0],"minecraft:stone"]],'
                '"acknowledged":[[[2,80,0],"minecraft:stone"]]}',
                encoding="utf-8",
            )
            engine = Engine(state_path=path)
            self.assertEqual(engine.desired,{(1,80,0):"minecraft:stone"})
            self.assertEqual(engine.acknowledged,{(2,80,0):"minecraft:stone"})
            # Legacy snapshots omit scene_target → copy of desired; sanitize drops TNT
            # from both desired and scene_target (R11-03).
            self.assertEqual(engine.scene_target,{(1,80,0):"minecraft:stone"})
            self.assertIn("Removed 2",engine.last_migration_warning)
            self.assertFalse(list(Path(directory).glob("*.corrupt-*")))

    def test_snapshot_rejects_malformed_batch_and_ack_indexes(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/"core-state.json"
            path.write_text(
                '{"format":1,"retired_acks":[],"inflight":{"batch_id":"x","operations":{}}}',
                encoding="utf-8",
            )
            engine=Engine(state_path=path)
            self.assertIsNone(engine.inflight)
            self.assertEqual(engine.retired_acks,{})
            self.assertFalse(list(Path(directory).glob("core-state.json.corrupt-*")))

    def test_snapshot_invalidates_changed_batches_and_requeues_valid_positions(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/"core-state.json"
            valid={"op":"set","pos":[0,80,0],"block":"minecraft:stone"}
            invalid={"op":"set","pos":[1,80,0],"block":"minecraft:tnt"}
            path.write_text(json.dumps({
                "format":1,
                "binding":self.binding,
                "ready":True,
                "desired":[[[0,80,0],"minecraft:stone"],[[1,80,0],"minecraft:tnt"]],
                "inflight":{"batch_id":"active","operations":[valid,invalid]},
                "retired":[
                    {"batch_id":"old","operations":[valid,invalid]},
                    {"batch_id":"broken","operations":[{"op":"set","pos":[1,"bad",0],"block":"minecraft:stone"}]},
                ],
            }),encoding="utf-8")
            engine=Engine(state_path=path)
            self.assertIsNone(engine.inflight)
            self.assertEqual(engine.batch("session")["operations"],[valid])
            self.assertNotEqual(engine.inflight["batch_id"],"active")
            with self.assertRaisesRegex(Conflict,"Unknown batch"):
                engine.ack({"session_id":"session","batch_id":"active","results":["ok","ok"]})
            self.assertEqual(engine.retired["old"]["operations"],[valid])
            self.assertNotIn("broken",engine.retired)
            with self.assertRaisesRegex(Conflict,"invalidated"):
                engine.ack({"session_id":"session","batch_id":"old","results":["ok","ok"]})
            engine.persist()
            restored=Engine(state_path=path)
            with self.assertRaisesRegex(Conflict,"invalidated"):
                restored.ack({"session_id":"session","batch_id":"old","results":["ok","ok"]})

    def test_non_object_snapshot_is_backed_up_and_rebuilt(self):
        for content in ("[]","null"):
            with self.subTest(content=content), tempfile.TemporaryDirectory() as directory:
                path=Path(directory)/"core-state.json"
                path.write_text(content,encoding="utf-8")
                engine=Engine(state_path=path)
                self.assertIsNone(engine.binding)
                self.assertTrue(list(Path(directory).glob("core-state.json.corrupt-*")))

    def test_scene_job_restores_as_failed_after_restart(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/"core-state.json"
            first=Engine(state_path=path)
            first.bind(self.binding)
            first.scene_job={
                "session_id":"session","request_id":"working","state":"computing"
            }
            first.persist()
            restored=Engine(state_path=path)
            self.assertEqual(restored.scene_job["state"],"failed")
            self.assertIn("restarted",restored.scene_job["error"])

    def test_corrupt_primary_snapshot_falls_back_to_backup(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "core-state.json"
            backup = Path(directory) / "core-state.json.bak"
            backup.write_text(
                '{"format":1,"desired":[[[0,80,0],"minecraft:stone"]]}',
                encoding="utf-8",
            )
            path.write_text("{broken", encoding="utf-8")
            engine = Engine(state_path=path)
            self.assertEqual(engine.desired,{(0,80,0):"minecraft:stone"})
            self.assertTrue(path.exists())

    def test_backup_recovery_survives_failure_to_repair_primary(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/"core-state.json"
            backup=Path(directory)/"core-state.json.bak"
            backup.write_text(
                '{"format":1,"desired":[[[0,80,0],"minecraft:stone"]]}',
                encoding="utf-8",
            )
            path.write_text("{broken",encoding="utf-8")
            with patch("su2mc_core.engine.shutil.copy2",side_effect=OSError("read-only")):
                engine=Engine(state_path=path)
            self.assertEqual(engine.desired,{(0,80,0):"minecraft:stone"})

    def test_scene_checkpoint_failure_enters_recovery_required(self):
        """D06: failed scene checkpoint blocks subsequent batch()."""
        from su2mc_core.engine import RECOVERY_REQUIRED
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "core-state.json"
            engine = Engine(state_path=path)
            engine.bind(self.binding)
            engine.scene(self.scene(
                meshes={"cube": cube()},
                instances={"a": instance()},
            ))
            # S-3: scene durability goes through lock-free _write_frozen_checkpoint.
            with patch.object(engine, "_write_frozen_checkpoint", side_effect=OSError("disk full")):
                with self.assertRaises(Conflict) as ctx:
                    engine.scene(self.scene(
                        base_revision=engine.revision,
                        meshes={"cube": cube()},
                        instances={"a": instance(2)},
                    ))
            self.assertEqual(getattr(ctx.exception, "code", None), RECOVERY_REQUIRED)
            self.assertIsNotNone(engine.recovery_error)
            self.assertFalse(engine.ready)
            with self.assertRaises(Conflict) as batch_ctx:
                engine.batch("session")
            self.assertEqual(getattr(batch_ctx.exception, "code", None), RECOVERY_REQUIRED)

    def test_bind_checkpoint_failure_enters_recovery_required(self):
        """D06: failed bind checkpoint blocks subsequent batch()."""
        from su2mc_core.engine import RECOVERY_REQUIRED
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "core-state.json"
            engine = Engine(state_path=path)
            engine.bind(self.binding)
            with patch.object(engine, "_durable_checkpoint", side_effect=OSError("disk full")):
                with self.assertRaises(Conflict) as ctx:
                    engine.bind({**self.binding, "session_id": "next"})
            self.assertEqual(getattr(ctx.exception, "code", None), RECOVERY_REQUIRED)
            self.assertIsNotNone(engine.recovery_error)
            self.assertFalse(engine.ready)
            with self.assertRaises(Conflict) as batch_ctx:
                engine.batch("next")
            self.assertEqual(getattr(batch_ctx.exception, "code", None), RECOVERY_REQUIRED)

    def test_bind_ignores_unsupported_owned_without_rejecting(self):
        status=self.engine.bind({**self.binding,"owned":[
            {"pos":[0,80,0],"block":"minecraft:tnt"},
            {"pos":[1,80,0],"block":"minecraft:stone"},
        ]})
        self.assertEqual(self.engine.acknowledged,{(1,80,0):"minecraft:stone"})
        self.assertIn("Ignored 1",self.engine.last_migration_warning)
        self.assertEqual(status["owned_blocks"],1)
        self.assertEqual(status["orphan_blocks"], 1)
        self.assertEqual(status["matched_blocks"], 0)
        self.engine.bind(self.binding)
        self.assertIsNone(self.engine.last_migration_warning)

    def test_c01_contribution_cell_limit_rejected(self):
        """C-01: scene must refuse when cumulative contribution cells exceed the cap."""
        with patch("su2mc_core.engine.MAX_CONTRIBUTION_CELLS", 1):
            with self.assertRaisesRegex(ValueError, "contribution limit exceeded"):
                self.engine.scene(self.scene(
                    meshes={"cube": cube()},
                    instances={"a": instance(), "b": instance(2)},
                ))

    def test_scene_clips_cells_outside_build_height(self):
        """Build-height clip drops out-of-range Y before dispatch; in-range cells remain."""
        # Unit cube at origin → MC Y=80 (anchor[1]=80). Cap build max below that.
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 50})
        self.engine.scene(self.scene(meshes={"cube": cube()}, instances={"a": instance()}))
        self.assertEqual(self.engine.desired, {})
        self.assertEqual(self.engine.clipped_out_of_world, 1)
        status = self.engine.status()
        self.assertEqual(status["clipped_out_of_world"], 1)
        self.assertEqual(status["build_min_y"], -64)
        self.assertEqual(status["build_max_y"], 50)
        self.assertEqual(status["target_blocks"], 0)
        self.assertEqual(self.engine.batch("session")["type"], "idle")

        # Same session rebind can refresh height; cell at Y=80 fits -64…319.
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.engine.scene(self.scene(
            meshes={"cube": cube()},
            instances={"a": instance()},
        ))
        self.assertEqual(len(self.engine.desired), 1)
        self.assertEqual(self.engine.clipped_out_of_world, 0)
        self.assertIn((0, 80, -1), self.engine.desired)

    def test_r8_03_new_session_bind_clears_stale_build_height(self):
        """R8-03: a new session must not inherit another binding's height clip."""
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 50})
        self.assertEqual(self.engine.build_max_y, 50)
        self.engine.bind({
            "session_id": "other-session",
            "world_id": "w",
            "dimension": "minecraft:the_nether",
            "anchor": [0, 64, 0],
            "owned": [],
        })
        self.assertIsNone(self.engine.build_min_y)
        self.assertIsNone(self.engine.build_max_y)

    def test_r9_same_session_bind_height_change_reclips_desired(self):
        """Same-session height shrink must re-clip existing desired before requeue."""
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.engine.scene(self.scene(meshes={"cube": cube()}, instances={"a": instance()}))
        self.assertEqual(len(self.engine.desired), 1)
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 50})
        self.assertEqual(self.engine.desired, {})
        self.assertEqual(self.engine.clipped_out_of_world, 1)
        self.assertEqual(self.engine.build_max_y, 50)

    def test_r10_02_height_shrink_then_expand_restores_desired(self):
        """R10-02: shrink then expand rebuilds desired from unclipped scene target."""
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.engine.scene(self.scene(meshes={"cube": cube()}, instances={"a": instance()}))
        self.assertEqual(len(self.engine.desired), 1)
        self.assertEqual(len(self.engine.scene_target), 1)
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 50})
        self.assertEqual(self.engine.desired, {})
        self.assertEqual(self.engine.clipped_out_of_world, 1)
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.assertEqual(len(self.engine.desired), 1)
        self.assertEqual(self.engine.clipped_out_of_world, 0)
        self.assertIn((0, 80, -1), self.engine.desired)

    def test_r10_02_height_change_drops_inflight_outside_range(self):
        """R10-02: inflight ops outside the new height must not keep dispatching."""
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.engine.scene(self.scene(meshes={"cube": cube()}, instances={"a": instance()}))
        batch = self.engine.batch("session")
        self.assertEqual(batch["type"], "batch")
        self.assertIsNotNone(self.engine.inflight)
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 50})
        self.assertIsNone(self.engine.inflight)
        self.assertEqual(self.engine.desired, {})

    def test_r11_03_undo_then_height_expand_does_not_restore_revoked(self):
        """R11-03: Desired = Clip(SceneTarget \\ Revoked) — undo survives height expand."""
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.engine.scene(self.scene(meshes={"cube": cube()}, instances={"a": instance()}))
        pos = next(iter(self.engine.desired))
        self.engine.undo({
            "session_id": "session",
            "positions": [list(pos)],
            "undo_id": "u1",
        })
        self.assertNotIn(pos, self.engine.desired)
        self.assertIn(pos, self.engine.revoked)
        self.assertNotIn(pos, self.engine.scene_target)
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 50})
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.assertNotIn(pos, self.engine.desired)
        self.assertEqual(self.engine.batch("session")["type"], "idle")

    def test_r11_03_undo_restart_then_height_expand(self):
        """Undo + Core restart + height expand must not requeue revoked cells."""
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            engine = Engine(state_path=path)
            binding = {
                "session_id": "session",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
                "build_min_y": -64,
                "build_max_y": 319,
            }
            engine.bind(binding)
            engine.scene(self.scene(meshes={"cube": cube()}, instances={"a": instance()}))
            pos = next(iter(engine.desired))
            engine.undo({"session_id": "session", "positions": [list(pos)], "undo_id": "u2"})
            restored = Engine(state_path=path)
            restored.bind(binding)
            restored.bind({**binding, "build_min_y": -64, "build_max_y": 50})
            restored.bind({**binding, "build_min_y": -64, "build_max_y": 319})
            self.assertNotIn(pos, restored.desired)
            self.assertIn(pos, restored.revoked)

    def test_r11_03_unsupported_scene_target_not_restored_by_height(self):
        """R11-03: snapshot sanitize drops illegal scene_target; height expand stays clean."""
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "core-state.json"
            path.write_text(
                '{"format":1,'
                '"binding":{"session_id":"session","world_id":"w",'
                '"dimension":"minecraft:overworld","anchor":[0,80,0]},'
                '"desired":[],"acknowledged":[],'
                '"scene_target":[[[0,80,0],"minecraft:tnt"],'
                '[[1,80,0],"minecraft:stone"]],'
                '"build_min_y":-64,"build_max_y":50}',
                encoding="utf-8",
            )
            engine = Engine(state_path=path)
            self.assertNotIn((0, 80, 0), engine.scene_target)
            self.assertEqual(engine.scene_target.get((1, 80, 0)), "minecraft:stone")
            # Same-session height expand rebuilds desired from sanitized scene_target only.
            engine.bind({
                "session_id": "session",
                "world_id": "w",
                "dimension": "minecraft:overworld",
                "anchor": [0, 80, 0],
                "build_min_y": -64,
                "build_max_y": 319,
            })
            self.assertNotIn((0, 80, 0), engine.desired)
            self.assertNotIn((0, 80, 0), engine.scene_target)
            self.assertEqual(engine.desired.get((1, 80, 0)), "minecraft:stone")

    def test_r11_03_clear_revoked_allows_regen_after_undo_height(self):
        """clear_revoked=true after undo+height must allow explicit regeneration."""
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.engine.scene(self.scene(meshes={"cube": cube()}, instances={"a": instance()}))
        pos = next(iter(self.engine.desired))
        self.engine.undo({
            "session_id": "session",
            "positions": [list(pos)],
            "undo_id": "u3",
        })
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 50})
        self.engine.bind({**self.binding, "build_min_y": -64, "build_max_y": 319})
        self.assertNotIn(pos, self.engine.desired)
        self.engine.scene(self.scene(
            meshes={"cube": cube()},
            instances={"a": instance()},
            replace=True,
            clear_revoked=True,
        ))
        self.assertIn(pos, self.engine.desired)
        self.assertNotIn(pos, self.engine.revoked)

    def test_e29_p02_noop_scene_skips_durable_checkpoint(self):
        """Unchanged scene content keeps revision and skips snapshot rewrite."""
        self.initial()
        rev = self.engine.revision
        with patch.object(self.engine, "_durable_checkpoint") as checkpoint:
            status = self.engine.scene(self.scene(
                meshes={"cube": cube()},
                instances={"a": instance()},
                replace=False,
            ))
            checkpoint.assert_not_called()
        self.assertEqual(self.engine.revision, rev)
        self.assertEqual(status["revision"], rev)
        self.assertEqual(self.engine.perf.get("scene_storage_skipped"), 1)

    def test_noop_scene_skips_checkpoint_even_with_inflight(self):
        """Same-model resubmit mid-sync must not retire inflight or rewrite snapshot."""
        self.initial()
        batch = self.engine.batch("session")
        self.assertIsNotNone(self.engine.inflight)
        rev = self.engine.revision
        inflight_id = self.engine.inflight["batch_id"]
        with patch.object(self.engine, "_durable_checkpoint") as checkpoint:
            status = self.engine.scene(self.scene(
                meshes={"cube": cube()},
                instances={"a": instance()},
                replace=False,
            ))
            checkpoint.assert_not_called()
        self.assertEqual(self.engine.revision, rev)
        self.assertEqual(status["revision"], rev)
        self.assertEqual(self.engine.perf.get("scene_storage_skipped"), 1)
        self.assertIsNotNone(self.engine.inflight)
        self.assertEqual(self.engine.inflight["batch_id"], inflight_id)
        self.assertEqual(batch["batch_id"], inflight_id)

    def test_e29_p03_unit_cache_reused_on_contribution_hit(self):
        """Cached contribution geometry must not rebuild connected unit maps."""
        self.initial()
        self.assertTrue(self.engine._instance_unit_maps)
        before = dict(self.engine._instance_unit_maps)
        with patch("su2mc_core.engine.assign_unit_ids", side_effect=AssertionError("unit rebuild")):
            self.engine.scene(self.scene(
                meshes={"cube": cube()},
                instances={"a": instance()},
                replace=False,
            ))
        self.assertEqual(self.engine._instance_unit_maps, before)

    def test_r8_02_ownership_stats_cached_until_maps_change(self):
        """R8-02: orphan/matched counts recompute only after ack/desired mutations."""
        self.initial()
        self.drain()
        first = self.engine.status()
        cached = self.engine._ownership_stats
        self.assertIsNotNone(cached)
        second = self.engine.status()
        self.assertEqual(first["orphan_blocks"], second["orphan_blocks"])
        self.assertIs(self.engine._ownership_stats, cached)
        # Shrink desired → orphan appears; cache must refresh.
        self.engine.desired = {}
        self.engine._invalidate_ownership_stats()
        self.engine.requeue()
        status = self.engine.status()
        self.assertGreaterEqual(status["orphan_blocks"], 1)
        self.assertIsNot(self.engine._ownership_stats, cached)

    def test_retired_batch_and_ack_indexes_are_bounded(self):
        with patch("su2mc_core.engine.MAX_RETIRED_BATCHES",2), \
                patch("su2mc_core.engine.MAX_RETIRED_ACKS",2):
            self.engine.retired={str(i):{"batch_id":str(i),"operations":[]} for i in range(3)}
            self.engine.retired_acks={str(i):"fingerprint" for i in range(3)}
            self.engine._trim_retired()
        self.assertEqual(list(self.engine.retired),["1","2"])
        self.assertEqual(list(self.engine.retired_acks),["1","2"])

    def test_same_session_bind_reconciles_owned_from_minecraft(self):
        self.initial()
        self.drain()
        owned = [{"pos":[9,80,-1],"block":"minecraft:stone"}]
        status = self.engine.bind({**self.binding, "owned":owned})
        self.assertEqual(self.engine.acknowledged,{(9,80,-1):"minecraft:stone"})
        self.assertEqual(status["owned_blocks"],1)
        self.assertTrue(self.engine.remaining)

    def test_new_session_resubmission_requeues_only_unapplied_positions(self):
        scene=self.scene(meshes={"cube":cube()},instances={"a":instance(),"b":instance(1)})
        self.engine.scene(scene)
        old_batch=self.engine.batch("session")
        owned=[{"pos":old_batch["operations"][0]["pos"],"block":"minecraft:white_concrete"}]
        self.engine.bind({**self.binding,"session_id":"replacement","owned":owned})
        self.assertEqual(self.engine.batch("replacement")["type"],"idle")
        self.engine.scene({**scene,"session_id":"replacement","request_id":"replacement",
                           "base_revision":0,"replace":True})
        self.assertEqual(self.engine.batch("replacement")["operations"],old_batch["operations"][1:])

    def test_undo_is_not_recreated_by_scene_or_reconnect(self):
        self.initial()
        self.drain()
        self.engine.undo({"session_id":"session","positions":[[0,80,-1]]})
        self.assertEqual(self.engine.desired,{})
        self.engine.scene(self.scene())
        self.assertEqual(self.drain(),[])
        self.engine.bind({**self.binding,"session_id":"replacement"})
        self.engine.scene({
            **self.scene(meshes={"cube":cube()},instances={"a":instance()}),
            "session_id":"replacement",
            "base_revision":0,
            "replace":True,
        })
        self.assertEqual(self.engine.desired,{})
        self.assertEqual(self.engine.batch("replacement")["type"],"idle")

    def test_clear_revoked_allows_manual_resync(self):
        self.initial()
        self.drain()
        self.engine.undo({"session_id":"session","positions":[[0,80,-1]]})
        self.assertEqual(self.engine.desired,{})
        self.engine.scene(self.scene(meshes={"cube":cube()},instances={"a":instance()},
                                     replace=True,clear_revoked=True))
        ops=self.drain()
        self.assertIn({"pos":[0,80,-1],"op":"set","block":"minecraft:white_concrete"}, ops)
        self.assertEqual(self.engine.acknowledged.get((0,80,-1)),"minecraft:white_concrete")
        self.assertEqual(self.engine.revoked,set())

    def test_clear_revoked_requires_bool_and_bumps_epoch(self):
        self.initial()
        self.drain()
        self.assertEqual(self.engine.revoke_epoch, 0)
        with self.assertRaises(ValueError):
            self.engine.scene(self.scene(clear_revoked=1))
        self.engine.undo({"session_id":"session","positions":[[0,80,-1]]})
        self.engine.scene(self.scene(meshes={"cube":cube()},instances={"a":instance()},
                                     replace=True,clear_revoked=True))
        self.assertEqual(self.engine.revoke_epoch, 1)
        self.engine.undo({"session_id":"session","positions":[[0,80,-1]],"epoch":0})
        self.assertNotIn((0,80,-1), self.engine.revoked)
        self.engine.undo({"session_id":"session","positions":[[0,80,-1]],"epoch":1})
        self.assertIn((0,80,-1), self.engine.revoked)

    def test_stale_undo_reconciles_acknowledged_without_revoking(self):
        self.initial()
        self.drain()
        self.assertEqual(self.engine.acknowledged.get((0, 80, -1)), "minecraft:white_concrete")
        self.engine.scene(self.scene(meshes={"cube": cube()}, instances={"a": instance()},
                                     replace=True, clear_revoked=True))
        self.drain()
        self.assertEqual(self.engine.revoke_epoch, 1)
        self.assertEqual(self.engine.desired.get((0, 80, -1)), "minecraft:white_concrete")
        self.assertEqual(self.engine.acknowledged.get((0, 80, -1)), "minecraft:white_concrete")
        # D5-R14: late stale-epoch undo clears ack (keep desired) so SET redispatches.
        self.engine.undo({"session_id": "session", "positions": [[0, 80, -1]], "epoch": 0, "undo_id": "late-1"})
        self.assertNotIn((0, 80, -1), self.engine.revoked)
        self.assertEqual(self.engine.desired.get((0, 80, -1)), "minecraft:white_concrete")
        self.assertNotIn((0, 80, -1), self.engine.acknowledged)
        ops = self.drain()
        self.assertIn({"pos": [0, 80, -1], "op": "set", "block": "minecraft:white_concrete"}, ops)
        self.assertEqual(self.engine.acknowledged.get((0, 80, -1)), "minecraft:white_concrete")
        # Idempotent same undo_id: no further revoke / no second redispath.
        self.engine.undo({"session_id": "session", "positions": [[0, 80, -1]], "epoch": 0, "undo_id": "late-1"})
        self.assertEqual(self.drain(), [])

    def test_undo_id_rejects_mutated_payload(self):
        self.initial()
        self.drain()
        self.engine.undo({"session_id": "session", "positions": [[0, 80, -1]], "epoch": 0, "undo_id": "u-mut"})
        with self.assertRaises(Conflict):
            self.engine.undo({
                "session_id": "session",
                "positions": [[0, 80, -1], [1, 80, -1]],
                "epoch": 0,
                "undo_id": "u-mut",
            })

    def test_undo_id_eviction_is_fifo(self):
        self.initial()
        self.drain()
        for index in range(260):
            self.engine.undo({
                "session_id": "session",
                "positions": [[index, 80, -1]],
                "epoch": 0,
                "undo_id": f"fifo-{index}",
            })
        self.assertEqual(len(self.engine.processed_undo_order), 256)
        self.assertNotIn("fifo-0", self.engine.processed_undo_ids)
        self.assertIn("fifo-259", self.engine.processed_undo_ids)

    def test_undo_rejects_future_epoch(self):
        self.initial()
        with self.assertRaises(ValueError):
            self.engine.undo({"session_id": "session", "positions": [[0, 80, -1]], "epoch": 9, "undo_id": "future"})

    def test_undo_duplicate_retries_persist_after_flush_failure(self):
        from su2mc_core.engine import RECOVERY_REQUIRED
        self.initial()
        self.drain()
        failures = {"n": 0}
        real_checkpoint = self.engine._durable_checkpoint

        def flaky_checkpoint(**kwargs):
            if failures["n"] == 0:
                failures["n"] += 1
                raise OSError("disk full")
            return real_checkpoint(**kwargs)

        with patch.object(self.engine, "_durable_checkpoint", side_effect=flaky_checkpoint):
            with self.assertRaises(Conflict) as raised:
                self.engine.undo({
                    "session_id": "session",
                    "positions": [[0, 80, -1]],
                    "epoch": 0,
                    "undo_id": "persist-retry",
                })
            self.assertEqual(raised.exception.code, RECOVERY_REQUIRED)
        self.assertIn("persist-retry", self.engine.processed_undo_ids)
        self.assertIsNotNone(self.engine.recovery_error)
        # Duplicate must durable-checkpoint again before returning success.
        persisted = {"n": 0}
        real2 = self.engine._durable_checkpoint

        def counting_checkpoint(**kwargs):
            persisted["n"] += 1
            return real2(**kwargs)

        with patch.object(self.engine, "_durable_checkpoint", side_effect=counting_checkpoint):
            status = self.engine.undo({
                "session_id": "session",
                "positions": [[0, 80, -1]],
                "epoch": 0,
                "undo_id": "persist-retry",
            })
        # D5-R13: idempotent flush + post-restore ready snapshot.
        self.assertEqual(persisted["n"], 2)
        self.assertIsNone(self.engine.recovery_error)
        self.assertTrue(self.engine.ready)
        self.assertIn("pending", status)

    def test_incremental_matches_fresh_for_rotation_scaling_and_delete(self):
        self.initial(); self.drain()
        for step in range(10):
            angle=step*0.2
            matrix=[2*math.cos(angle),-math.sin(angle),0,step/4,2*math.sin(angle),math.cos(angle),0,0,0,0,0.5,0,0,0,0,1]
            data=self.scene(instances={"a":{"mesh_id":"cube","transform":matrix}})
            self.engine.scene(data); self.drain()
            fresh=Engine(); fresh.bind(self.binding)
            fresh.scene({**data,"base_revision":0,"meshes":{"cube":cube()},"replace":True})
            self.assertEqual(self.engine.desired,fresh.desired)
            self.assertTrue(set(fresh.desired)<=set(self.engine.acknowledged))


class HttpTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server=ThreadingHTTPServer(("127.0.0.1",0),handler_factory(Engine(),"test-token"))
        cls.thread=threading.Thread(target=cls.server.serve_forever,daemon=True);cls.thread.start()
        cls.url=f"http://127.0.0.1:{cls.server.server_port}"

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown();cls.server.server_close();cls.thread.join()

    def test_auth_required(self):
        with self.assertRaises(urllib.error.HTTPError) as result: urllib.request.urlopen(self.url+"/v1/status")
        self.assertEqual(result.exception.code,401)

    def test_status_and_rejected_browser_origin(self):
        headers={"Authorization":"Bearer test-token"}
        with urllib.request.urlopen(urllib.request.Request(self.url+"/v1/status",headers=headers)) as response:
            self.assertEqual(json.load(response)["protocol"],1)
        with self.assertRaises(urllib.error.HTTPError) as result:
            urllib.request.urlopen(urllib.request.Request(self.url+"/v1/status",headers={**headers,"Origin":"http://example.com"}))
        self.assertEqual(result.exception.code,403)

    def test_full_http_cube_roundtrip(self):
        def call(path,data=None):
            req=urllib.request.Request(self.url+path,data=None if data is None else json.dumps(data).encode(),headers={"Authorization":"Bearer test-token","Content-Type":"application/json", "Origin":"null", "X-SU2MC-Client":"sketchup"})
            with urllib.request.urlopen(req) as response:return json.load(response)
        call('/v1/bind',{"world_id":"http-world","session_id":"http-session","dimension":"minecraft:overworld","anchor":[0,80,0]})
        status=call('/v1/scene',{"session_id":"http-session","request_id":"one","base_revision":0,"replace":True,"meshes":{"cube":cube()},"instances":{"a":instance()},"deleted":[],"scale":1,"origin":[0,0,0],"block":"minecraft:white_concrete"})
        self.assertEqual(status['target_blocks'],1)
        batch=call('/v1/batch?session=http-session')
        call('/v1/ack',{"session_id":"http-session","batch_id":batch['batch_id'],"results":["ok"]})
        self.assertEqual(call('/v1/status')['pending'],0)

    def test_native_sketchup_origin_with_pairing_is_accepted(self):
        headers={'Authorization':'Bearer test-token', 'Origin':'null', 'X-SU2MC-Client':'sketchup'}
        request=urllib.request.Request(self.url+'/v1/status',headers=headers)
        with urllib.request.urlopen(request) as response:
            data=json.load(response)
            self.assertEqual(data['protocol'],1)
            self.assertTrue(data['core_version'])
        request=urllib.request.Request(self.url+'/v1/status',headers={**headers,'Authorization':'Bearer wrong'})
        with self.assertRaises(urllib.error.HTTPError) as result:
            urllib.request.urlopen(request)
        self.assertEqual(result.exception.code,401)

    def test_web_preflight_is_not_allowed(self):
        request=urllib.request.Request(self.url+'/v1/status',method='OPTIONS',headers={
            'Origin':'https://example.com','Access-Control-Request-Headers':'authorization,x-su2mc-client'})
        with self.assertRaises(urllib.error.HTTPError) as result:
            urllib.request.urlopen(request)
        self.assertEqual(result.exception.code,501)


if __name__=='__main__': unittest.main()
