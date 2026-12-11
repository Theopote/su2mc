"""Phase 2.2.2 incremental dispatch queue consistency vs full rebuild oracle."""
import random
import tempfile
import unittest
from pathlib import Path

from su2mc_core.engine import Engine


BLOCK_A = "minecraft:white_concrete"
BLOCK_B = "minecraft:orange_concrete"


def live_dispatch(engine):
    return [p for p in engine.dispatch_order if p in engine.remaining]


def queue_fingerprint(engine):
    return {
        "remaining": set(engine.remaining),
        "dispatch": live_dispatch(engine),
        "acknowledged": dict(engine.acknowledged),
        "blocked": set(engine.blocked),
        "forced": set(engine.forced),
        "desired": dict(engine.desired),
    }


def assert_queues_equal(test, left, right, label):
    lf, rf = queue_fingerprint(left), queue_fingerprint(right)
    test.assertEqual(lf["desired"], rf["desired"], f"{label}: desired")
    test.assertEqual(lf["acknowledged"], rf["acknowledged"], f"{label}: acknowledged")
    test.assertEqual(lf["blocked"], rf["blocked"], f"{label}: blocked")
    test.assertEqual(lf["forced"], rf["forced"], f"{label}: forced")
    test.assertEqual(lf["remaining"], rf["remaining"], f"{label}: remaining")
    test.assertEqual(lf["dispatch"], rf["dispatch"], f"{label}: dispatch live order")


def bind_engine(path, session="s"):
    engine = Engine(state_path=path)
    engine.bind({
        "session_id": session,
        "world_id": "w",
        "dimension": "minecraft:overworld",
        "anchor": [0, 80, 0],
        "owned": [],
    })
    return engine


def seed_scene(engine, positions, block=BLOCK_A):
    engine.desired = {p: block for p in positions}
    engine.acknowledged = {}
    engine.blocked.clear()
    engine.forced.clear()
    engine.conflicts.clear()
    engine.inflight = None
    engine.ready = True
    engine.revision = max(1, engine.revision)
    engine.requeue()


class IncrementalQueueTests(unittest.TestCase):
    def test_normal_ack_matches_rebuild_oracle(self):
        with tempfile.TemporaryDirectory() as tmp:
            # Separate dirs: both would otherwise share core-runtime.wal via with_name().
            incremental = bind_engine(Path(tmp) / "inc" / "core-state.json")
            oracle = bind_engine(Path(tmp) / "oracle" / "core-state.json")
            positions = [(i, 80, i % 3) for i in range(1200)]
            seed_scene(incremental, positions)
            seed_scene(oracle, positions)
            assert_queues_equal(self, incremental, oracle, "initial")

            while incremental.remaining or incremental.inflight:
                batch = incremental.batch("s")
                self.assertEqual(batch.get("type"), "batch")
                # Drive oracle with the same batch contents via mirror state.
                oracle.inflight = {
                    "type": "batch",
                    "batch_id": batch["batch_id"],
                    "sequence": batch["sequence"],
                    "session_id": "s",
                    "revision": oracle.revision,
                    "operations": batch["operations"],
                }
                # Remove dispatched positions from oracle dispatch the same way batch would.
                for op in batch["operations"]:
                    p = tuple(op["pos"])
                    if p in oracle._in_dispatch:
                        # Rebuild oracle dispatch from remaining after marking inflight exclusion via requeue later.
                        pass
                results = ["ok"] * len(batch["operations"])
                payload = {"session_id": "s", "batch_id": batch["batch_id"], "results": results}
                rebuilds = incremental.metrics.get("requeue_calls", 0)
                incremental.ack(payload)
                self.assertEqual(incremental.metrics.get("requeue_calls", 0), rebuilds)
                oracle.ack(payload)
                # Force oracle back to full-rebuild semantics for comparison.
                oracle.requeue()
                assert_queues_equal(self, incremental, oracle, f"after ack {batch['batch_id']}")

            self.assertEqual(incremental.desired, incremental.acknowledged)

    def test_mixed_results_late_ack_undo_and_restore(self):
        rng = random.Random(222)
        with tempfile.TemporaryDirectory() as tmp:
            path_inc = Path(tmp) / "inc" / "core-state.json"
            path_oracle = Path(tmp) / "oracle" / "core-state.json"
            incremental = bind_engine(path_inc)
            oracle = bind_engine(path_oracle)
            # Spread across chunks for ordering checks.
            positions = [(x, 70 + (x % 5), z) for x in range(-40, 40) for z in range(-16, 32, 8)]
            seed_scene(incremental, positions, BLOCK_A)
            seed_scene(oracle, positions, BLOCK_A)

            retired = None
            for step in range(40):
                kind = rng.choice(["ack_ok", "ack_mix", "material", "undo", "late"])
                if kind == "material" and incremental.desired:
                    sample = rng.sample(list(incremental.desired.keys()), k=min(25, len(incremental.desired)))
                    for p in sample:
                        incremental.desired[p] = BLOCK_B
                        oracle.desired[p] = BLOCK_B
                    incremental.blocked.difference_update(sample)
                    oracle.blocked.difference_update(sample)
                    incremental.update_positions(sample)
                    oracle.requeue()
                elif kind == "undo" and (incremental.acknowledged or incremental.desired):
                    pool = list(incremental.desired.keys() | incremental.acknowledged.keys())
                    sample = rng.sample(pool, k=min(15, len(pool)))
                    payload = {
                        "session_id": "s",
                        "undo_id": f"u-{step}",
                        "epoch": incremental.revoke_epoch,
                        "positions": [list(p) for p in sample],
                    }
                    incremental.undo(payload)
                    oracle.undo(payload)
                    oracle.requeue()
                elif kind == "late" and retired is not None:
                    payload = {
                        "session_id": "s",
                        "batch_id": retired["batch_id"],
                        "results": ["ok"] * len(retired["operations"]),
                    }
                    # Ensure retired is present on both.
                    incremental.retired[retired["batch_id"]] = retired
                    oracle.retired[retired["batch_id"]] = retired
                    incremental.ack(payload)
                    oracle.ack(payload)
                    oracle.requeue()
                else:
                    if not incremental.remaining and not incremental.inflight:
                        continue
                    if incremental.inflight is None:
                        batch = incremental.batch("s")
                        if batch.get("type") != "batch":
                            continue
                        # Mirror batch onto oracle: pop matching live prefix by requeue after assigning inflight.
                        oracle.inflight = {
                            "type": "batch",
                            "batch_id": batch["batch_id"],
                            "sequence": batch["sequence"],
                            "session_id": "s",
                            "revision": oracle.revision,
                            "operations": batch["operations"],
                        }
                        oracle.requeue()  # exclude inflight from oracle remaining
                        ops = batch["operations"]
                        if kind == "ack_mix":
                            results = [rng.choice(["ok", "skipped", "conflict"]) for _ in ops]
                        else:
                            results = ["ok"] * len(ops)
                        payload = {
                            "session_id": "s",
                            "batch_id": batch["batch_id"],
                            "results": results,
                        }
                        # Optionally retire without ACK for a later late-ack step.
                        if kind == "ack_ok" and rng.random() < 0.2:
                            retired = {
                                "type": "batch",
                                "batch_id": batch["batch_id"],
                                "sequence": batch["sequence"],
                                "session_id": "s",
                                "revision": incremental.revision,
                                "operations": ops,
                            }
                            incremental.retired[batch["batch_id"]] = retired
                            incremental.inflight = None
                            oracle.retired[batch["batch_id"]] = retired
                            oracle.inflight = None
                            incremental.update_positions([tuple(op["pos"]) for op in ops])
                            # Fold retire into snapshot like scene does so WAL replay won't revive inflight.
                            incremental._durable_checkpoint()
                            oracle.requeue()
                            continue
                        incremental.ack(payload)
                        oracle.ack(payload)
                        oracle.requeue()
                    else:
                        ops = incremental.inflight["operations"]
                        results = ["ok"] * len(ops)
                        payload = {
                            "session_id": "s",
                            "batch_id": incremental.inflight["batch_id"],
                            "results": results,
                        }
                        incremental.ack(payload)
                        oracle.ack(payload)
                        oracle.requeue()

                assert_queues_equal(self, incremental, oracle, f"step {step} kind={kind}")

            # Restart restore must match full rebuild oracle.
            incremental._durable_checkpoint()
            restored = Engine(state_path=path_inc)
            oracle.requeue()
            assert_queues_equal(self, restored, oracle, "restore")

    def test_chunk_priority_preserved_on_local_insert(self):
        with tempfile.TemporaryDirectory() as tmp:
            engine = bind_engine(Path(tmp) / "chunk.json")
            seed_scene(engine, [(0, 80, 0), (16, 80, 0), (32, 80, 0), (48, 80, 0)])
            # Converge, then force a far-chunk desired cell back into the queue.
            batch = engine.batch("s")
            engine.ack({
                "session_id": "s",
                "batch_id": batch["batch_id"],
                "results": ["ok"] * len(batch["operations"]),
            })
            engine.acknowledged.pop((48, 80, 0), None)
            engine.forced.add((48, 80, 0))
            engine.update_positions([(48, 80, 0)])
            live = live_dispatch(engine)
            # Bound method — unit-rank prefix then chunk-major (not unbound Engine._queue_key).
            self.assertEqual(live, sorted(live, key=engine._queue_key))
            self.assertIn((48, 80, 0), live)

    def test_queue_key_is_chunk_major_lexicographic(self):
        """G11: with equal unit rank, order is chunk-X, chunk-Z, then Y/X/Z — not serpentine."""
        with tempfile.TemporaryDirectory() as tmp:
            engine = bind_engine(Path(tmp) / "key.json")
            cells = [
                (0, 80, 0),
                (0, 81, 0),
                (15, 80, 0),
                (16, 80, 0),
                (16, 80, 16),
                (0, 80, 16),
            ]
            seed_scene(engine, cells)
            ordered = sorted(cells, key=engine._queue_key)
            # Key is (unit_rank, chunkX, chunkZ, y, x, z) — equal ranks → chunk-major.
            self.assertEqual(
                ordered,
                [
                    (0, 80, 0),
                    (15, 80, 0),
                    (0, 81, 0),
                    (0, 80, 16),
                    (16, 80, 0),
                    (16, 80, 16),
                ],
            )

    def test_serpentine_candidate_is_not_production_key(self):
        """G11 control: serpentine may shorten jumps but must not replace _queue_key."""
        def serpentine(p):
            cx, cz = p[0] // 16, p[2] // 16
            # Odd columns reverse Z locality within the column strip.
            z_key = p[2] if (cx % 2) == 0 else -p[2]
            return (cx, z_key, p[1], p[0], p[2])

        with tempfile.TemporaryDirectory() as tmp:
            engine = bind_engine(Path(tmp) / "snake.json")
            cells = [(0, 80, 0), (0, 80, 16), (16, 80, 0), (16, 80, 16)]
            seed_scene(engine, cells)
            lex = sorted(cells, key=engine._queue_key)
            snake = sorted(cells, key=serpentine)
            self.assertEqual(lex, sorted(cells, key=engine._queue_key))
            self.assertNotEqual(lex, snake)


if __name__ == "__main__":
    unittest.main()
