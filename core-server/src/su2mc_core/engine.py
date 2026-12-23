"""One world binding, repeatable air-only stamps and incremental geometry cache."""

from collections import ChainMap, OrderedDict, deque
from collections.abc import Mapping
import copy
import hashlib
import json
import logging
import os
import shutil
import threading
import uuid
import time
from pathlib import Path

from .geometry import assign_unit_ids, validate_mesh, vector, voxelize
from .colors import FAMILIES, DEFAULT_PALETTE, candidates, nearest, normalize_exclude, rgb, rgba, color_or_block
from .palette import PALETTE, PALETTE_VERSION, CATALOG, CATEGORY_LABELS, CATEGORY_BLOCKS, BLOCK_ALLOWLIST
from .persistence import (
    CHECKPOINT_TX_INTERVAL,
    CHECKPOINT_WAL_BYTES,
    Persistence,
    PersistenceError,
    business_fingerprint,
    load_snapshot,
    write_snapshot,
)
from .reverse import mesh_area

IDENTITY = [1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1]
BLOCKS = set(BLOCK_ALLOWLIST)
MAX_VOXEL_WORK = 2_000_000
MAX_CONTRIBUTION_CELLS = 1_000_000
MAX_SCENE_SECONDS = 120
MAX_RETIRED_BATCHES = 32
MAX_RETIRED_ACKS = 64
# Sparse ownership-op floors without acknowledged material (RELEASE/undo/bind drops).
MAX_ACK_SEQ_TOMBSTONES = 64
# Singleplayer pause / "Can't keep up" often exceeds 15s without a true disconnect.
MC_ONLINE_LEASE_SECONDS = 60


class Conflict(ValueError):
    def __init__(self, message, code=None):
        super().__init__(message)
        self.code = code


MATERIAL_CACHE_LIMIT = 4096
RECOVERY_REQUIRED = "RECOVERY_REQUIRED"


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()).hexdigest()


def position(value):
    vector(value, 3)
    if any(type(v) is not int or abs(v) > 30_000_000 for v in value):
        raise ValueError("Invalid block position")
    return tuple(value)


class Engine:
    def __init__(self, clock=None, state_path=None, defer_restore: bool = False):
        self.clock = clock or time.monotonic
        self.last_mc_seen = None
        self.reverse_job = None
        self.reverse_receipt = None
        self.reverse_computing = threading.Lock()
        self.lock = threading.RLock()
        self.computing = threading.Lock()
        # S-2: serialize snapshot writers (sync durable + async periodic share primary/.tmp).
        self._checkpoint_io_lock = threading.Lock()
        self.binding = None
        self.revision = 0
        self.meshes = {}
        self.instances = {}
        self.contributions = {}
        self.settings = None
        self.desired = {}
        # pos -> unit id (instance path + connected-component index) for blob dispatch order
        self.desired_units = {}
        # Last scene target before world-height clip (R10-02: shrink then expand can restore).
        self.scene_target = {}
        self.scene_target_units = {}
        self._unit_rank = {}
        self.acknowledged = {}
        # Sparse seq floor per acknowledged cell (batch.sequence). Prevents older
        # late SET ACKs from overwriting newer orphan/matched materials (E30-D1-01).
        self.acknowledged_seq = {}
        self.conflicts = {}
        self.dispatch_order = deque()
        self._in_dispatch = set()  # membership for dispatch_order (lazy tombstones allowed)
        self.scene_job = None
        # Runtime-only: distinguishes concurrent compute attempts with the same request_id.
        # Never written to WAL / snapshot (E30-A-R02).
        self._active_worker_token = None
        # Token that already durable-checkpointed Scene for its request (E30-A-R04).
        self._worker_committed_token = None
        self._worker_committed_identity = None
        self.remaining = set()
        self.blocked = set()
        self.revoked = set()
        self.revoke_epoch = 0
        self.bind_generation = 0  # shared by direct /v1/bind and segmented bind commits
        # undo_id -> fingerprint; order tracks eviction (oldest first).
        self.processed_undo_ids = {}
        self.processed_undo_order = deque()
        self.skipped = 0
        self.inflight = None
        self.retired = {}
        self.retired_acks = {}
        self.forced = set()
        self.sequence = 0
        self.ready = False
        self.last_request = None
        self.last_ack = None
        # From MC bind: inclusive buildable Y. None = unknown (do not clip).
        self.build_min_y = None
        self.build_max_y = None
        self.clipped_out_of_world = 0
        # R8-02: (orphan, matched, owned) cache; None means dirty.
        self._ownership_stats = None
        # E29-P03: per-instance unit maps; invalidated when contribution geometry changes.
        self._instance_unit_maps = {}
        self.color_matches = []
        self.color_count = 0
        self.exclude = ()
        self.candidate_count = len(candidates(DEFAULT_PALETTE))
        self.metrics = {
            "mesh_uploads": 0,
            "recomputed_instances": 0,
            "applied": 0,
            "requeue_ms": 0.0,
            "requeue_calls": 0,
            "requeue_changed": 0,
            "queue_update_ms": 0.0,
            "queue_update_calls": 0,
            "queue_update_changed": 0,
            "persist_ms": 0.0,
            "persist_calls": 0,
            "persist_bytes": 0,
            "snapshot_bytes": 0,
            "snapshot_ms": 0.0,
            "snapshot_calls": 0,
            "backup_bytes": 0,
            "backup_ms": 0.0,
            "wal_bytes": 0,
            "wal_ms": 0.0,
            "wal_calls": 0,
            "wal_scan_ms": 0.0,
            "wal_scan_calls": 0,
            "wal_scan_bytes": 0,
            "wal_encode_ms": 0.0,
            "wal_write_ms": 0.0,
            "wal_fsync_ms": 0.0,
            "checkpoint_encode_ms": 0.0,
            "checkpoint_write_ms": 0.0,
            "compact_ms": 0.0,
            "compact_bytes": 0,
            "compact_calls": 0,
            "storage_ms": 0.0,
            "storage_bytes": 0,
            "restore_ms": 0.0,
            "scene_ms": 0.0,
            "scene_calls": 0,
            "voxelize_ms": 0.0,
            "voxelize_calls": 0,
            "scene_validate_ms": 0.0,
            "scene_diff_ms": 0.0,
            "geometry_hash_ms": 0.0,
            "material_map_ms": 0.0,
            "contribution_merge_ms": 0.0,
            "scene_storage_ms": 0.0,
            "mesh_count": 0,
            "instance_count": 0,
            "triangle_count": 0,
            "cached_instances": 0,
            "contribution_cells": 0,
            "target_blocks": 0,
            "geometry_hash_hits": 0,
            "geometry_hash_computes": 0,
            "geometry_hash_changed": 0,
            "material_cache_hits": 0,
            "material_cache_misses": 0,
            "voxel_probe_cells": 0,
        }
        self.perf = {}  # last-sample timings for status/diagnostics
        self.last_migration_warning = None
        self.direct_cancel_events = {}
        self.recovery_error = None
        # D5-R06: scoped undo persist failure — only matching session+undo_id may clear.
        self.undo_recovery = None
        self.mesh_geometry_hashes = {}
        # Bounded LRU: hit moves to end; evict from front.
        self._material_match_cache = OrderedDict()
        self.state_path = Path(state_path) if state_path else None
        # Defer WAL repair to bootstrap so corrupt complete records become recovery_error.
        self.store = Persistence(self.state_path, repair=False)
        self.checkpoint_lsn = 0
        self.last_applied_lsn = 0
        # PERF-03: periodic checkpoint requested by ACK, executed on next batch/idle under lock.
        self._periodic_checkpoint_pending = False
        # S-4: coalesce async checkpoint scheduling (single-flight thread).
        self._periodic_checkpoint_scheduled = False
        self.starting = False
        if defer_restore:
            self.starting = True
        else:
            self._bootstrap_persistence()

    def finish_bootstrap(self):
        """Complete deferred snapshot/WAL restore under lock (used by server startup)."""
        with self.lock:
            try:
                self._bootstrap_persistence()
            finally:
                self.starting = False

    @staticmethod
    def _encode_positions(value):
        return [[list(pos), item] for pos, item in value.items()]

    @staticmethod
    def _decode_positions(value):
        if not value:
            return {}
        result = {}
        for item in value:
            pos = item[0]
            if type(pos) is list and len(pos) == 3:
                x, y, z = pos
                if (
                    type(x) is int and type(y) is int and type(z) is int
                    and -30_000_000 <= x <= 30_000_000
                    and -30_000_000 <= y <= 30_000_000
                    and -30_000_000 <= z <= 30_000_000
                ):
                    result[(x, y, z)] = item[1]
                    continue
            result[position(pos)] = item[1]
        return result

    @staticmethod
    def _decode_position_set(value):
        if not value:
            return set()
        result = set()
        for pos in value:
            if type(pos) is list and len(pos) == 3:
                x, y, z = pos
                if (
                    type(x) is int and type(y) is int and type(z) is int
                    and -30_000_000 <= x <= 30_000_000
                    and -30_000_000 <= y <= 30_000_000
                    and -30_000_000 <= z <= 30_000_000
                ):
                    result.add((x, y, z))
                    continue
            result.add(position(pos))
        return result

    def _rebuild_mesh_geometry_hashes(self):
        self.mesh_geometry_hashes = {
            mesh_id: digest({"vertices": mesh["vertices"], "triangles": mesh["triangles"]})
            for mesh_id, mesh in self.meshes.items()
        }

    def _mesh_geometry_hash(self, mesh_id, mesh, *, force=False, store=None, committed=None):
        """Resolve geometry digest into ``store`` without mutating committed state.

        Returns (value, hit, computed, changed) where hit means served from
        committed/store without digest, computed means digest ran, changed means
        content differs from committed.
        """
        store = self.mesh_geometry_hashes if store is None else store
        committed = self.mesh_geometry_hashes if committed is None else committed
        if not force and mesh_id in store:
            return store[mesh_id], True, False, False
        if not force and mesh_id in committed:
            value = committed[mesh_id]
            store[mesh_id] = value
            return value, True, False, False
        value = digest({"vertices": mesh["vertices"], "triangles": mesh["triangles"]})
        previous = committed.get(mesh_id)
        store[mesh_id] = value
        return value, False, True, previous != value

    def _remember_material_match(self, key, entry):
        self._material_match_cache[key] = entry
        self._material_match_cache.move_to_end(key)
        while len(self._material_match_cache) > MATERIAL_CACHE_LIMIT:
            self._material_match_cache.popitem(last=False)

    def _material_cache_get(self, key):
        hit = self._material_match_cache.get(key)
        if hit is not None:
            self._material_match_cache.move_to_end(key)
        return hit

    def _resolve_material_color(
        self, color, families, exclude, mode, block, matches,
        *, cache_snapshot=None, new_cache_entries=None, cache_stats=None,
    ):
        """Map one triangle/instance color; uses cross-scene material LRU cache."""
        if color is None:
            return block
        if isinstance(color, str):
            mapped = color_or_block(color, BLOCKS)
            cache_key = ("id", mapped, families, exclude, mode, block, PALETTE_VERSION)
            if cache_snapshot is not None:
                hit = cache_snapshot.get(cache_key)
                if hit is None:
                    hit = {
                        "rgb": list(PALETTE.get(mapped, (0, 0, 0))),
                        "block": mapped,
                        "delta_e": 0.0,
                        "source": "material_id",
                    }
                    cache_snapshot[cache_key] = hit
                    if new_cache_entries is not None:
                        new_cache_entries[cache_key] = hit
                    if cache_stats is not None:
                        cache_stats[1] += 1
                elif cache_stats is not None:
                    cache_stats[0] += 1
            else:
                hit = self._material_cache_get(cache_key)
                if hit is None:
                    hit = {
                        "rgb": list(PALETTE.get(mapped, (0, 0, 0))),
                        "block": mapped,
                        "delta_e": 0.0,
                        "source": "material_id",
                    }
                    self._remember_material_match(cache_key, hit)
                    self.metrics["material_cache_misses"] = int(self.metrics.get("material_cache_misses", 0)) + 1
                else:
                    self.metrics["material_cache_hits"] = int(self.metrics.get("material_cache_hits", 0)) + 1
            matches[mapped] = hit
            return mapped
        source, alpha = rgba(color)
        cache_key = ("rgba" if alpha is not None else "rgb", source, alpha, families, exclude, mode, block, PALETTE_VERSION)
        if cache_snapshot is not None:
            hit = cache_snapshot.get(cache_key)
            if hit is None:
                mapped, distance = nearest(source, families, exclude, alpha=alpha)
                hit = {
                    "rgb": list(source),
                    "block": mapped,
                    "delta_e": round(distance, 3),
                    "source": CATALOG[mapped]["source"],
                }
                cache_snapshot[cache_key] = hit
                if new_cache_entries is not None:
                    new_cache_entries[cache_key] = hit
                if cache_stats is not None:
                    cache_stats[1] += 1
            elif cache_stats is not None:
                cache_stats[0] += 1
        else:
            hit = self._material_cache_get(cache_key)
            if hit is None:
                mapped, distance = nearest(source, families, exclude, alpha=alpha)
                hit = {
                    "rgb": list(source),
                    "block": mapped,
                    "delta_e": round(distance, 3),
                    "source": CATALOG[mapped]["source"],
                }
                self._remember_material_match(cache_key, hit)
                self.metrics["material_cache_misses"] = int(self.metrics.get("material_cache_misses", 0)) + 1
            else:
                self.metrics["material_cache_hits"] = int(self.metrics.get("material_cache_hits", 0)) + 1
        matches[(source, alpha)] = hit
        return hit["block"]

    def _clipped_delta_maps(self):
        """Sparse SceneTarget \\ Desired for snapshot (E30-B01). Runtime keeps full target."""
        delta = {
            pos: block
            for pos, block in self.scene_target.items()
            if pos not in self.desired
        }
        delta_units = {
            pos: unit
            for pos, unit in self.scene_target_units.items()
            if pos in delta
        }
        return delta, delta_units

    def _snapshot_value(self):
        clipped_delta, clipped_delta_units = self._clipped_delta_maps()
        return {
            "format": 1,
            "binding": self.binding,
            "revision": self.revision,
            "meshes": self.meshes,
            "instances": self.instances,
            "contributions": {
                key: self._encode_positions(cells)
                for key, cells in self.contributions.items()
            },
            "settings": list(self.settings) if self.settings else None,
            "desired": self._encode_positions(self.desired),
            "desired_units": self._encode_positions(self.desired_units),
            # E30-B01: persist sparse clipped_delta instead of full scene_target*.
            "clipped_delta": self._encode_positions(clipped_delta),
            "clipped_delta_units": self._encode_positions(clipped_delta_units),
            "acknowledged": self._encode_positions(self.acknowledged),
            "acknowledged_seq": self._encode_positions(self.acknowledged_seq),
            "conflicts": self._encode_positions(self.conflicts),
            "blocked": [list(item) for item in self.blocked],
            "revoked": [list(item) for item in self.revoked],
            "revoke_epoch": self.revoke_epoch,
            "bind_generation": self.bind_generation,
            "checkpoint_lsn": self.checkpoint_lsn,
            "processed_undo_ids": [
                {"id": undo_id, "fingerprint": self.processed_undo_ids[undo_id]}
                for undo_id in self.processed_undo_order
                if undo_id in self.processed_undo_ids
            ],
            "inflight": self.inflight,
            "retired": list(self.retired.values()),
            "retired_acks": self.retired_acks,
            "forced": [list(item) for item in self.forced],
            "scene_job": self.scene_job,
            "reverse_job": self.reverse_job,
            "reverse_receipt": self.reverse_receipt,
            "skipped": self.skipped,
            "ready": self.ready,
            "recovery_error": self.recovery_error,
            "undo_recovery": self.undo_recovery,
            "sequence": self.sequence,
            "last_request": self.last_request,
            "last_ack": self.last_ack,
            "metrics": self.metrics,
            "exclude": list(self.exclude),
            "candidate_count": self.candidate_count,
            "color_count": self.color_count,
            "color_matches": self.color_matches,
            "migration_warning": self.last_migration_warning,
            "build_min_y": self.build_min_y,
            "build_max_y": self.build_max_y,
            "clipped_out_of_world": self.clipped_out_of_world,
        }

    def _apply_persist_stats(self, stats):
        self.metrics["persist_ms"] = round(
            self.metrics.get("persist_ms", 0.0) + stats.get("persist_ms", 0.0), 3
        )
        self.metrics["persist_calls"] = int(self.metrics.get("persist_calls", 0)) + 1
        # persist_bytes = snapshot + backup + wal for this call (documented alias / sum).
        self.metrics["persist_bytes"] = int(self.metrics.get("persist_bytes", 0)) + int(
            stats.get("persist_bytes", 0)
        )
        self.metrics["snapshot_bytes"] = int(self.metrics.get("snapshot_bytes", 0)) + int(
            stats.get("snapshot_bytes", 0)
        )
        self.metrics["snapshot_ms"] = round(
            self.metrics.get("snapshot_ms", 0.0) + stats.get("snapshot_ms", 0.0), 3
        )
        # PERF-02: count only real snapshot writes — bak promote alone must not inflate snapshot_calls.
        if stats.get("snapshot_bytes", 0) or stats.get("snapshot_ms", 0):
            self.metrics["snapshot_calls"] = int(self.metrics.get("snapshot_calls", 0)) + 1
        self.metrics["backup_bytes"] = int(self.metrics.get("backup_bytes", 0)) + int(
            stats.get("backup_bytes", 0)
        )
        self.metrics["backup_ms"] = round(
            self.metrics.get("backup_ms", 0.0) + stats.get("backup_ms", 0.0), 3
        )
        for key in (
            "wal_encode_ms", "wal_write_ms", "wal_fsync_ms",
            "checkpoint_encode_ms", "checkpoint_write_ms",
            "compact_ms", "wal_scan_ms",
        ):
            if key in stats:
                self.metrics[key] = round(self.metrics.get(key, 0.0) + stats.get(key, 0.0), 3)
        if "compact_bytes" in stats:
            self.metrics["compact_bytes"] = int(self.metrics.get("compact_bytes", 0)) + int(
                stats.get("compact_bytes", 0)
            )
            self.metrics["compact_calls"] = int(self.metrics.get("compact_calls", 0)) + 1
        if stats.get("wal_bytes") is not None and (
            stats.get("wal_bytes", 0) or stats.get("wal_ms", 0) or "lsn" in stats
        ):
            self.metrics["wal_bytes"] = int(self.metrics.get("wal_bytes", 0)) + int(
                stats.get("wal_bytes", 0)
            )
            self.metrics["wal_ms"] = round(
                self.metrics.get("wal_ms", 0.0) + stats.get("wal_ms", 0.0), 3
            )
            self.metrics["wal_calls"] = int(self.metrics.get("wal_calls", 0)) + 1
        # Pull cumulative scan counters from store when present.
        if hasattr(self, "store") and self.store is not None:
            for key in ("wal_scan_ms", "wal_scan_calls", "wal_scan_bytes",
                        "wal_encode_ms", "wal_write_ms", "wal_fsync_ms",
                        "compact_ms", "compact_bytes", "compact_calls"):
                if key in self.store.metrics:
                    self.metrics[key] = self.store.metrics[key]
        self.metrics["storage_ms"] = round(
            float(self.metrics.get("persist_ms", 0.0)) + float(self.metrics.get("compact_ms", 0.0)),
            3,
        )
        self.metrics["storage_bytes"] = int(self.metrics.get("persist_bytes", 0)) + int(
            self.metrics.get("compact_bytes", 0)
        )
        self.perf["persist_ms"] = round(stats.get("persist_ms", 0.0), 3)
        self.perf["persist_bytes"] = int(stats.get("persist_bytes", 0))
        self.perf["snapshot_bytes"] = int(stats.get("snapshot_bytes", 0))
        self.perf["backup_bytes"] = int(stats.get("backup_bytes", 0))
        self.perf["wal_bytes"] = int(stats.get("wal_bytes", 0))
        self.perf["wal_scan_ms"] = float(self.metrics.get("wal_scan_ms", 0.0))
        self.perf["wal_fsync_ms"] = float(self.metrics.get("wal_fsync_ms", 0.0))
        self.perf["storage_ms"] = float(self.metrics.get("storage_ms", 0.0))
        self.perf["storage_bytes"] = int(self.metrics.get("storage_bytes", 0))
        # E29-P02/P00-B: expose last checkpoint phase slices on perf.
        if "snapshot_build_ms" in stats:
            self.perf["scene_storage_build_ms"] = round(stats.get("snapshot_build_ms", 0.0), 3)
        if "checkpoint_encode_ms" in stats:
            self.perf["scene_storage_encode_ms"] = round(stats.get("checkpoint_encode_ms", 0.0), 3)
        if "checkpoint_write_ms" in stats:
            self.perf["scene_storage_write_ms"] = round(stats.get("checkpoint_write_ms", 0.0), 3)
        if "backup_ms" in stats:
            self.perf["scene_storage_bak_ms"] = round(stats.get("backup_ms", 0.0), 3)
        if "compact_ms" in stats:
            self.perf["scene_storage_compact_ms"] = round(stats.get("compact_ms", 0.0), 3)
        if "bak_promote_ms" in stats:
            self.perf["scene_storage_promote_ms"] = round(stats.get("bak_promote_ms", 0.0), 3)
            self.perf["scene_storage_promote_validate_ms"] = round(
                stats.get("bak_promote_validate_ms", 0.0), 3
            )
            self.perf["scene_storage_promote_copy_ms"] = round(
                stats.get("bak_promote_copy_ms", 0.0), 3
            )
        # Independent fsync is only available on WAL appends, not snapshot writes.
        if "wal_fsync_ms" in stats:
            self.perf["scene_storage_fsync_ms"] = round(stats.get("wal_fsync_ms", 0.0), 3)

    def _sync_store(self):
        if not self.state_path:
            return
        if self.store.state_path != self.state_path:
            # C-08: match restore/bind paths — never flip repair=True by default.
            self.store = Persistence(self.state_path, repair=False)
        self.store.checkpoint_lsn = self.checkpoint_lsn
        self.store.next_lsn = max(self.store.next_lsn, self.last_applied_lsn + 1)

    def _freeze_checkpoint_value(self, *, up_to: int | None = None):
        """Build a lock-free-safe snapshot dict (caller must hold ``engine.lock``).

        Position maps are freshly encoded; shared mutable roots are deep-copied so
        encode/write can proceed without holding the engine lock (S-3).
        """
        value = self._snapshot_value()
        stamped = self.last_applied_lsn if up_to is None else int(up_to)
        value["checkpoint_lsn"] = stamped
        # Shared refs that mutate under lock after we release:
        for key in (
            "meshes",
            "instances",
            "binding",
            "inflight",
            "scene_job",
            "reverse_job",
            "reverse_receipt",
            "metrics",
            "skipped",
            "last_request",
            "last_ack",
            "retired_acks",
            "undo_recovery",
            "settings",
        ):
            if key in value:
                value[key] = copy.deepcopy(value[key])
        value["retired"] = copy.deepcopy(value.get("retired") or [])
        return value, stamped

    def _write_full_snapshot(self, *, compact: bool, preserve_backup: bool = False):
        """Write full snapshot stamped with last_applied_lsn. Optionally compact WAL."""
        if not self.state_path:
            return {}
        self._sync_store()
        build_started = time.perf_counter()
        value, up_to = self._freeze_checkpoint_value()
        build_ms = (time.perf_counter() - build_started) * 1000.0
        if compact:
            stats = self.store.checkpoint(
                value,
                up_to_lsn=up_to,
                last_applied_lsn=self.last_applied_lsn,
                preserve_backup=preserve_backup,
                compact=True,
            )
        else:
            stats = self.store.write_snapshot(value, preserve_backup=preserve_backup)
            self.store.checkpoint_lsn = up_to
        self.checkpoint_lsn = up_to
        self.store.checkpoint_lsn = up_to
        stats = {**stats, "snapshot_build_ms": round(build_ms, 3)}
        self._apply_persist_stats(stats)
        return stats

    def _write_frozen_checkpoint(
        self,
        value: dict,
        up_to: int,
        *,
        preserve_backup: bool = False,
        compact: bool = True,
        tmp_tag: str | None = None,
    ):
        """Encode/write a pre-frozen snapshot. Must NOT hold ``engine.lock`` (S-3).

        Holds ``_checkpoint_io_lock`` only. Caller publishes LSN under engine.lock after.
        """
        if not self.state_path:
            return {}
        tag = tmp_tag or f"scene-{up_to}-{uuid.uuid4().hex[:8]}"
        with self._checkpoint_io_lock:
            known = None if self.store is None else self.store._cached_primary_lsn
            if known is not None and int(known) > int(up_to):
                return {
                    "snapshot_skipped": True,
                    "snapshot_skip_reason": "stale_lsn",
                    "snapshot_bytes": 0,
                    "persist_ms": 0.0,
                }
            # Repair WAL tail without engine.lock — store methods are process-local.
            if self.store is not None and (
                self.store.append_blocked or self.store._unreconciled_wal_offset is not None
            ):
                self.store.repair_wal_tail()
            if self.store is not None and int(up_to) < int(self.store.checkpoint_lsn):
                return {
                    "snapshot_skipped": True,
                    "snapshot_skip_reason": "stale_lsn",
                    "snapshot_bytes": 0,
                    "persist_ms": 0.0,
                }
            if compact and self.store is not None:
                stats = self.store.checkpoint(
                    value,
                    up_to_lsn=up_to,
                    last_applied_lsn=up_to,
                    preserve_backup=preserve_backup,
                    compact=True,
                )
            else:
                stats = write_snapshot(
                    Path(self.state_path),
                    value,
                    preserve_backup=preserve_backup,
                    tmp_tag=tag,
                    min_replace_lsn=up_to,
                    known_primary_lsn=known,
                )
                if not stats.get("snapshot_skipped") and self.store is not None:
                    self.store._cached_primary_lsn = int(up_to)
                    self.store.checkpoint_lsn = int(up_to)
            return stats or {}

    def persist(self):
        """Full snapshot write (undo / reverse / failed-scene). Advances LSN; no compact."""
        self._write_full_snapshot(compact=False)

    def persist_scene_job(self, job=None, *, checkpoint=True):
        """Lightweight WAL record for scene job lifecycle. No full snapshot.

        R11-01: publish memory only after WAL append succeeds. Periodic checkpoint
        failure after append leaves the durable job in place (do not roll back LSN).
        R14-01: restore-time demote passes checkpoint=False so a mid-restore
        compact cannot snapshot recovery gates as None.
        """
        pending = job if job is not None else self.scene_job
        if pending is None:
            return
        record = {
            "type": "scene_job",
            "session_id": pending["session_id"],
            "request_id": pending["request_id"],
            "state": pending["state"],
        }
        if pending.get("error") is not None:
            record["error"] = pending["error"]
        published = {
            "session_id": pending["session_id"],
            "request_id": pending["request_id"],
            "state": pending["state"],
        }
        if pending.get("error") is not None:
            published["error"] = pending["error"]
        if not self.state_path:
            self.scene_job = published
            return
        body = self._append_durable_transaction(record)
        self._mark_applied(body["lsn"])
        # Publish only after durable append — never leave a memory-only Computing.
        self.scene_job = published
        if not checkpoint:
            return
        try:
            self._maybe_checkpoint()
        except Exception as checkpoint_error:
            # Job WAL already durable; checkpoint is best-effort compaction.
            logging.error(
                "Scene job %s/%s state=%s WAL durable but checkpoint failed: %s",
                published["session_id"],
                published["request_id"],
                published["state"],
                checkpoint_error,
            )

    def _apply_scene_job_transaction(self, record):
        job = {
            "session_id": record["session_id"],
            "request_id": record["request_id"],
            "state": record["state"],
        }
        if record.get("error") is not None:
            job["error"] = record["error"]
        self.scene_job = job

    def _demote_interrupted_scene_job(self, *, durable=False):
        """After restart, in-flight compute cannot continue — mark failed.

        Memory-only demote is used after snapshot load (WAL may restore computing).
        After WAL replay, pass durable=True so the failed receipt survives the next restart.
        """
        if not self.scene_job or self.scene_job.get("state") != "computing":
            return
        failed = {
            "session_id": self.scene_job["session_id"],
            "request_id": self.scene_job["request_id"],
            "state": "failed",
            "error": "Core restarted during scene computation; submit the scene again",
        }
        self._active_worker_token = None
        if durable and self.state_path:
            try:
                # R14-01: WAL-only — never checkpoint during restore demote.
                self.persist_scene_job(failed, checkpoint=False)
                return
            except Exception:
                logging.exception(
                    "Durable demote of interrupted computing job failed session=%s request=%s",
                    failed["session_id"],
                    failed["request_id"],
                )
        self.scene_job = failed

    def _force_fail_computing_identity(self, identity, reason):
        """Fail-closed escape when reap finalize cannot publish (token mismatch).

        Caller holds ``engine.lock``. Only mutates the same session/request slot.
        Returns True when the job was forced to failed (memory and best-effort WAL).
        """
        session_id, request_id = identity[0], identity[1]
        job = self.scene_job
        if (
            not job
            or job.get("state") != "computing"
            or job.get("session_id") != session_id
            or job.get("request_id") != request_id
        ):
            return False
        failed = {
            "session_id": session_id,
            "request_id": request_id,
            "state": "failed",
            "error": reason,
        }
        self._active_worker_token = None
        if self.state_path:
            try:
                self.persist_scene_job(failed, checkpoint=False)
                return True
            except Exception:
                logging.exception(
                    "Force-fail computing WAL failed session=%s request=%s",
                    session_id,
                    request_id,
                )
        self.scene_job = failed
        return True

    def _append_durable_transaction(self, record):
        """Append one WAL record before applying memory. No-op store when ephemeral."""
        if not self.state_path:
            body = dict(record)
            body.setdefault("lsn", self.last_applied_lsn + 1)
            return body
        self._sync_store()
        body = self.store.append_transaction(record)
        self._apply_persist_stats({
            "wal_bytes": self.store.last.get("wal_bytes", 0),
            "wal_ms": self.store.last.get("wal_ms", 0.0),
            "wal_encode_ms": self.store.last.get("wal_encode_ms", 0.0),
            "wal_write_ms": self.store.last.get("wal_write_ms", 0.0),
            "wal_fsync_ms": self.store.last.get("wal_fsync_ms", 0.0),
            "persist_bytes": self.store.last.get("persist_bytes", 0),
            "persist_ms": self.store.last.get("persist_ms", 0.0),
            "snapshot_bytes": 0,
            "backup_bytes": 0,
            "lsn": body.get("lsn"),
        })
        return body

    def _durable_checkpoint(self, *, preserve_backup: bool = False, promote_bak: bool = False):
        """Write snapshot at last_applied_lsn and compact. Optionally promote bak via copy."""
        # S-2: take IO lock so async periodic cannot interleave on the same primary.
        with self._checkpoint_io_lock:
            return self._durable_checkpoint_locked(
                preserve_backup=preserve_backup, promote_bak=promote_bak
            )

    def _durable_checkpoint_locked(self, *, preserve_backup: bool = False, promote_bak: bool = False):
        """Caller must hold ``_checkpoint_io_lock``."""
        # R10-02: drop unreconciled failed-append tail before snapshot+compact so compact cannot
        # copy ghosts into a rewritten WAL and stale `_unreconciled_wal_offset` cannot mis-truncate.
        if self.store is not None and (
            self.store.append_blocked or self.store._unreconciled_wal_offset is not None
        ):
            self.store.repair_wal_tail()
        # When promote_bak=True, preserve existing .bak during primary replace to avoid
        # a wasted old-primary -> .bak copy+fsync that promote_primary_to_bak immediately overwrites.
        stats = self._write_full_snapshot(compact=True, preserve_backup=preserve_backup or promote_bak) or {}
        if promote_bak and self.state_path:
            # C-16: promote bak by copying primary — avoid a second full encode/compact cycle.
            self._sync_store()
            promote_stats = self.store.promote_primary_to_bak()
            stats = {**stats, **promote_stats}
            self._apply_persist_stats({
                "persist_ms": promote_stats.get("bak_promote_ms", 0.0),
                "persist_bytes": promote_stats.get("bak_promote_bytes", 0),
                "snapshot_bytes": 0,
                "backup_bytes": promote_stats.get("bak_promote_bytes", 0),
                "backup_ms": promote_stats.get("bak_promote_ms", 0.0),
                "bak_promote_ms": promote_stats.get("bak_promote_ms", 0.0),
                "bak_promote_validate_ms": promote_stats.get("bak_promote_validate_ms", 0.0),
                "bak_promote_copy_ms": promote_stats.get("bak_promote_copy_ms", 0.0),
            })
        # D9P-02: successful durable snapshot means WAL/base is consistent enough to accept appends.
        if self.store is not None:
            self.store.clear_append_block()
        return stats

    def _maybe_checkpoint(self):
        """S-4: never sync-pay checkpoint on the submit path — mark + schedule async."""
        if not self.state_path:
            return
        self._sync_store()
        tx_since = self.last_applied_lsn - self.checkpoint_lsn
        if tx_since >= CHECKPOINT_TX_INTERVAL or self.store.wal_size() >= CHECKPOINT_WAL_BYTES:
            logging.info(
                "checkpoint trigger reason=periodic_deferred tx_since=%s wal_bytes=%s lsn=%s",
                tx_since,
                self.store.wal_size(),
                self.last_applied_lsn,
            )
            self._periodic_checkpoint_pending = True
            self._schedule_background_checkpoint()

    def _schedule_background_checkpoint(self):
        """Start at most one background checkpoint thread (safe under or outside lock)."""
        if self._periodic_checkpoint_scheduled:
            return
        if not self._periodic_checkpoint_pending:
            return
        self._periodic_checkpoint_scheduled = True
        threading.Thread(
            target=self._safe_background_checkpoint,
            name="su2mc-deferred-checkpoint",
            daemon=True,
        ).start()

    def _prepare_periodic_checkpoint_job(self):
        """Under lock: if a periodic checkpoint is due, build an immutable snapshot job.

        Returns a job dict for lock-free encode/write, or None when not due / not pending.
        """
        if not self._periodic_checkpoint_pending:
            return None
        if not self.state_path:
            self._periodic_checkpoint_pending = False
            return None
        self._sync_store()
        tx_since = self.last_applied_lsn - self.checkpoint_lsn
        wal_bytes = self.store.wal_size()
        if tx_since < CHECKPOINT_TX_INTERVAL and wal_bytes < CHECKPOINT_WAL_BYTES:
            self._periodic_checkpoint_pending = False
            return None
        if self.store.append_blocked or self.store._unreconciled_wal_offset is not None:
            self.store.repair_wal_tail()
        value, up_to = self._freeze_checkpoint_value()
        self._periodic_checkpoint_pending = False
        logging.info(
            "checkpoint trigger reason=periodic_async tx_since=%s wal_bytes=%s lsn=%s",
            tx_since,
            wal_bytes,
            up_to,
        )
        return {
            "value": value,
            "up_to": up_to,
            "state_path": Path(self.state_path),
            "tmp_tag": f"ckpt-{up_to}-{uuid.uuid4().hex[:8]}",
        }

    def _apply_periodic_checkpoint_job(self, job, stats):
        """Under lock: publish LSN / metrics after a successful lock-free snapshot write."""
        if stats and stats.get("snapshot_skipped"):
            # Stale writer lost the race — keep pending so a fresher pass can run.
            self._periodic_checkpoint_pending = True
            return
        up_to = int(job["up_to"])
        if up_to < self.checkpoint_lsn:
            return
        self._sync_store()
        self.checkpoint_lsn = up_to
        self.store.checkpoint_lsn = up_to
        self._apply_persist_stats(stats or {})
        try:
            compact_stats = self.store.compact_wal(up_to)
            self._apply_persist_stats(compact_stats)
        except Exception as compact_error:
            logging.error("Periodic checkpoint compact failed after durable write: %s", compact_error)
        self.store.clear_append_block()

    def _run_deferred_periodic_checkpoint(self):
        """Sync path (tests / idle): prepare under current lock, write, then publish.

        Prefer ``_safe_background_checkpoint`` on production ack-next/batch so encode/write
        do not hold ``engine.lock``.
        """
        job = self._prepare_periodic_checkpoint_job()
        if job is None:
            return
        try:
            with self._checkpoint_io_lock:
                known = None if self.store is None else self.store._cached_primary_lsn
                stats = write_snapshot(
                    job["state_path"],
                    job["value"],
                    preserve_backup=False,
                    tmp_tag=job.get("tmp_tag"),
                    min_replace_lsn=job["up_to"],
                    known_primary_lsn=known,
                )
                if not stats.get("snapshot_skipped") and self.store is not None:
                    self.store._cached_primary_lsn = int(job["up_to"])
        except Exception as checkpoint_error:
            self._periodic_checkpoint_pending = True
            logging.error("Deferred periodic checkpoint failed: %s", checkpoint_error)
            return
        self._apply_periodic_checkpoint_job(job, stats)

    def _safe_background_checkpoint(self):
        """R-3 / S-2: encode/write outside engine.lock; single-flight IO; LSN publish under lock.

        Lock order: never acquire ``engine.lock`` while holding ``_checkpoint_io_lock``
        (sync durable path already holds engine.lock then takes IO lock).
        """
        job = None
        try:
            with self.lock:
                job = self._prepare_periodic_checkpoint_job()
            if job is None:
                return
            started = time.perf_counter()
            with self._checkpoint_io_lock:
                # Int read is atomic; sync durable may have advanced LSN already.
                if int(job["up_to"]) < self.checkpoint_lsn:
                    logging.info(
                        "checkpoint async abandoned stale lsn=%s current=%s",
                        job["up_to"],
                        self.checkpoint_lsn,
                    )
                    stats = {"snapshot_skipped": True, "snapshot_skip_reason": "stale_lsn"}
                else:
                    known = None if self.store is None else self.store._cached_primary_lsn
                    stats = write_snapshot(
                        job["state_path"],
                        job["value"],
                        preserve_backup=False,
                        tmp_tag=job.get("tmp_tag"),
                        min_replace_lsn=job["up_to"],
                        known_primary_lsn=known,
                    )
                    if not stats.get("snapshot_skipped") and self.store is not None:
                        self.store._cached_primary_lsn = int(job["up_to"])
            write_ms = (time.perf_counter() - started) * 1000.0
            logging.info(
                "checkpoint async write done lsn=%s snapshot_ms=%.1f skipped=%s",
                job["up_to"],
                write_ms,
                bool(stats.get("snapshot_skipped")),
            )
            with self.lock:
                self._apply_periodic_checkpoint_job(job, stats)
        except Exception as checkpoint_error:
            logging.error("Background periodic checkpoint failed: %s", checkpoint_error)
            with self.lock:
                # Allow a later batch/idle to retry.
                self._periodic_checkpoint_pending = True
        finally:
            with self.lock:
                self._periodic_checkpoint_scheduled = False
                # If still pending (stale skip / failure), kick another pass.
                if self._periodic_checkpoint_pending:
                    self._schedule_background_checkpoint()

    def _mark_applied(self, lsn):
        self.last_applied_lsn = max(self.last_applied_lsn, int(lsn))

    def _enter_recovery_failure(
        self, error, *, undo_recovery=None, preserve_backup: bool = False, persist_gate: bool = True
    ):
        """Keep durable files; block dispatch until the user rebinds/resyncs."""
        message = str(error)
        logging.error("Core recovery refused (files retained): %s", message)
        self.recovery_error = message
        if undo_recovery is not None:
            session_id = str(undo_recovery.get("session_id", ""))
            undo_id = str(undo_recovery.get("undo_id", ""))
            # 0.10.58 R01: same session+undo_id inherits first-fault ready_before
            # (self.ready is already False on retry and must not overwrite).
            if "ready_before" in undo_recovery:
                ready_before = bool(undo_recovery.get("ready_before"))
            else:
                prev = self.undo_recovery
                if (
                    isinstance(prev, dict)
                    and prev.get("session_id") == session_id
                    and prev.get("undo_id") == undo_id
                    and "ready_before" in prev
                ):
                    ready_before = bool(prev.get("ready_before"))
                else:
                    ready_before = bool(self.ready)
            self.undo_recovery = {
                "session_id": session_id,
                "undo_id": undo_id,
                "ready_before": ready_before,
            }
        else:
            # Ordinary Recovery Required must not inherit a prior undo_recovery grant.
            self.undo_recovery = None
        self.ready = False
        self.inflight = None
        self.remaining = set()
        self.dispatch_order.clear()
        self._in_dispatch.clear()
        self.scene_job = None
        # R9-01 / R10-01: flush durable gate for runtime checkpoint failures only;
        # startup/bootstrap/restore failures must NOT overwrite primary/bak/WAL evidence.
        if persist_gate and self.state_path:
            try:
                self._durable_checkpoint(
                    preserve_backup=preserve_backup,
                    promote_bak=not preserve_backup,
                )
            except Exception as persist_error:
                logging.error(
                    "Recovery gate could not be flushed after enter (memory gate retained): %s",
                    persist_error,
                )

    def _clear_undo_recovery_and_restore(self):
        """D5-R06 / 0.10.57: after durable undo flush, clear scoped gate; restore prior ready only."""
        # R9-05: missing ready_before must fail closed (do not invent ready=true).
        ready_before = False
        if isinstance(self.undo_recovery, dict) and "ready_before" in self.undo_recovery:
            ready_before = bool(self.undo_recovery.get("ready_before"))
        self.undo_recovery = None
        if self.recovery_error and (
            "Undo checkpoint failed" in self.recovery_error
            or (self.recovery_error.startswith("Undo checkpoint"))
        ):
            self.recovery_error = None
        if self.binding and self.recovery_error is None and ready_before:
            self.ready = True
            self.requeue()

    def _enter_scene_receipt_recovery(self, session_id, request_id, error):
        """Worker finished (or never started) but terminal job WAL could not be written.

        E30-A01: leave memory ``failed`` (never ``computing``), set ``recovery_error``,
        keep Desired / Owned / Revoked / durable Scene. Do not wipe staging here.
        """
        message = str(error)
        logging.error(
            "Scene receipt recovery session=%s request=%s (scene data retained): %s",
            session_id,
            request_id,
            message,
        )
        self.scene_job = {
            "session_id": session_id,
            "request_id": request_id,
            "state": "failed",
            "error": message,
        }
        self.recovery_error = message
        self.ready = False

    def _begin_computing_job(self, session_id, request_id):
        """Durable Computing WAL then mint a runtime worker token. Caller holds lock.

        Returns ``(bind_generation, worker_token)``. Token is memory-only (not WAL).
        """
        self.persist_scene_job({
            "session_id": session_id,
            "request_id": request_id,
            "state": "computing",
        })
        token = str(uuid.uuid4())
        self._active_worker_token = token
        # New compute attempt — previous commit marker is not for this worker.
        if self._worker_committed_token != token:
            self._worker_committed_token = None
            self._worker_committed_identity = None
        return self.bind_generation, token

    def _clear_worker_token_if(self, worker_token):
        if worker_token is not None and self._active_worker_token == worker_token:
            self._active_worker_token = None
        if worker_token is not None and self._worker_committed_token == worker_token:
            self._worker_committed_token = None
            self._worker_committed_identity = None

    def _mark_worker_scene_committed(self, identity, worker_token):
        """Record that this worker durable-checkpointed Scene for identity."""
        if worker_token is None:
            return
        self._worker_committed_token = worker_token
        self._worker_committed_identity = (identity[0], identity[1])

    def _worker_has_committed_scene(self, identity, worker_token):
        return (
            worker_token is not None
            and self._worker_committed_token == worker_token
            and self._worker_committed_identity == (identity[0], identity[1])
        )

    def _worker_owns_computing_job(self, identity, bind_generation, worker_token=None):
        """True when this worker still owns the live computing slot for identity."""
        if int(bind_generation) != int(self.bind_generation):
            return False
        job = self.scene_job
        if not job or job.get("state") != "computing":
            return False
        if (
            job.get("session_id") != identity[0]
            or job.get("request_id") != identity[1]
        ):
            return False
        if self._active_worker_token is not None:
            return worker_token is not None and worker_token == self._active_worker_token
        return True

    def _worker_can_publish_terminal(self, identity, bind_generation, worker_token=None):
        """True when this worker may write a terminal receipt for identity.

        Empty slot: allow (direct ``scene()`` failure without Computing WAL).
        Active computing token: require matching worker_token.
        Blocks other identities, superseded generations, and newer same-id workers.
        """
        if int(bind_generation) != int(self.bind_generation):
            return False
        job = self.scene_job
        if job is None:
            # Empty slot — only for paths that never established Computing.
            return True
        if (
            job.get("session_id") != identity[0]
            or job.get("request_id") != identity[1]
        ):
            return False
        if self._active_worker_token is not None:
            return worker_token is not None and worker_token == self._active_worker_token
        return True

    def _worker_may_commit_scene(self, identity, bind_generation, worker_token=None):
        """Gate before Desired/Revision/Scene mutations. Same generation+token contract."""
        if self.recovery_error:
            return False
        if bind_generation is None:
            # Direct test/scene() without a Computing worker: only when no active token.
            return self._active_worker_token is None
        if int(bind_generation) != int(self.bind_generation):
            return False
        if self._active_worker_token is not None:
            return worker_token is not None and worker_token == self._active_worker_token
        return True

    def _demote_superseded_computing_job(self, identity, bind_generation, worker_token=None):
        """If this worker's computing slot is still live, clear it. Never touch a newer token."""
        session_id, request_id = identity[0], identity[1]
        job = self.scene_job
        owns_slot = (
            job
            and job.get("state") == "computing"
            and job.get("session_id") == session_id
            and job.get("request_id") == request_id
            and (
                self._active_worker_token is None
                or (
                    worker_token is not None
                    and worker_token == self._active_worker_token
                )
            )
        )
        if owns_slot:
            self.scene_job = {
                "session_id": session_id,
                "request_id": request_id,
                "state": "failed",
                "error": "Scene worker superseded before durable receipt",
            }
            self._clear_worker_token_if(worker_token)
            logging.warning(
                "Superseded scene worker demoted session=%s request=%s "
                "worker_gen=%s current_gen=%s",
                session_id,
                request_id,
                bind_generation,
                self.bind_generation,
            )
            return True
        logging.warning(
            "Discarding stale scene job terminal session=%s request=%s gen=%s "
            "(current gen=%s job=%s token_match=%s)",
            session_id,
            request_id,
            bind_generation,
            self.bind_generation,
            self.scene_job,
            worker_token is not None and worker_token == self._active_worker_token,
        )
        return False

    def finalize_scene_job_after_worker(
        self, identity, bind_generation, state, worker_token=None
    ):
        """Publish durable terminal job, or enter receipt recovery. Caller holds lock.

        Returns ``\"published\"``, ``\"stale\"``, or ``\"recovery\"``.
        Never leaves ``computing`` after a worker that no longer runs.

        E30-A-R04: if this worker already durable-checkpointed Scene, a later rebind
        must still publish ``complete`` — not demote to superseded/failed.
        """
        session_id, request_id = identity[0], identity[1]
        committed = self._worker_has_committed_scene(identity, worker_token)
        if committed and state.get("state") != "failed":
            state = {"state": "complete"}
        if not self._worker_can_publish_terminal(
            identity, bind_generation, worker_token
        ):
            if committed:
                # Post-checkpoint complete is only for THIS request identity.
                # Never overwrite a newer/different scene_job slot.
                job = self.scene_job
                same_identity = (
                    job is None
                    or (
                        job.get("session_id") == session_id
                        and job.get("request_id") == request_id
                    )
                )
                if not same_identity:
                    logging.warning(
                        "Skipping post-checkpoint complete; slot held by other job "
                        "session=%s request=%s current=%s",
                        session_id,
                        request_id,
                        job,
                    )
                    self._clear_worker_token_if(worker_token)
                    return "stale"
                terminal = {
                    "session_id": session_id,
                    "request_id": request_id,
                    "state": "complete",
                }
                try:
                    self.persist_scene_job(terminal)
                    self._clear_worker_token_if(worker_token)
                    logging.info(
                        "Published complete for post-checkpoint superseded worker "
                        "session=%s request=%s",
                        session_id,
                        request_id,
                    )
                    return "published"
                except Exception:
                    logging.exception(
                        "Post-checkpoint complete receipt failed session=%s request=%s",
                        session_id,
                        request_id,
                    )
                    self._enter_scene_receipt_recovery(
                        session_id,
                        request_id,
                        "Scene durable but receipt could not be persisted after rebind",
                    )
                    self._clear_worker_token_if(worker_token)
                    return "recovery"
            self._demote_superseded_computing_job(
                identity, bind_generation, worker_token
            )
            return "stale"
        terminal = {
            "session_id": session_id,
            "request_id": request_id,
            **state,
        }
        try:
            self.persist_scene_job(terminal)
            self._clear_worker_token_if(worker_token)
            return "published"
        except Exception:
            logging.exception(
                "Scene job %s/%s state=%s could not be WAL-persisted",
                session_id,
                request_id,
                state.get("state"),
            )
        if not self._worker_can_publish_terminal(
            identity, bind_generation, worker_token
        ):
            if committed:
                self._enter_scene_receipt_recovery(
                    session_id,
                    request_id,
                    "Scene durable but receipt could not be persisted after rebind",
                )
                self._clear_worker_token_if(worker_token)
                return "recovery"
            self._demote_superseded_computing_job(
                identity, bind_generation, worker_token
            )
            logging.warning(
                "Scene job terminal WAL failed and worker no longer owns job %s/%s",
                session_id,
                request_id,
            )
            return "stale"
        failed_error = state.get("error") or (
            "Scene job receipt could not be persisted; "
            "scene data may already be durable — check status after recovery"
        )
        if state.get("state") != "failed":
            failed_error = (
                "Scene job receipt could not be persisted; "
                "scene data may already be durable — check status after recovery"
            )
        failed = {
            "session_id": session_id,
            "request_id": request_id,
            "state": "failed",
            "error": failed_error,
        }
        try:
            self.persist_scene_job(failed)
            self._clear_worker_token_if(worker_token)
            return "published"
        except Exception:
            logging.exception(
                "Scene job receipt-failure WAL also failed session=%s request=%s",
                session_id,
                request_id,
            )
        self._enter_scene_receipt_recovery(session_id, request_id, failed_error)
        self._clear_worker_token_if(worker_token)
        return "recovery"

    def _bootstrap_persistence(self):
        """Load primary or bak; map WAL/snapshot failures to recovery_error without crashing."""
        if not self.state_path:
            return
        primary = self.state_path
        bak = primary.with_name(primary.name + ".bak")
        if not primary.exists() and not bak.exists():
            wal = self.store.wal_path
            if wal and wal.exists() and wal.stat().st_size > 0:
                try:
                    self.store.repair_wal_tail()
                except PersistenceError as error:
                    self._enter_recovery_failure(error, persist_gate=False)
                    return
                # Orphan WAL without a snapshot base is not a clean empty start.
                self._enter_recovery_failure(
                    PersistenceError(f"Orphan WAL without snapshot: {wal}"),
                    persist_gate=False,
                )
            return
        if primary.exists():
            try:
                self.restore()
                return
            except (OSError, ValueError, TypeError, KeyError, AttributeError, json.JSONDecodeError, PersistenceError) as error:
                self._recover_invalid_snapshot(error)
                return
        # Primary missing but bak present — treat as invalid primary recovery.
        self._recover_invalid_snapshot(FileNotFoundError(f"Primary snapshot missing: {primary}"))

    def _archive_runtime_file(self, path: Path, label: str):
        if not path or not path.exists():
            return None
        stamped = path.with_name(f"{path.name}.quarantine.{time.time_ns()}")
        try:
            path.replace(stamped)
            logging.warning("Archived %s for recovery resync: %s -> %s", label, path, stamped)
            return stamped
        except OSError as error:
            logging.error("Cannot archive %s %s: %s", label, path, error)
            return None

    def _reset_runtime_after_recovery(self):
        """Quarantine stale WAL and establish a clean checkpoint base after explicit rebind."""
        if not self.state_path:
            self.recovery_error = None
            self.undo_recovery = None
            return
        self._sync_store()
        wal = self.store.wal_path
        if wal and wal.exists():
            archived = self._archive_runtime_file(wal, "WAL")
            if archived is None and wal.exists():
                # Keep recovery_error and LSNs; do not invent a clean baseline over a stuck WAL.
                raise Conflict(
                    f"Core recovery failed; cannot archive WAL for resync ({wal})",
                    code=RECOVERY_REQUIRED,
                )
        self.checkpoint_lsn = 0
        self.last_applied_lsn = 0
        self.mesh_geometry_hashes.clear()
        self._material_match_cache.clear()
        self._instance_unit_maps.clear()
        self.store = Persistence(self.state_path, repair=False)
        self.store.checkpoint_lsn = 0
        self.store.next_lsn = 1
        self.store.valid_end_offset = 0
        self.store.invalidate_lsn_cache()
        # Drop undo grant on rebind; only clear Recovery Required after durable success (R02).
        self.undo_recovery = None
        self.recovery_error = None
        try:
            self._durable_checkpoint(promote_bak=True)
        except Exception as persist_error:
            self._enter_recovery_failure(
                f"Recovery rebind checkpoint failed: {persist_error}"
            )
            raise Conflict(
                f"Core recovery failed; rebind and synchronize selection ({self.recovery_error})",
                code=RECOVERY_REQUIRED,
            ) from persist_error

    # D14-04: dual-corrupt boots must not accumulate unbounded forensic copies.
    MAX_CORRUPT_SNAPSHOT_COPIES = 3

    def _prune_corrupt_snapshots(self, primary):
        """Keep only the newest MAX_CORRUPT_SNAPSHOT_COPIES ``*.corrupt-*`` siblings."""
        if primary is None:
            return
        prefix = primary.name + ".corrupt-"
        parent = primary.parent
        try:
            copies = [
                path for path in parent.iterdir()
                if path.is_file() and path.name.startswith(prefix)
            ]
        except OSError as list_error:
            logging.warning("Cannot list corrupt snapshot copies under %s: %s", parent, list_error)
            return
        copies.sort(key=lambda path: path.stat().st_mtime_ns if path.exists() else 0, reverse=True)
        for old in copies[self.MAX_CORRUPT_SNAPSHOT_COPIES:]:
            try:
                old.unlink()
            except OSError as unlink_error:
                logging.warning("Cannot prune old corrupt snapshot %s: %s", old, unlink_error)

    def _recover_invalid_snapshot(self, error):
        primary = self.state_path
        bak = primary.with_name(primary.name + ".bak") if primary else None
        if primary and primary.exists():
            backup_path = primary.with_suffix(
                primary.suffix + f".corrupt-{time.time_ns()}"
            )
            try:
                shutil.copy2(primary, backup_path)
            except OSError as backup_error:
                logging.error("Cannot back up invalid core state %s: %s", primary, backup_error)
            else:
                self._prune_corrupt_snapshots(primary)
        # C-12: keep the real primary path (do not hardcode core-state.json).
        if bak and bak.exists():
            try:
                # Load bak + replay WAL from bak checkpoint_lsn before writing primary.
                self.state_path = bak
                self.store = Persistence(self.state_path, repair=False)
                self.restore()
                if self.recovery_error:
                    # Snapshot from bak loaded but WAL replay refused; keep files and stay blocked.
                    self.state_path = primary
                    self.store = Persistence(self.state_path, repair=False)
                    self.store.checkpoint_lsn = self.checkpoint_lsn
                    self.store.next_lsn = max(self.store.next_lsn, self.last_applied_lsn + 1)
                    if self.store.wal_path and self.store.wal_path.exists():
                        self.store.valid_end_offset = self.store.wal_path.stat().st_size
                    return
                self.state_path = primary
                self.store = Persistence(self.state_path, repair=False)
                self.store.checkpoint_lsn = self.checkpoint_lsn
                self.store.next_lsn = max(self.store.next_lsn, self.last_applied_lsn + 1)
                if self.store.wal_path and self.store.wal_path.exists():
                    self.store.valid_end_offset = self.store.wal_path.stat().st_size
                try:
                    # Do not copy corrupt primary over the healthy bak.
                    self._durable_checkpoint(preserve_backup=True)
                except OSError as persist_error:
                    logging.error(
                        "Recovered core state from %s but could not repair primary snapshot: %s",
                        bak, persist_error,
                    )
                else:
                    logging.warning("Recovered core state from %s after invalid primary: %s", bak, error)
                return
            except (OSError, ValueError, TypeError, KeyError, AttributeError, json.JSONDecodeError, PersistenceError) as backup_error:
                logging.error("Core state backup is also invalid: %s", backup_error)
                self.state_path = primary
                self.store = Persistence(self.state_path, repair=False)
        # Do not unlink or blank-reinit: retain primary/bak/WAL and require explicit rebind.
        self._enter_recovery_failure(error, persist_gate=False)

    def restore(self):
        restore_started = time.perf_counter()
        if self.state_path and (not hasattr(self, "store") or self.store.state_path != self.state_path):
            self.store = Persistence(self.state_path, repair=False)
        value = self.store.load_snapshot() if self.state_path else load_snapshot(self.state_path)
        self.binding = value.get("binding")
        if self.binding:
            self.binding["anchor"] = [int(item) for item in self.binding["anchor"]]
        self.revision = int(value.get("revision", 0))
        self.meshes = value.get("meshes", {})
        self.instances = value.get("instances", {})
        self.contributions = {
            key: self._decode_positions(cells)
            for key, cells in value.get("contributions", {}).items()
        }
        settings = value.get("settings")
        self.settings = tuple(settings) if settings is not None else None
        self.desired = self._decode_positions(value.get("desired", []))
        # Older snapshots omit desired_units → empty → chunk-only dispatch order.
        raw_units = value.get("desired_units", [])
        self.desired_units = self._decode_positions(raw_units) if raw_units else {}
        raw_target = value.get("scene_target")
        raw_delta = value.get("clipped_delta")
        if raw_target is not None:
            # Legacy dual-target snapshots (pre E30-B clipped_delta).
            self.scene_target = self._decode_positions(raw_target)
            raw_target_units = value.get("scene_target_units", [])
            self.scene_target_units = (
                self._decode_positions(raw_target_units) if raw_target_units else {}
            )
        elif raw_delta is not None:
            # E30-B01: SceneTarget = Desired ∪ ClippedDelta.
            delta = self._decode_positions(raw_delta)
            raw_delta_units = value.get("clipped_delta_units", [])
            delta_units = {
                pos: unit
                for pos, unit in (
                    self._decode_positions(raw_delta_units) if raw_delta_units else {}
                ).items()
                if pos in delta
            }
            # E30-B-R02: Desired ∩ Delta = ∅ — drop overlap from delta (Desired wins).
            overlap = set(delta) & set(self.desired)
            if overlap:
                logging.warning(
                    "Snapshot clipped_delta overlaps desired at %s cell(s); dropping overlap",
                    len(overlap),
                )
                for pos in overlap:
                    delta.pop(pos, None)
                    delta_units.pop(pos, None)
            self.scene_target = dict(self.desired)
            self.scene_target.update(delta)
            self.scene_target_units = dict(self.desired_units)
            self.scene_target_units.update(delta_units)
        else:
            # Pre-0.10.36 snapshots: fall back to clipped desired as the only known target.
            self.scene_target = dict(self.desired)
            self.scene_target_units = dict(self.desired_units)
        if self.desired_units:
            self.desired_units = {
                pos: (unit if type(unit) is str else str(unit))
                for pos, unit in self.desired_units.items()
                if pos in self.desired
            }
        if self.scene_target_units:
            self.scene_target_units = {
                pos: (unit if type(unit) is str else str(unit))
                for pos, unit in self.scene_target_units.items()
                if pos in self.scene_target
            }
        self.acknowledged = self._decode_positions(value.get("acknowledged", []))
        raw_ack_seq = value.get("acknowledged_seq", [])
        if not isinstance(raw_ack_seq, list):
            raw_ack_seq = []
        decoded_seq = self._decode_positions(raw_ack_seq)
        # Keep tombstone floors (pos without acknowledged material) for late-ACK protection.
        self.acknowledged_seq = {
            pos: (seq if type(seq) is int else int(seq))
            for pos, seq in decoded_seq.items()
        }
        self._invalidate_ownership_stats()
        self.conflicts = self._decode_positions(value.get("conflicts", []))
        self.blocked = self._decode_position_set(value.get("blocked", []))
        self.revoked = self._decode_position_set(value.get("revoked", []))
        # E30-B-R02: SceneTarget ∩ Revoked = ∅
        revoked_hit = [pos for pos in self.revoked if pos in self.scene_target]
        if revoked_hit:
            logging.warning(
                "Snapshot scene_target contained %s revoked cell(s); dropping",
                len(revoked_hit),
            )
            for pos in revoked_hit:
                self.scene_target.pop(pos, None)
                self.scene_target_units.pop(pos, None)
                self.desired.pop(pos, None)
                self.desired_units.pop(pos, None)
        self.revoke_epoch = int(value.get("revoke_epoch", 0))
        self.bind_generation = int(value.get("bind_generation", 0))
        self.build_min_y, self.build_max_y = self._coerce_build_height(
            value.get("build_min_y"), value.get("build_max_y")
        )
        self.clipped_out_of_world = int(value.get("clipped_out_of_world", 0) or 0)
        self.checkpoint_lsn = int(value.get("checkpoint_lsn", 0))
        self.last_applied_lsn = self.checkpoint_lsn
        self.store.checkpoint_lsn = self.checkpoint_lsn
        self.store.next_lsn = max(self.store.next_lsn, self.checkpoint_lsn + 1)
        self.processed_undo_ids = {}
        self.processed_undo_order = deque()
        for item in value.get("processed_undo_ids", []):
            if isinstance(item, str):
                undo_id, fingerprint = str(item), None
            elif isinstance(item, Mapping):
                undo_id = str(item.get("id", ""))
                fingerprint = item.get("fingerprint")
            else:
                continue
            if not undo_id or undo_id in self.processed_undo_ids:
                continue
            self.processed_undo_ids[undo_id] = fingerprint
            self.processed_undo_order.append(undo_id)
        self.inflight = value.get("inflight")
        if self.inflight is not None and not self._valid_batch(self.inflight):
            logging.warning("Discarded invalid inflight batch in core snapshot")
            self.inflight = None
        retired = value.get("retired", [])
        self.retired = {}
        if not isinstance(retired, list):
            logging.warning("Discarded invalid retired batch index in core snapshot")
            retired = []
        for batch in retired:
            if not self._valid_batch(batch) or batch["batch_id"] in self.retired:
                logging.warning("Discarded invalid or duplicate retired batch in core snapshot")
                continue
            self.retired[batch["batch_id"]] = batch
        retired_acks = value.get("retired_acks", {})
        self.retired_acks = {}
        if isinstance(retired_acks, dict):
            self.retired_acks = {
                key: item for key, item in retired_acks.items()
                if isinstance(key, str) and isinstance(item, str)
            }
            if len(self.retired_acks) != len(retired_acks):
                logging.warning("Discarded invalid retired ACK entries in core snapshot")
        else:
            logging.warning("Discarded invalid retired ACK index in core snapshot")
        self._trim_retired()
        self.forced = {position(item) for item in value.get("forced", [])}
        self.sequence = int(value.get("sequence", 0))
        self.ready = bool(value.get("ready", False))
        # 0.10.57: durable undo-recovery gate survives Core restart mid-checkpoint.
        saved_recovery = value.get("recovery_error")
        saved_undo_recovery = value.get("undo_recovery")
        self.scene_job = value.get("scene_job")
        self._demote_interrupted_scene_job()
        self.reverse_job = value.get("reverse_job")
        if self.reverse_job:
            self.reverse_job = {
                **self.reverse_job,
                "recovered": True,
            }
        self.reverse_receipt = value.get("reverse_receipt")
        self.skipped = int(value.get("skipped", 0))
        self.last_request = tuple(value["last_request"]) if value.get("last_request") else None
        self.last_ack = tuple(value["last_ack"]) if value.get("last_ack") else None
        self.last_migration_warning = value.get("migration_warning")
        self.metrics = {**self.metrics, **value.get("metrics", {})}
        self.exclude = tuple(value.get("exclude", ()))
        self.candidate_count = int(value.get("candidate_count", self.candidate_count))
        self.color_count = int(value.get("color_count", 0))
        self.color_matches = value.get("color_matches", [])
        self._rebuild_mesh_geometry_hashes()
        self._material_match_cache.clear()
        removed = self._sanitize_snapshot_blocks()
        if removed:
            self.last_migration_warning = (
                f"Removed {removed} position(s) or batch operation(s) using blocks "
                "not supported by the current palette"
            )
            logging.warning(self.last_migration_warning)
        # Replay WAL after snapshot, then rebuild queue once.
        try:
            self._replay_wal()
            # R14-01: restore recovery gates BEFORE any restore-time persist so a
            # demote/checkpoint cannot snapshot gates as None.
            if isinstance(saved_recovery, str) and saved_recovery:
                self.recovery_error = saved_recovery
                self.ready = False
                self.inflight = None
                self.remaining = set()
                self.dispatch_order.clear()
                self._in_dispatch.clear()
            else:
                self.recovery_error = None
            if isinstance(saved_undo_recovery, dict) and saved_undo_recovery.get("undo_id"):
                self.undo_recovery = {
                    "session_id": str(saved_undo_recovery.get("session_id", "")),
                    "undo_id": str(saved_undo_recovery.get("undo_id", "")),
                    # R9-05: absent ready_before fails closed.
                    "ready_before": bool(saved_undo_recovery.get("ready_before", False)),
                }
            else:
                self.undo_recovery = None
            # WAL may restore a computing job written after the last checkpoint.
            # Persist failed (WAL-only) so the next restart does not keep computing.
            self._demote_interrupted_scene_job(durable=True)
            if not self.recovery_error:
                self.requeue()
        except PersistenceError as wal_error:
            # WAL may have re-applied computing before failing — durable-fail first
            # so the next restart does not revive computing from WAL after recovery wipe.
            self._demote_interrupted_scene_job(durable=True)
            # Keep snapshot memory; refuse silent apply of mismatched/corrupt WAL.
            # Clears scene_job in memory (recovery gate); durable failed receipt stays in WAL.
            self._enter_recovery_failure(wal_error, persist_gate=False)
        self.metrics["restore_ms"] = round(
            self.metrics.get("restore_ms", 0.0) + (time.perf_counter() - restore_started) * 1000.0,
            3,
        )
        self.perf["restore_ms"] = round((time.perf_counter() - restore_started) * 1000.0, 3)
        logging.info(
            "Core state restore finished in %.0f ms (ack=%s desired=%s scene_job=%s)",
            self.perf.get("restore_ms", 0.0),
            len(self.acknowledged),
            len(self.desired),
            (self.scene_job or {}).get("state"),
        )

    def _replay_wal(self):
        if not self.state_path:
            return
        self._sync_store()
        session_id = self.binding["session_id"] if self.binding else None
        bind_generation = self.bind_generation
        revision = self.revision

        def handler(record):
            kind = record.get("type")
            if kind in ("batch_issued", "batch_ack"):
                if session_id and record.get("session_id") not in (None, session_id):
                    raise PersistenceError(
                        f"WAL {kind} session {record.get('session_id')} does not match "
                        f"snapshot session {session_id}; rebind required"
                    )
                if record.get("bind_generation") is not None and int(record["bind_generation"]) != bind_generation:
                    raise PersistenceError(
                        f"WAL {kind} bind_generation {record.get('bind_generation')} does not match "
                        f"snapshot generation {bind_generation}; rebind required"
                    )
                if record.get("revision") is not None and int(record["revision"]) != revision:
                    raise PersistenceError(
                        f"WAL {kind} revision {record.get('revision')} does not match "
                        f"snapshot revision {revision}; resync scene required"
                    )
            if kind == "batch_issued":
                self._apply_batch_issued_transaction(record)
            elif kind == "batch_ack":
                batch = None
                stale = bool(record.get("stale"))
                fingerprint = record.get("fingerprint") or digest({
                    "batch_id": record["batch_id"],
                    "results": record["results"],
                })
                if self.inflight and self.inflight["batch_id"] == record["batch_id"]:
                    batch = self.inflight
                    stale = False
                elif record["batch_id"] in self.retired:
                    batch = self.retired[record["batch_id"]]
                    stale = True
                elif self.retired_acks.get(record["batch_id"]) == fingerprint:
                    # Idempotent evidence already in snapshot.
                    self._mark_applied(record["lsn"])
                    return
                elif self.last_ack and self.last_ack[0] == record["batch_id"] and self.last_ack[1] == fingerprint:
                    self._mark_applied(record["lsn"])
                    return
                if batch is None:
                    raise PersistenceError(
                        f"WAL batch_ack for unknown batch {record['batch_id']} without "
                        "idempotent snapshot evidence; recovery refused"
                    )
                self._apply_ack_transaction({
                    "idempotent": False,
                    "batch_id": record["batch_id"],
                    "results": record["results"],
                    "fingerprint": fingerprint,
                    "stale": stale,
                    "sequence": int(batch.get("sequence", 0)),
                    "operations": batch["operations"],
                })
            elif kind == "scene_job":
                self._apply_scene_job_transaction(record)
            self._mark_applied(record["lsn"])

        # C-11: idempotency ledger is local to one replay pass — not a process-lifetime cache.
        self.store.replay_transactions(self.checkpoint_lsn, handler, seen={})

    def _apply_batch_issued_transaction(self, record):
        # C-04: never silently drop a different in-flight batch during WAL replay.
        if self.inflight and self.inflight["batch_id"] != record["batch_id"]:
            raise PersistenceError(
                f"WAL batch_issued {record['batch_id']} while inflight "
                f"{self.inflight['batch_id']} is still open; recovery refused"
            )
        operations = record["operations"]
        batch = {
            "type": "batch",
            "batch_id": record["batch_id"],
            "sequence": int(record.get("sequence", self.sequence + 1)),
            "session_id": record["session_id"],
            "revision": int(record["revision"]),
            "bind_generation": int(record.get("bind_generation", self.bind_generation)),
            "operations": operations,
        }
        for operation in operations:
            p = tuple(operation["pos"])
            self.remaining.discard(p)
            self._in_dispatch.discard(p)
        self.inflight = batch
        self.sequence = max(self.sequence, batch["sequence"])

    def _validate_ack(self, data):
        """Validate ACK payload; return txn dict or raise. Idempotent hits return status-only marker."""
        fingerprint = digest(data)
        if self.last_ack and data["batch_id"] == self.last_ack[0]:
            if fingerprint != self.last_ack[1]:
                raise Conflict("ACK changed")
            return {"idempotent": True, "fingerprint": fingerprint, "batch_id": data["batch_id"]}
        retired_ack = self.retired_acks.get(data["batch_id"])
        if retired_ack is not None:
            if fingerprint != retired_ack:
                raise Conflict("ACK changed")
            return {"idempotent": True, "fingerprint": fingerprint, "batch_id": data["batch_id"], "retired": True}
        batch = self.inflight
        stale = False
        if not batch or batch["batch_id"] != data["batch_id"]:
            batch = self.retired.get(data["batch_id"])
            stale = batch is not None
        if not batch:
            raise Conflict("Unknown batch")
        if batch.get("_invalidated"):
            raise Conflict("Batch invalidated by palette migration; reconnect")
        # E30-D-R03: Owned rebind bumps bind_generation; pre-rebind ACKs must not reverse Owned.
        batch_gen = batch.get("bind_generation")
        if batch_gen is not None and int(batch_gen) < int(self.bind_generation):
            raise Conflict("Batch superseded by a newer Owned bind; reconnect")
        results = data["results"]
        operations = batch["operations"]
        if len(results) != len(operations) or any(r not in ("ok", "skipped", "conflict") for r in results):
            raise ValueError("One ok/skipped/conflict result required for every operation")
        return {
            "idempotent": False,
            "batch_id": data["batch_id"],
            "session_id": data["session_id"],
            "revision": self.revision,
            "bind_generation": self.bind_generation,
            "results": list(results),
            "fingerprint": fingerprint,
            "stale": stale,
            "sequence": int(batch.get("sequence", 0)),
            "operations": operations,
        }

    def _ack_clear(self, p, *, floor=None):
        """Drop acknowledged material; keep/raise ownership-op seq floor (tombstone)."""
        self.acknowledged.pop(p, None)
        if floor is None:
            floor = max(int(self.sequence), 0)
        floor = int(floor)
        self.acknowledged_seq[p] = max(int(self.acknowledged_seq.get(p, 0)), floor)

    def _ack_write(self, p, block, seq):
        """Write acknowledged material when batch seq is strictly newer than stored floor."""
        if not isinstance(block, str):
            return False
        seq = int(seq or 0)
        if seq <= int(self.acknowledged_seq.get(p, 0)):
            return False
        self.acknowledged[p] = block
        self.acknowledged_seq[p] = seq
        return True

    def _ack_release(self, p, seq):
        """Clear ownership when RELEASE seq is strictly newer than stored floor; keep floor."""
        seq = int(seq or 0)
        if seq <= int(self.acknowledged_seq.get(p, 0)):
            return False
        self.acknowledged.pop(p, None)
        self.acknowledged_seq[p] = seq
        return True

    def _ack_bind_owned(self, states):
        """Replace acknowledged from MC Owned; raise floors for Owned and dropped cells."""
        previous = set(self.acknowledged)
        old_seq = dict(self.acknowledged_seq)
        self.acknowledged = dict(states)
        floor = max(int(self.sequence), 0)
        new_seq = {
            pos: max(int(old_seq.get(pos, 0)), floor)
            for pos in self.acknowledged
        }
        # Positions MC no longer claims: tombstone floor so pre-bind ACKs cannot re-own.
        for pos in previous - set(states):
            new_seq[pos] = max(int(old_seq.get(pos, 0)), floor)
        # Preserve unrelated existing tombstones (do not lower).
        for pos, seq in old_seq.items():
            if pos not in new_seq:
                new_seq[pos] = int(seq)
        self.acknowledged_seq = new_seq

    def _referenced_ack_positions(self):
        refs = set()
        batches = list(self.retired.values())
        if self.inflight is not None:
            batches.append(self.inflight)
        for batch in batches:
            for op in batch.get("operations") or []:
                pos = op.get("pos") if isinstance(op, dict) else None
                if isinstance(pos, (list, tuple)) and len(pos) == 3:
                    refs.add(tuple(pos))
        return refs

    def _prune_ack_seq_tombstones(self):
        """Bound unreferenced ownership-seq tombstones; never evict live batch refs.

        Soft cap applies only to tombstones not referenced by inflight/retired ops.
        Positions still needed for a legal late ACK keep their floors even above the cap.
        """
        tombs = [p for p in self.acknowledged_seq if p not in self.acknowledged]
        refs = self._referenced_ack_positions()
        unreferenced = [p for p in tombs if p not in refs]
        overflow = len(unreferenced) - MAX_ACK_SEQ_TOMBSTONES
        if overflow <= 0:
            return
        unreferenced.sort(key=lambda p: int(self.acknowledged_seq.get(p, 0)))
        for pos in unreferenced[:overflow]:
            self.acknowledged_seq.pop(pos, None)

    def _apply_ack_transaction(self, txn):
        """Apply a validated batch_ack to memory (no WAL). Used by ack() and restore replay."""
        if txn.get("idempotent"):
            return
        fingerprint = txn["fingerprint"]
        results = txn["results"]
        operations = txn["operations"]
        stale = bool(txn.get("stale"))
        seq = int(txn.get("sequence") or 0)
        # Late ACK across restore: locate batch if operations not embedded.
        if not operations:
            batch = self.inflight if self.inflight and self.inflight["batch_id"] == txn["batch_id"] else None
            if batch is None:
                batch = self.retired.get(txn["batch_id"])
                stale = batch is not None
            if not batch:
                raise PersistenceError(f"Cannot apply batch_ack for unknown batch {txn['batch_id']}")
            operations = batch["operations"]
            if not seq:
                seq = int(batch.get("sequence", 0))
            if len(results) != len(operations):
                raise PersistenceError("batch_ack results length mismatch on replay")
        elif not seq:
            batch = self.inflight if self.inflight and self.inflight["batch_id"] == txn["batch_id"] else None
            if batch is None:
                batch = self.retired.get(txn["batch_id"])
            if batch is not None:
                seq = int(batch.get("sequence", 0))
        touched = []
        for op, result in zip(operations, results):
            p = tuple(op["pos"])
            touched.append(p)
            if stale:
                if result == "ok":
                    if op.get("op") == "set":
                        if p in self.desired:
                            # Still on target — force re-coordination with current Desired.
                            self.forced.add(p)
                        elif p in self.revoked:
                            # Undo tombstone: do not resurrect ownership from a late SET.
                            pass
                        else:
                            # Orphan / leftover: adopt material only when this batch
                            # is newer than the last acknowledged write for the cell.
                            self._ack_write(p, op.get("block"), seq)
                    elif op.get("op") == "release":
                        self._ack_release(p, seq)
                continue
            if result == "ok":
                if op["op"] == "release":
                    self._ack_release(p, seq)
                else:
                    # E30-D-R09: Fresh SET uses same ownership constraints as stale.
                    if p not in self.revoked:
                        self._ack_write(p, op.get("block"), seq)
                self.metrics["applied"] += 1
                self.blocked.discard(p)
                self.forced.discard(p)
            elif result == "skipped":
                self.skipped += 1
                self.blocked.add(p)
            else:
                self.conflicts[p] = "Location unavailable or block placement failed"
                self.blocked.add(p)
        self.last_ack = (txn["batch_id"], fingerprint)
        self._invalidate_ownership_stats()
        if stale:
            self.retired.pop(txn["batch_id"], None)
            self.retired_acks[txn["batch_id"]] = fingerprint
            self._trim_retired()
        else:
            self.inflight = None
        self._prune_ack_seq_tombstones()
        self.update_positions(touched)

    @staticmethod
    def _valid_batch(batch):
        return (
            isinstance(batch, dict)
            and isinstance(batch.get("batch_id"), str)
            and isinstance(batch.get("operations"), list)
            and all(
                isinstance(operation, dict)
                and operation.get("op") in ("set", "release")
                and isinstance(operation.get("pos"), list)
                and len(operation["pos"]) == 3
                and all(type(value) is int and abs(value) <= 30_000_000 for value in operation["pos"])
                and (
                    operation["op"] == "release"
                    or isinstance(operation.get("block"), str)
                )
                for operation in batch["operations"]
            )
        )

    def _sanitize_snapshot_blocks(self):
        removed = 0
        invalid_positions = set()
        for positions in (self.desired, self.acknowledged, self.scene_target):
            invalid = [item for item, block in positions.items() if block not in BLOCKS]
            for item in invalid:
                positions.pop(item, None)
                self.blocked.discard(item)
                self.forced.discard(item)
                invalid_positions.add(item)
            removed += len(invalid)
        for item in invalid_positions:
            self.conflicts.pop(item, None)
            self.desired_units.pop(item, None)
            self.scene_target_units.pop(item, None)
        if self.inflight:
            invalid = self._sanitize_batch(self.inflight)
            removed += invalid
            if invalid:
                # The receiver may still ACK the original immutable batch.
                # Requeue supported desired positions under a fresh batch ID.
                self.inflight = None
        for batch_id, batch in list(self.retired.items()):
            invalid = self._sanitize_batch(batch)
            removed += invalid
            if not batch["operations"]:
                self.retired.pop(batch_id, None)
            elif invalid:
                batch["_invalidated"] = True
        return removed

    @staticmethod
    def _sanitize_batch(batch):
        operations = batch.get("operations", [])
        supported = [
            operation for operation in operations
            if operation.get("op") == "release"
            or operation.get("block") in BLOCKS
        ]
        batch["operations"] = supported
        return len(operations) - len(supported)

    def _trim_retired(self):
        while len(self.retired) > MAX_RETIRED_BATCHES:
            batch_id = next(iter(self.retired))
            self.retired.pop(batch_id)
            logging.warning("Evicted retired batch %s beyond retention limit", batch_id)
        while len(self.retired_acks) > MAX_RETIRED_ACKS:
            batch_id = next(iter(self.retired_acks))
            self.retired_acks.pop(batch_id)
            logging.warning("Evicted retired ACK %s beyond retention limit", batch_id)
        self._prune_ack_seq_tombstones()

    @staticmethod
    def _coerce_build_height(min_y, max_y):
        """Parse optional inclusive buildable Y from MC bind. Invalid → (None, None)."""
        if min_y is None and max_y is None:
            return None, None
        if type(min_y) is not int or type(max_y) is not int:
            return None, None
        if abs(min_y) > 30_000_000 or abs(max_y) > 30_000_000 or min_y > max_y:
            return None, None
        return min_y, max_y

    def _invalidate_ownership_stats(self):
        self._ownership_stats = None

    def _ownership_stats_tuple(self):
        """Return (orphan_blocks, matched_blocks, owned_total), recomputing when dirty."""
        stats = self._ownership_stats
        if stats is None:
            owned = len(self.acknowledged)
            orphan = sum(1 for p in self.acknowledged if p not in self.desired)
            stats = (orphan, owned - orphan, owned)
            self._ownership_stats = stats
        return stats

    def _apply_build_height_from_bind(self, data):
        raw_lo, raw_hi = data.get("build_min_y"), data.get("build_max_y")
        lo, hi = self._coerce_build_height(raw_lo, raw_hi)
        if lo is None:
            # R8-03/R8-15: invalid/incomplete height must not silently look like "accepted".
            if raw_lo is not None or raw_hi is not None:
                logging.warning(
                    "Ignoring invalid build height bind fields min=%r max=%r; keeping min=%r max=%r",
                    raw_lo,
                    raw_hi,
                    self.build_min_y,
                    self.build_max_y,
                )
            return
        self.build_min_y = lo
        self.build_max_y = hi

    def _clip_desired_to_world_height(self, desired, desired_units):
        """Drop cells outside MC build height. Returns (desired, units, clipped_count)."""
        if self.build_min_y is None or self.build_max_y is None:
            return desired, desired_units, 0
        lo, hi = self.build_min_y, self.build_max_y
        kept = {}
        kept_units = {}
        clipped = 0
        for pos, block in desired.items():
            if pos[1] < lo or pos[1] > hi:
                clipped += 1
                continue
            kept[pos] = block
            unit = desired_units.get(pos)
            if unit is not None:
                kept_units[pos] = unit
        return kept, kept_units, clipped

    def _apply_height_to_scene_target(self):
        """R10-02 / R11-03: Desired = Clip(SceneTarget \\ Revoked)."""
        source = dict(self.scene_target if self.scene_target else self.desired)
        source_units = dict(
            self.scene_target_units if self.scene_target else self.desired_units
        )
        if self.revoked:
            source = {pos: block for pos, block in source.items() if pos not in self.revoked}
            source_units = {pos: unit for pos, unit in source_units.items() if pos in source}
        # Drop unsupported materials before clip (same contract as snapshot sanitize).
        invalid = [pos for pos, block in source.items() if block not in BLOCKS]
        for pos in invalid:
            source.pop(pos, None)
            source_units.pop(pos, None)
        desired, desired_units, clipped = self._clip_desired_to_world_height(
            source, source_units
        )
        self.desired = desired
        self.desired_units = desired_units
        self.clipped_out_of_world = clipped
        self._invalidate_ownership_stats()
        self._drop_inflight_outside_build_height()
        return clipped

    def _drop_inflight_outside_build_height(self):
        """Retire inflight batches that still contain ops outside the active build height."""
        if self.inflight is None or self.build_min_y is None or self.build_max_y is None:
            return False
        lo, hi = self.build_min_y, self.build_max_y
        operations = self.inflight.get("operations") or []
        if not any(
            isinstance(op, dict)
            and isinstance(op.get("pos"), (list, tuple))
            and len(op["pos"]) >= 2
            and (op["pos"][1] < lo or op["pos"][1] > hi)
            for op in operations
        ):
            return False
        self.retired[self.inflight["batch_id"]] = self.inflight
        self._trim_retired()
        self.inflight = None
        return True

    def bind(self, data, expected_generation=None):
        anchor = position(data["anchor"])
        world = str(data["world_id"])
        dimension = str(data["dimension"])
        session = str(data["session_id"])
        if not world or not dimension or not session:
            raise ValueError("Missing binding identity")
        if expected_generation is None and "expected_generation" in data:
            expected_generation = data.get("expected_generation")
        owned = data.get("owned", [])
        states = {}
        ignored_owned = 0
        for entry in owned:
            if entry["block"] not in BLOCKS:
                ignored_owned += 1
                continue
            states[position(entry["pos"])] = entry["block"]
        migration_warning = (
            f"Ignored {ignored_owned} owned block(s) not supported by the current palette"
            if ignored_owned else None
        )
        with self.lock:
            recovering = bool(self.recovery_error)
            if expected_generation is not None and int(expected_generation) != self.bind_generation:
                raise Conflict("Payload bind upload superseded by a newer binding")
            if self.binding and self.binding["session_id"] == session:
                if (world, dimension, list(anchor)) != (self.binding["world_id"], self.binding["dimension"], self.binding["anchor"]):
                    raise Conflict("Session cannot change world or anchor")
                previous_min_y, previous_max_y = self.build_min_y, self.build_max_y
                self._apply_build_height_from_bind(data)
                self.last_migration_warning = migration_warning
                if migration_warning:
                    logging.warning(migration_warning)
                self.last_mc_seen = self.clock()
                self._ack_bind_owned(states)
                self._invalidate_ownership_stats()
                self.conflicts.clear()
                self.blocked.clear()
                # Same-session height change: rebuild from unclipped scene target (shrink+expand).
                if (self.build_min_y, self.build_max_y) != (previous_min_y, previous_max_y):
                    clipped = self._apply_height_to_scene_target()
                    if clipped:
                        logging.warning(
                            "Re-clipped %s desired cell(s) after bind height change Y=%s…%s",
                            clipped, self.build_min_y, self.build_max_y,
                        )
                # D06: checkpoint failure enters recovery-required (no half-applied bind).
                previous_generation = self.bind_generation
                self.bind_generation = previous_generation + 1
                # R7-14: same-session rebind invalidates non-durable computing job and
                # clears last_request so old identity cannot idempotent-replay as current.
                job = self.scene_job
                if job and job.get("state") == "computing":
                    self.scene_job = {
                        "session_id": job.get("session_id"),
                        "request_id": job.get("request_id"),
                        "state": "failed",
                        "error": "Scene superseded by rebind",
                    }
                    self._active_worker_token = None
                self.last_request = None
                # E30-D-R07: drop retired and clear inflight before requeue so old gen
                # batches are never re-dispatched while ACK rejects them.
                self.inflight = None
                self.retired.clear()
                self.retired_acks.clear()
                self._prune_ack_seq_tombstones()
                self.requeue()
                if recovering:
                    self._reset_runtime_after_recovery()
                else:
                    try:
                        self._durable_checkpoint(promote_bak=True)
                    except Exception as persist_error:
                        self.bind_generation = previous_generation
                        self.build_min_y, self.build_max_y = previous_min_y, previous_max_y
                        self._enter_recovery_failure(
                            f"Bind checkpoint failed after partial in-memory update: {persist_error}",
                            preserve_backup=True,
                        )
                        raise Conflict(
                            f"Core recovery failed; rebind and synchronize selection ({self.recovery_error})",
                            code=RECOVERY_REQUIRED,
                        ) from persist_error
                return self.status()
            if self.computing.locked() or (self.scene_job and self.scene_job["state"] == "computing"):
                raise Conflict("Scene computing; retry binding shortly")
            previous = self.binding
            revoked = set(self.revoked)
            same_target = previous and (
                previous["world_id"], previous["dimension"], previous["anchor"]
            ) == (world, dimension, list(anchor))
            self.last_mc_seen = self.clock()
            self.last_migration_warning = migration_warning
            if migration_warning:
                logging.warning(migration_warning)
            # R8-03: new binding must not inherit another dimension's height clip.
            previous_min_y, previous_max_y = self.build_min_y, self.build_max_y
            self.build_min_y = None
            self.build_max_y = None
            self._apply_build_height_from_bind(data)
            self.binding = {"session_id": session, "world_id": world, "dimension": dimension, "anchor": list(anchor)}
            self.reverse_job = None
            self.reverse_receipt = None
            self.revision = 0
            self.meshes, self.instances, self.contributions = {}, {}, {}
            self.mesh_geometry_hashes.clear()
            self._material_match_cache.clear()
            self._instance_unit_maps.clear()
            self.settings, self.last_request, self.last_ack = None, None, None
            self.desired, self.desired_units, self.conflicts = {}, {}, {}
            self.scene_target, self.scene_target_units = {}, {}
            self._unit_rank = {}
            self.inflight, self.sequence, self.ready = None, 0, False
            self.retired.clear()
            self.retired_acks.clear()
            self.forced.clear()
            self.remaining, self.skipped = set(), 0
            self.clipped_out_of_world = 0
            self.blocked.clear()
            self.revoked = revoked if same_target else set()
            if not same_target:
                self.revoke_epoch = 0
            self.dispatch_order.clear()
            self._in_dispatch.clear()
            self.color_matches, self.color_count = [], 0
            self.exclude = ()
            # Sequence reset above; Owned floors start at 0 for the new session.
            self.acknowledged_seq = {}
            self._ack_bind_owned(states)
            self._invalidate_ownership_stats()
            # D06: checkpoint failure enters recovery-required (no half-applied bind).
            previous_generation = self.bind_generation
            self.bind_generation = previous_generation + 1
            if recovering:
                self._reset_runtime_after_recovery()
            else:
                try:
                    self._durable_checkpoint(promote_bak=True)
                except Exception as persist_error:
                    self.bind_generation = previous_generation
                    self.build_min_y, self.build_max_y = previous_min_y, previous_max_y
                    self._enter_recovery_failure(
                        f"Bind checkpoint failed after partial in-memory update: {persist_error}",
                        preserve_backup=True,
                    )
                    raise Conflict(
                        f"Core recovery failed; rebind and synchronize selection ({self.recovery_error})",
                        code=RECOVERY_REQUIRED,
                    ) from persist_error
            return self.status()

    def check(self, session):
        if self.recovery_error:
            raise Conflict(
                f"Core recovery failed; rebind and synchronize selection ({self.recovery_error})",
                code=RECOVERY_REQUIRED,
            )
        if not self.binding or session != self.binding["session_id"]:
            raise Conflict("Minecraft binding changed; reconnect and synchronize selection")

    def check_undo_payload(self, session, undo_id=None):
        """D5-R12: allow matching undo_recovery through payload part/assemble only.

        Never a global check() bypass — non-matching sessions/undo_ids still hit check().
        R9-03: while undo_recovery is active, parts/assemble must carry the matching undo_id
        (session-only is not enough — foreign undo staging must not occupy the slot).
        """
        session = str(session)
        recovery = self.undo_recovery
        if recovery is not None and recovery.get("session_id") == session:
            if not self.binding or session != self.binding["session_id"]:
                raise Conflict("Minecraft binding changed; reconnect and synchronize selection")
            if (
                isinstance(undo_id, str)
                and bool(undo_id)
                and recovery.get("undo_id") == undo_id
                and undo_id in self.processed_undo_ids
            ):
                return
            raise Conflict(
                "Undo payload identity does not match active undo recovery",
                code=RECOVERY_REQUIRED,
            )
        self.check(session)

    def scene_direct(self, data):
        identity = (data["session_id"], data["request_id"])
        cancel = threading.Event()
        worker_generation = None
        worker_token = None
        with self.lock:
            self.check(identity[0])
            if self.computing.locked() or (self.scene_job and self.scene_job["state"] == "computing"):
                raise Conflict("Scene computing; retry shortly")
            # E30-A-R02: Computing WAL first, then register cancel (no leak on WAL fail).
            worker_generation, worker_token = self._begin_computing_job(
                identity[0], identity[1]
            )
            self.direct_cancel_events[identity] = cancel
        state = {"state": "failed", "error": "Scene job interrupted before terminal state"}
        try:
            self.scene(
                data,
                cancel=cancel,
                bind_generation=worker_generation,
                worker_token=worker_token,
            )
            state = {"state": "complete"}
        except Exception as error:
            state = {"state": "failed", "error": str(error)}
            logging.warning(
                "Scene job failed session=%s request=%s: %s",
                identity[0],
                identity[1],
                error,
            )
            raise
        finally:
            with self.lock:
                self.direct_cancel_events.pop(identity, None)
                # E30-A01/A02: identity-gated terminal publish or receipt recovery.
                outcome = self.finalize_scene_job_after_worker(
                    identity, worker_generation, state, worker_token=worker_token
                )
                if outcome == "recovery":
                    raise Conflict(
                        f"Core recovery failed; rebind and synchronize selection ({self.recovery_error})",
                        code=RECOVERY_REQUIRED,
                    )
        return self.status()

    def cancel_scene(self, data):
        with self.lock:
            event = self.direct_cancel_events.get((data["session_id"], data["request_id"]))
            if not event:
                return False
            event.set()
            return True

    def scene(self, data, cancel=None, fingerprint=None, bind_generation=None, worker_token=None):
        if fingerprint is None:
            fingerprint = digest(data)
        with self.lock:
            self.check(data["session_id"])
            if cancel is not None and cancel.is_set():
                raise ValueError("Voxel computation cancelled")
            if bind_generation is not None and not self._worker_may_commit_scene(
                (data["session_id"], data["request_id"]), bind_generation, worker_token
            ):
                raise ValueError("Scene worker superseded by rebind")
            if self.last_request and data["request_id"] == self.last_request[0]:
                if fingerprint != self.last_request[1]:
                    raise Conflict("Request ID reused with different content")
                # PERF-03: idempotent replay is already durable — skip full snapshot/promote tax.
                logging.info(
                    "scene idempotent replay skip_checkpoint request_id=%s revision=%s lsn=%s",
                    data["request_id"],
                    self.revision,
                    self.last_applied_lsn,
                )
                # Idempotent replay still marks this worker's durable commit point.
                self._mark_worker_scene_committed(
                    (data["session_id"], data["request_id"]), worker_token
                )
                return self.status()
            if type(data["base_revision"]) is not int or data["base_revision"] != self.revision:
                raise Conflict("Scene revision mismatch; synchronize selection again")
            if not self.computing.acquire(blocking=False):
                raise Conflict("Scene computing; retry shortly")
            meshes = {} if data.get("replace", False) else dict(self.meshes)
            instances = {} if data.get("replace", False) else dict(self.instances)
            previous = dict(self.contributions)
            old_instances = self.instances
            old_meshes = self.meshes
            old_settings = self.settings
            anchor = self.binding["anchor"]
            committed_hashes = dict(self.mesh_geometry_hashes)
            old_unit_maps = dict(self._instance_unit_maps)
            material_cache_snapshot = dict(self._material_match_cache)
            new_material_cache_entries = {}
            material_cache_stats = [0, 0]
        scene_started = time.perf_counter()
        voxelize_ms = 0.0
        scene_validate_ms = 0.0
        scene_diff_ms = 0.0
        geometry_hash_ms = 0.0
        material_map_ms = 0.0
        contribution_merge_ms = 0.0
        requeue_ms = 0.0
        scene_storage_ms = 0.0
        cached_instances = 0
        try:
            validate_started = time.perf_counter()
            uploads = data.get("meshes", {})
            if not isinstance(uploads, Mapping):
                raise ValueError("Invalid mesh collection")
            for key, mesh in uploads.items():
                validate_mesh(mesh)
                colors = mesh.get('colors', [None] * len(mesh['triangles']))
                if not isinstance(colors, list) or len(colors) != len(mesh['triangles']):
                    raise ValueError('One RGB, block id, or null required for each triangle')
                for color in colors:
                    if color is not None:
                        color_or_block(color, BLOCKS)
            meshes = ChainMap(uploads, meshes)
            patches = data.get('mesh_colors', {})
            if not isinstance(patches, Mapping):
                raise ValueError('Invalid mesh color collection')
            for key, colors in patches.items():
                if key not in meshes or not isinstance(colors, list) or len(colors) != len(meshes[key]['triangles']):
                    raise ValueError('Color patch requires an existing mesh and one RGB, block id, or null per triangle')
                for color in colors:
                    if color is not None:
                        color_or_block(color, BLOCKS)
            for key in data.get("deleted", []):
                instances.pop(key, None)
            instances.update(data.get("instances", {}))
            scale = data["scale"]
            if type(scale) not in (int, float) or not 0.01 <= scale <= 100:
                raise ValueError("Scale must be between 0.01 and 100 blocks per meter")
            origin = vector(data["origin"], 3)
            block = data["block"]
            if block not in BLOCKS:
                raise ValueError("Choose a registered non-air vanilla block")
            mode = data.get('mode', 'single')
            families = data.get('palette', list(DEFAULT_PALETTE))
            if mode not in ('single', 'color') or not isinstance(families, list) or not families or any(f not in FAMILIES for f in families):
                raise ValueError('Invalid color mode or palette families')
            families = tuple(sorted(set(families)))
            exclude = normalize_exclude(data.get('exclude', []))
            candidate_count = len(candidates(families, exclude))
            scene_validate_ms = (time.perf_counter() - validate_started) * 1000.0

            used_meshes = {}
            geometry_hashes = {}
            next_hashes = {}
            geometry_hash_hits = 0
            geometry_hash_computes = 0
            geometry_hash_changed = 0
            hash_started = time.perf_counter()
            old_hashes = {}
            for key, mesh in old_meshes.items():
                value, hit, computed, changed = self._mesh_geometry_hash(
                    key, mesh, force=False, store=next_hashes, committed=committed_hashes
                )
                old_hashes[key] = value
                if hit:
                    geometry_hash_hits += 1
                if computed:
                    geometry_hash_computes += 1
                if changed:
                    geometry_hash_changed += 1
            geometry_hash_ms += (time.perf_counter() - hash_started) * 1000.0
            settings = (scale, origin)
            contributions = {}
            budget = [MAX_VOXEL_WORK]
            probes = [0]
            recomputed = 0
            contribution_count = 0
            deadline = time.monotonic() + MAX_SCENE_SECONDS

            for key, instance in sorted(instances.items()):
                mesh_id = instance["mesh_id"]
                if mesh_id not in used_meshes:
                    if mesh_id not in meshes:
                        raise ValueError("Instance references an unknown mesh")
                    mesh = meshes[mesh_id]
                    mesh = {**mesh, 'colors': patches[mesh_id]} if mesh_id in patches else mesh
                    used_meshes[mesh_id] = mesh
                    hash_started = time.perf_counter()
                    value, hit, computed, changed = self._mesh_geometry_hash(
                        mesh_id, mesh, force=mesh_id in uploads,
                        store=next_hashes, committed=committed_hashes,
                    )
                    geometry_hashes[mesh_id] = value
                    if hit:
                        geometry_hash_hits += 1
                    if computed:
                        geometry_hash_computes += 1
                    if changed:
                        geometry_hash_changed += 1
                    geometry_hash_ms += (time.perf_counter() - hash_started) * 1000.0
                if instance.get('color') is not None:
                    color_or_block(instance['color'], BLOCKS)
                diff_started = time.perf_counter()
                old_instance = old_instances.get(key, {})
                same_transform = instance['transform'] == old_instance.get('transform') and mesh_id == old_instance.get('mesh_id')
                reuse = (
                    settings == old_settings
                    and key in previous
                    and same_transform
                    and geometry_hashes[mesh_id] == old_hashes.get(mesh_id)
                )
                scene_diff_ms += (time.perf_counter() - diff_started) * 1000.0
                if reuse:
                    contributions[key] = previous[key]
                    cached_instances += 1
                else:
                    voxel_started = time.perf_counter()
                    contributions[key] = voxelize(
                        used_meshes[mesh_id], instance["transform"], scale, origin, anchor,
                        budget, with_triangles=True, cancel=cancel, deadline=deadline,
                        probes=probes,
                    )
                    voxelize_ms += (time.perf_counter() - voxel_started) * 1000.0
                    recomputed += 1
                contribution_count += len(contributions[key])
                if contribution_count > MAX_CONTRIBUTION_CELLS:
                    # C-01: per-selection conversion cap (contribution cells). Split the
                    # SketchUp selection into parts and sync multiple times for larger models.
                    raise ValueError(
                        f'Model contribution limit exceeded ({MAX_CONTRIBUTION_CELLS:,} cells); '
                        'select a smaller group/component (or lower scale) and sync in parts'
                    )
            meshes = used_meshes
            # Pending hashes for used meshes only; committed on success below.
            committed_next_hashes = {
                mesh_id: next_hashes[mesh_id]
                for mesh_id in meshes
                if mesh_id in next_hashes
            }
            desired = {}
            desired_units = {}
            matches = {}
            unit_maps_next = {}
            for key, cells in contributions.items():
                instance = instances[key]
                mesh = meshes[instance['mesh_id']]
                # E29-P03: reuse unit map when contribution geometry object was cached.
                cached_units = (
                    old_unit_maps.get(key)
                    if key in previous and contributions[key] is previous[key]
                    else None
                )
                if mode == 'single':
                    merge_started = time.perf_counter()
                    positions = list(cells)
                    desired.update((p, block) for p in positions)
                    if cached_units is not None and len(cached_units) == len(positions):
                        units = cached_units
                    else:
                        units = assign_unit_ids(key, positions)
                    unit_maps_next[key] = units
                    desired_units.update(units)
                    contribution_merge_ms += (time.perf_counter() - merge_started) * 1000.0
                else:
                    if cancel is not None and cancel.is_set():
                        raise ValueError("Voxel computation cancelled")
                    material_started = time.perf_counter()
                    triangle_blocks = []
                    for color in mesh.get('colors', [None] * len(mesh['triangles'])):
                        color = color if color is not None else instance.get('color')
                        triangle_blocks.append(
                            self._resolve_material_color(
                                color, families, exclude, mode, block, matches,
                                cache_snapshot=material_cache_snapshot,
                                new_cache_entries=new_material_cache_entries,
                                cache_stats=material_cache_stats,
                            )
                        )
                    material_map_ms += (time.perf_counter() - material_started) * 1000.0
                    merge_started = time.perf_counter()
                    desired.update((p, triangle_blocks[triangle]) for p,triangle in cells.items())
                    pos_keys = cells.keys()
                    if cached_units is not None and len(cached_units) == len(cells):
                        units = cached_units
                    else:
                        units = assign_unit_ids(key, pos_keys)
                    unit_maps_next[key] = units
                    desired_units.update(units)
                    contribution_merge_ms += (time.perf_counter() - merge_started) * 1000.0
            clear_revoked = data.get('clear_revoked', False)
            if type(clear_revoked) is not bool:
                raise ValueError('clear_revoked must be a boolean')
            triangle_count = sum(len(mesh.get('triangles', [])) for mesh in meshes.values())
            with self.lock:
                self.check(data["session_id"])
                if cancel is not None and cancel.is_set():
                    raise ValueError("Voxel computation cancelled")
                # E30-A-R01: same bind_generation (+ token) contract as terminal publish.
                if not self._worker_may_commit_scene(
                    (data["session_id"], data["request_id"]),
                    bind_generation,
                    worker_token,
                ):
                    raise ValueError("Scene worker superseded by rebind")
                if clear_revoked:
                    self.revoked.clear()
                    self.revoke_epoch += 1
                desired = {p: block for p, block in desired.items() if p not in self.revoked}
                desired_units = {p: unit for p, unit in desired_units.items() if p in desired}
                # Keep full post-revoke target so height shrink→expand can restore cells.
                self.scene_target = dict(desired)
                self.scene_target_units = dict(desired_units)
                desired, desired_units, clipped = self._clip_desired_to_world_height(
                    desired, desired_units
                )
                self.clipped_out_of_world = clipped
                if clipped:
                    logging.warning(
                        "Clipped %s target cell(s) outside build height Y=%s…%s",
                        clipped, self.build_min_y, self.build_max_y,
                    )
                next_meshes = {i["mesh_id"]: meshes[i["mesh_id"]] for i in instances.values()}
                # E29-P02: skip full snapshot when durable scene content is unchanged.
                # Keep revision stable so clients are not stranded after a crash with a
                # bumped-but-unpersisted revision. last_request stays in-memory only.
                previous_inflight = self.inflight
                # True no-op: identical durable content. Do NOT require inflight is None —
                # mid-sync resubmits of the same model must skip revision/requeue/checkpoint
                # instead of retiring the in-flight batch and paying another full snapshot.
                needs_retry = bool(self.blocked) or bool(self.conflicts)
                heavy_unchanged = (
                    not clear_revoked
                    and not needs_retry
                    and desired == self.desired
                    and desired_units == self.desired_units
                    and contributions == previous
                    and settings == old_settings
                    and instances == old_instances
                    and next_meshes == self.meshes
                )
                self.meshes = next_meshes
                self.instances, self.contributions = instances, contributions
                self.mesh_geometry_hashes = committed_next_hashes
                self._instance_unit_maps = unit_maps_next
                self.settings, self.desired, self.desired_units = settings, desired, desired_units
                self._invalidate_ownership_stats()
                self.color_count = len(matches)
                self.candidate_count = candidate_count
                self.exclude = exclude
                self.color_matches = [matches[color] for color in sorted(
                    matches, key=lambda key: (0, key) if isinstance(key, str) else (1, key))[:32]]
                previous_revision = self.revision
                previous_last_request = self.last_request
                self.last_request = (data["request_id"], fingerprint)
                requeue_ms = 0.0
                if heavy_unchanged:
                    # No revision bump / requeue / durable rewrite for pure no-op scenes.
                    self.skipped = 0
                    self.ready = True
                else:
                    self.revision = previous_revision + 1
                    if self.inflight:
                        self.retired[self.inflight["batch_id"]] = self.inflight
                        self._trim_retired()
                        self.inflight = None
                    self.skipped = 0
                    self.ready = True
                    # Retry conflicts on an explicit new scene revision, never in a hot loop.
                    self.conflicts.clear()
                    self.blocked.clear()
                    requeue_started = time.perf_counter()
                    self.requeue()
                    requeue_ms = (time.perf_counter() - requeue_started) * 1000.0
                self.metrics["mesh_uploads"] += len(uploads)
                self.metrics["recomputed_instances"] += recomputed
                self.metrics["cached_instances"] = int(self.metrics.get("cached_instances", 0)) + cached_instances
                self.metrics["mesh_count"] = len(self.meshes)
                self.metrics["instance_count"] = len(self.instances)
                self.metrics["triangle_count"] = triangle_count
                self.metrics["contribution_cells"] = contribution_count
                self.metrics["target_blocks"] = len(desired)
                scene_ms = (time.perf_counter() - scene_started) * 1000.0
                self.metrics["scene_ms"] = round(self.metrics.get("scene_ms", 0.0) + scene_ms, 3)
                self.metrics["scene_calls"] = int(self.metrics.get("scene_calls", 0)) + 1
                self.metrics["voxelize_ms"] = round(self.metrics.get("voxelize_ms", 0.0) + voxelize_ms, 3)
                self.metrics["voxelize_calls"] = int(self.metrics.get("voxelize_calls", 0)) + recomputed
                for name, value in (
                    ("scene_validate_ms", scene_validate_ms),
                    ("scene_diff_ms", scene_diff_ms),
                    ("geometry_hash_ms", geometry_hash_ms),
                    ("material_map_ms", material_map_ms),
                    ("contribution_merge_ms", contribution_merge_ms),
                ):
                    self.metrics[name] = round(self.metrics.get(name, 0.0) + value, 3)
                    self.perf[name] = round(value, 3)
                self.perf["scene_ms"] = round(scene_ms, 3)
                self.perf["voxelize_ms"] = round(voxelize_ms, 3)
                self.perf["requeue_ms"] = round(requeue_ms, 3)
                self.perf["recomputed_instances"] = recomputed
                self.perf["cached_instances"] = cached_instances
                self.perf["mesh_count"] = len(self.meshes)
                self.perf["instance_count"] = len(self.instances)
                self.perf["triangle_count"] = triangle_count
                self.perf["contribution_cells"] = contribution_count
                self.perf["target_blocks"] = len(desired)
                self.metrics["geometry_hash_hits"] = int(
                    self.metrics.get("geometry_hash_hits", 0)
                ) + geometry_hash_hits
                self.metrics["geometry_hash_computes"] = int(
                    self.metrics.get("geometry_hash_computes", 0)
                ) + geometry_hash_computes
                self.metrics["geometry_hash_changed"] = int(
                    self.metrics.get("geometry_hash_changed", 0)
                ) + geometry_hash_changed
                self.metrics["voxel_probe_cells"] = int(
                    self.metrics.get("voxel_probe_cells", 0)
                ) + probes[0]
                self.perf["geometry_hash_hits"] = geometry_hash_hits
                self.perf["geometry_hash_computes"] = geometry_hash_computes
                self.perf["geometry_hash_changed"] = geometry_hash_changed
                self.perf["voxel_probe_cells"] = probes[0]
                for cache_key, cache_val in new_material_cache_entries.items():
                    self._remember_material_match(cache_key, cache_val)
                self.metrics["material_cache_hits"] = int(
                    self.metrics.get("material_cache_hits", 0)
                ) + material_cache_stats[0]
                self.metrics["material_cache_misses"] = int(
                    self.metrics.get("material_cache_misses", 0)
                ) + material_cache_stats[1]
                self.perf["material_cache_hits"] = material_cache_stats[0]
                self.perf["material_cache_misses"] = material_cache_stats[1]
                storage_started = time.perf_counter()
                if heavy_unchanged:
                    scene_storage_ms = 0.0
                    self.perf["scene_storage_skipped"] = 1
                    for key in (
                        "scene_storage_build_ms",
                        "scene_storage_encode_ms",
                        "scene_storage_write_ms",
                        "scene_storage_bak_ms",
                        "scene_storage_compact_ms",
                        "scene_storage_promote_ms",
                        "scene_storage_promote_validate_ms",
                        "scene_storage_promote_copy_ms",
                    ):
                        self.perf[key] = 0.0
                    self.perf["scene_storage_fsync_ms"] = None
                    # No-op still counts as committed for this worker's request.
                    self._mark_worker_scene_committed(
                        (data["session_id"], data["request_id"]), worker_token
                    )
                    self.metrics["scene_storage_ms"] = round(
                        self.metrics.get("scene_storage_ms", 0.0) + scene_storage_ms, 3
                    )
                    self.perf["scene_storage_ms"] = round(scene_storage_ms, 3)
                    return self.status()

                # In-memory engines (unit tests without state_path): no durable write.
                if not self.state_path:
                    self.perf["scene_storage_skipped"] = 0
                    self._mark_worker_scene_committed(
                        (data["session_id"], data["request_id"]), worker_token
                    )
                    scene_storage_ms = (time.perf_counter() - storage_started) * 1000.0
                    self.metrics["scene_storage_ms"] = round(
                        self.metrics.get("scene_storage_ms", 0.0) + scene_storage_ms, 3
                    )
                    self.perf["scene_storage_ms"] = round(scene_storage_ms, 3)
                    return self.status()

                # S-3: freeze snapshot under lock, then encode/write WITHOUT engine.lock
                # so /v1/batch and ack-next can proceed while the 100MB+ dump runs.
                self.perf["scene_storage_skipped"] = 0
                logging.info(
                    "checkpoint trigger reason=scene request_id=%s revision=%s lsn=%s",
                    data.get("request_id"),
                    self.revision,
                    self.last_applied_lsn,
                )
                build_started = time.perf_counter()
                frozen_value, frozen_lsn = self._freeze_checkpoint_value()
                build_ms = (time.perf_counter() - build_started) * 1000.0
                self.perf["scene_storage_build_ms"] = round(build_ms, 3)
                scene_revision = self.revision
                scene_request_id = data["request_id"]
                rollback = {
                    "previous_revision": previous_revision,
                    "previous_last_request": previous_last_request,
                    "previous_inflight": previous_inflight,
                    "scene_revision": scene_revision,
                    "request_id": scene_request_id,
                    "worker_token": worker_token,
                    "session_id": data["session_id"],
                }
            # ---- engine.lock released: HTTP batch/ack can run during encode/write ----
            try:
                # compact=False: WAL rewrite stays off the scene return path; periodic
                # checkpoint will compact once thresholds are hit.
                # preserve_backup=True during replace so a mid-write crash keeps the prior
                # bak; then promote new primary→bak so primary loss recovers scene content.
                stats = self._write_frozen_checkpoint(
                    frozen_value,
                    frozen_lsn,
                    preserve_backup=True,
                    compact=False,
                    tmp_tag=f"scene-{frozen_lsn}-{uuid.uuid4().hex[:8]}",
                )
                if not stats.get("snapshot_skipped"):
                    with self._checkpoint_io_lock:
                        if self.store is not None and self.state_path:
                            promote_stats = self.store.promote_primary_to_bak()
                            stats = {**stats, **promote_stats}
            except Exception as persist_error:
                with self.lock:
                    if self.revision == rollback["scene_revision"]:
                        self.revision = rollback["previous_revision"]
                        self.last_request = rollback["previous_last_request"]
                        if rollback["previous_inflight"] is not None:
                            self.retired.pop(rollback["previous_inflight"]["batch_id"], None)
                            self.inflight = rollback["previous_inflight"]
                        self.ready = False
                        self._enter_recovery_failure(
                            f"Scene checkpoint failed after partial in-memory update: {persist_error}",
                            preserve_backup=True,
                        )
                    raise Conflict(
                        f"Core recovery failed; rebind and synchronize selection ({self.recovery_error})",
                        code=RECOVERY_REQUIRED,
                    ) from persist_error
            with self.lock:
                if stats.get("snapshot_skipped"):
                    # Rare: a newer durable checkpoint won the race. Scene memory is still
                    # ahead — force a follow-up async checkpoint rather than rolling back.
                    self._periodic_checkpoint_pending = True
                    self._schedule_background_checkpoint()
                    logging.warning(
                        "scene checkpoint skipped stale_lsn=%s; scheduled follow-up",
                        frozen_lsn,
                    )
                elif self.revision == rollback["scene_revision"]:
                    self._sync_store()
                    self.checkpoint_lsn = max(self.checkpoint_lsn, int(frozen_lsn))
                    if self.store is not None:
                        self.store.checkpoint_lsn = self.checkpoint_lsn
                        self.store.clear_append_block()
                    self._apply_persist_stats(stats)
                self._mark_worker_scene_committed(
                    (rollback["session_id"], rollback["request_id"]),
                    rollback["worker_token"],
                )
                scene_storage_ms = (time.perf_counter() - storage_started) * 1000.0
                self.metrics["scene_storage_ms"] = round(
                    self.metrics.get("scene_storage_ms", 0.0) + scene_storage_ms, 3
                )
                self.perf["scene_storage_ms"] = round(scene_storage_ms, 3)
                if stats:
                    self.perf["scene_storage_encode_ms"] = round(
                        float(stats.get("checkpoint_encode_ms", 0.0) or 0.0), 3
                    )
                    self.perf["scene_storage_write_ms"] = round(
                        float(stats.get("checkpoint_write_ms", 0.0) or 0.0), 3
                    )
                    self.perf["scene_storage_fsync_ms"] = round(
                        float(stats.get("checkpoint_fsync_ms", 0.0) or 0.0), 3
                    )
                    self.perf["scene_storage_compact_ms"] = round(
                        float(stats.get("compact_ms", 0.0) or 0.0), 3
                    )
                    self.perf["scene_storage_promote_ms"] = round(
                        float(stats.get("bak_promote_ms", 0.0) or 0.0), 3
                    )
                return self.status()
        finally:
            self.computing.release()

    def heartbeat(self, data):
        session_id = data.get('session_id')
        acquired = self.lock.acquire(timeout=0.25)
        if acquired:
            try:
                self.check(session_id)
                self.last_mc_seen = self.clock()
                return self.status()
            finally:
                self.lock.release()
        # Fast-path lease renewal when self.lock is held by a large scene commit / checkpoint
        # so MC background heartbeat never times out and falsely demotes Core to unreachable.
        binding = self.binding
        if binding is not None and binding.get('session_id') == session_id:
            self.last_mc_seen = self.clock()
            return {
                'connected': True,
                'busy': True,
                'pending': len(self.remaining),
                'conflicts': len(self.conflicts),
                'skipped': self.skipped,
                'revoke_epoch': self.revoke_epoch,
            }
        with self.lock:
            self.check(session_id)
            self.last_mc_seen = self.clock()
            return self.status()

    @staticmethod
    def _undo_fingerprint(data, coords):
        return digest({
            "positions": sorted(list(item) for item in coords),
            "epoch": data.get("epoch"),
            "world_id": data.get("world_id"),
            "dimension": data.get("dimension"),
        })

    def _remember_undo(self, undo_id, fingerprint):
        if undo_id in self.processed_undo_ids:
            self.processed_undo_ids[undo_id] = fingerprint
            return
        self.processed_undo_ids[undo_id] = fingerprint
        self.processed_undo_order.append(undo_id)
        while len(self.processed_undo_order) > 256:
            old = self.processed_undo_order.popleft()
            self.processed_undo_ids.pop(old, None)

    def undo(self, data, *, expected_generation=None):
        with self.lock:
            if expected_generation is not None and expected_generation != self.bind_generation:
                raise Conflict(
                    "Payload upload superseded by a newer binding",
                    code="PAYLOAD_SUPERSEDED",
                )
            positions = data.get("positions")
            if not isinstance(positions, list) or not positions:
                raise ValueError("Undo positions must be a non-empty list")
            undo_id = data.get("undo_id")
            session_id = data["session_id"]
            # D5-R06: idempotent flush only when this undo_id caused undo_recovery.
            matching_undo_recovery = (
                isinstance(undo_id, str)
                and bool(undo_id)
                and self.undo_recovery is not None
                and self.undo_recovery.get("undo_id") == undo_id
                and self.undo_recovery.get("session_id") == str(session_id)
                and undo_id in self.processed_undo_ids
            )
            idempotent_flush = (
                isinstance(undo_id, str)
                and bool(undo_id)
                and undo_id in self.processed_undo_ids
            )
            if matching_undo_recovery:
                if not self.binding or session_id != self.binding["session_id"]:
                    raise Conflict("Minecraft binding changed; reconnect and synchronize selection")
            elif idempotent_flush and self.recovery_error and self.undo_recovery is None:
                # Historical undo receipt must not bypass non-undo Recovery Required.
                self.check(session_id)
            elif idempotent_flush and self.undo_recovery is not None:
                # Wrong undo_id under undo recovery — still blocked.
                self.check(session_id)
            else:
                self.check(session_id)
            epoch = data.get("epoch", self.revoke_epoch)
            if type(epoch) is not int:
                raise ValueError("undo epoch must be an integer")
            if epoch > self.revoke_epoch:
                raise ValueError("undo epoch is ahead of the bound world")
            if self.binding:
                world_id = data.get("world_id")
                dimension = data.get("dimension")
                if world_id is not None and world_id != self.binding.get("world_id"):
                    raise Conflict("Undo world_id does not match binding")
                if dimension is not None and dimension != self.binding.get("dimension"):
                    raise Conflict("Undo dimension does not match binding")
            coords = {position(item) for item in positions}
            fingerprint = self._undo_fingerprint(data, coords)
            if undo_id is not None:
                if type(undo_id) is not str or not undo_id:
                    raise ValueError("undo_id must be a non-empty string")
                if undo_id in self.processed_undo_ids:
                    previous = self.processed_undo_ids[undo_id]
                    if previous is not None and previous != fingerprint:
                        raise Conflict("Undo ID reused with different content")
                    self.last_mc_seen = self.clock()
                    # Prior apply may have updated memory but failed to flush; never ACK without durable state.
                    try:
                        self._durable_checkpoint(promote_bak=True)
                    except Exception as persist_error:
                        self._enter_recovery_failure(
                            f"Undo checkpoint failed on idempotent retry: {persist_error}",
                            undo_recovery={"session_id": session_id, "undo_id": undo_id},
                        )
                        raise Conflict(
                            f"Core recovery failed; rebind and synchronize selection ({self.recovery_error})",
                            code=RECOVERY_REQUIRED,
                        ) from persist_error
                    if matching_undo_recovery or (
                        self.undo_recovery
                        and self.undo_recovery.get("undo_id") == undo_id
                        and self.undo_recovery.get("session_id") == str(session_id)
                    ):
                        self._clear_undo_recovery_and_restore()
                        # D5-R13: persist ready/requeue — snapshot must not stay ready=false.
                        try:
                            self._durable_checkpoint(promote_bak=True)
                        except Exception as persist_error:
                            self._enter_recovery_failure(
                                f"Undo checkpoint failed after recovery restore: {persist_error}",
                                undo_recovery={"session_id": session_id, "undo_id": undo_id},
                            )
                            raise Conflict(
                                f"Core recovery failed; rebind and synchronize selection ({self.recovery_error})",
                                code=RECOVERY_REQUIRED,
                            ) from persist_error
                    return self.status()
            # Intent (revoked tombstones) is epoch-gated. Physical deletes still
            # reconcile ownership so Core cannot stay "converged" while MC is air.
            undo_floor = max(int(self.sequence), 0)
            if epoch >= self.revoke_epoch:
                self.revoked.update(coords)
                for item in coords:
                    self.desired.pop(item, None)
                    self.scene_target.pop(item, None)
                    self.scene_target_units.pop(item, None)
                    self.desired_units.pop(item, None)
                    self._ack_clear(item, floor=undo_floor)
                    self.conflicts.pop(item, None)
                    self.blocked.discard(item)
            else:
                # D5-R14: stale-epoch always clears ack + raises seq floor (keep desired).
                # Even if item is not yet in self.acknowledged, setting the seq floor prevents
                # a delayed in-flight SET ACK (seq <= undo_floor) from resurrecting ownership.
                for item in coords:
                    self._ack_clear(item, floor=undo_floor)
                    self.conflicts.pop(item, None)
                    self.blocked.discard(item)
            self._invalidate_ownership_stats()
            if undo_id is not None:
                self._remember_undo(undo_id, fingerprint)
            self.update_positions(coords)
            # E30-D-R08: undo creates seq floors; prune unreferenced overflow immediately.
            self._prune_ack_seq_tombstones()
            self.last_mc_seen = self.clock()
            # Promote bak so primary loss cannot revive pre-undo desired/ack.
            # D5-R01/R06: checkpoint failure enters recovery-required (keep delete evidence).
            try:
                self._durable_checkpoint(promote_bak=True)
            except Exception as persist_error:
                self._enter_recovery_failure(
                    f"Undo checkpoint failed after partial in-memory update: {persist_error}",
                    undo_recovery=(
                        {"session_id": session_id, "undo_id": undo_id}
                        if isinstance(undo_id, str) and undo_id
                        else None
                    ),
                )
                raise Conflict(
                    f"Core recovery failed; rebind and synchronize selection ({self.recovery_error})",
                    code=RECOVERY_REQUIRED,
                ) from persist_error
            return self.status()

    def batch(self, session, *, run_deferred_checkpoint=True):
        with self.lock:
            result = self._batch_locked(session)
            need_checkpoint = run_deferred_checkpoint and self._periodic_checkpoint_pending
            if need_checkpoint:
                self._schedule_background_checkpoint()
        return result

    def _batch_locked(self, session):
        """Issue next batch. Caller must hold ``self.lock``.

        Periodic checkpoint is never paid here — callers schedule
        ``_safe_background_checkpoint`` after releasing the lock.
        """
        self.check(session)
        self.last_mc_seen = self.clock()
        # Only return a batch that was already durable (prior successful WAL).
        if self.inflight:
            return copy.deepcopy(self.inflight)
        operations = []
        taken = []
        if self.ready:
            # Frozen construction budget: 512 ops/batch (README / E29).
            while len(operations) < 512 and self.dispatch_order:
                p = self.dispatch_order.popleft()
                self._in_dispatch.discard(p)
                # Lazy tombstones: skip stale/blocked/already-converged entries.
                if p not in self.remaining or p in self.blocked:
                    continue
                if not self._position_needs_dispatch(p, set()):
                    self.remaining.discard(p)
                    continue
                operation = {"pos": list(p)}
                if p in self.desired:
                    operation.update(op="set", block=self.desired[p])
                else:
                    # R7-02: unreachable for new dispatch — `_position_needs_dispatch`
                    # never enqueues acknowledged orphans. Kept for WAL-replayed
                    # inflight batches that still carry legacy release ops.
                    operation["op"] = "release"
                operations.append(operation)
                taken.append(p)
        if not operations:
            return {"type": "idle", **self.status()}
        previous_sequence = self.sequence
        self.sequence += 1
        batch_id = str(uuid.uuid4())
        record = {
            "type": "batch_issued",
            "batch_id": batch_id,
            "sequence": self.sequence,
            "session_id": session,
            "revision": self.revision,
            "bind_generation": self.bind_generation,
            "operations": operations,
        }
        try:
            durable = self._append_durable_transaction(record)
        except Exception:
            self.sequence = previous_sequence
            for p in taken:
                if self._position_needs_dispatch(p, set()):
                    self.remaining.add(p)
            self._merge_into_dispatch(taken)
            raise
        # Durable first, then memory.
        self._apply_batch_issued_transaction(durable)
        self._mark_applied(durable["lsn"])
        return copy.deepcopy(self.inflight)

    def ack(self, data):
        with self.lock:
            return self._ack_locked(data)

    def _ack_locked(self, data):
        """Apply ACK. Caller must hold ``self.lock``."""
        self.check(data["session_id"])
        self.last_mc_seen = self.clock()
        txn = self._validate_ack(data)
        if txn.get("idempotent"):
            # Durable no-op: optional WAL fsync already implied by prior record.
            return self.status()
        record = {
            "type": "batch_ack",
            "batch_id": txn["batch_id"],
            "session_id": txn["session_id"],
            "revision": txn["revision"],
            "bind_generation": txn["bind_generation"],
            "results": txn["results"],
            "fingerprint": txn["fingerprint"],
            "stale": txn["stale"],
        }
        durable = self._append_durable_transaction(record)
        apply_txn = {
            **txn,
            "lsn": durable["lsn"],
        }
        self._apply_ack_transaction(apply_txn)
        self._mark_applied(durable["lsn"])
        # PERF-03: never sync-checkpoint inside ACK; next batch()/idle runs it.
        self._periodic_checkpoint_pending = True
        return self.status()

    def ack_next(self, data):
        # Keep acknowledgment and the next immutable batch under the same lock,
        # but do not pay periodic checkpoint before returning the next batch (R-3).
        with self.lock:
            status = self._ack_locked(data)
            nxt = self._batch_locked(data["session_id"])
            if self._periodic_checkpoint_pending:
                self._schedule_background_checkpoint()
        return {**status, "next": nxt}

    def _rebuild_unit_ranks(self, positions):
        """Rank placement units by centroid chunk so blobs finish nearby without hopping."""
        totals = {}
        for p in positions:
            unit = self.desired_units.get(p, "")
            stats = totals.get(unit)
            if stats is None:
                totals[unit] = [p[0] // 16, p[2] // 16, 1]
            else:
                stats[0] += p[0] // 16
                stats[1] += p[2] // 16
                stats[2] += 1
        ranked = sorted(
            totals.items(),
            key=lambda item: (
                item[1][0] // item[1][2],
                item[1][1] // item[1][2],
                item[0],
            ),
        )
        self._unit_rank = {unit: index for index, (unit, _) in enumerate(ranked)}

    def _ensure_unit_ranks(self, positions):
        """E29-P03: assign ranks only for unknown units — keep existing ranks stable."""
        totals = {}
        for p in positions:
            unit = self.desired_units.get(p, "")
            if unit in self._unit_rank:
                continue
            stats = totals.get(unit)
            if stats is None:
                totals[unit] = [p[0] // 16, p[2] // 16, 1]
            else:
                stats[0] += p[0] // 16
                stats[1] += p[2] // 16
                stats[2] += 1
        if not totals:
            return
        ranked = sorted(
            totals.items(),
            key=lambda item: (
                item[1][0] // item[1][2],
                item[1][1] // item[1][2],
                item[0],
            ),
        )
        base = (max(self._unit_rank.values()) + 1) if self._unit_rank else 0
        for index, (unit, _) in enumerate(ranked):
            self._unit_rank[unit] = base + index

    def _queue_key(self, p):
        # Finish one connected unit (group/component blob) before the next; within a
        # unit keep chunk locality for ticket/prefetch throughput.
        unit = self.desired_units.get(p, "")
        rank = self._unit_rank.get(unit, 0)
        return (rank, p[0] // 16, p[2] // 16, p[1], p[0], p[2])

    def _inflight_positions(self):
        if not self.inflight:
            return set()
        return {tuple(op["pos"]) for op in self.inflight["operations"]}

    def _position_needs_dispatch(self, p, inflight_positions):
        if p in self.blocked or p in inflight_positions:
            return False
        block = self.desired.get(p)
        if block is None:
            # R7-02 product policy: never auto-release on shrink/delete/move.
            # SU delete must not erase Minecraft buildings; leftovers stay in
            # `acknowledged` so ownership, conflicts, and explicit undo still work.
            # (Also avoids multi-minute chunk walks on large orphan sets.)
            return False
        if p in self.forced:
            return True
        return self.acknowledged.get(p) != block

    def _merge_into_dispatch(self, added):
        fresh = [p for p in added if p not in self._in_dispatch]
        if not fresh:
            return
        # E29-P03: append ranks for new units only so existing dispatch order stays valid.
        self._ensure_unit_ranks(fresh)
        fresh.sort(key=self._queue_key)
        if not self.dispatch_order:
            self.dispatch_order = deque(fresh)
            self._in_dispatch.update(fresh)
            return
        # Merge two already-sorted sequences (O(n+m)) instead of full re-sort.
        existing = self.dispatch_order
        merged = []
        i = 0
        j = 0
        existing_list = list(existing)
        n_existing = len(existing_list)
        n_fresh = len(fresh)
        while i < n_existing and j < n_fresh:
            if self._queue_key(fresh[j]) < self._queue_key(existing_list[i]):
                merged.append(fresh[j])
                j += 1
            else:
                merged.append(existing_list[i])
                i += 1
        if i < n_existing:
            merged.extend(existing_list[i:])
        if j < n_fresh:
            merged.extend(fresh[j:])
        self.dispatch_order = deque(merged)
        self._in_dispatch.update(fresh)

    def rebuild_queue(self):
        """Full remaining + dispatch_order rebuild (scene / bind / restore)."""
        return self.requeue()

    def update_positions(self, positions):
        """Local queue update for ACK / undo / forced / blocked deltas."""
        started = time.perf_counter()
        inflight_positions = self._inflight_positions()
        added = []
        for raw in positions:
            p = tuple(raw)
            if self._position_needs_dispatch(p, inflight_positions):
                if p not in self.remaining:
                    self.remaining.add(p)
                    added.append(p)
            else:
                self.remaining.discard(p)
        self._merge_into_dispatch(added)
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        self.metrics["queue_update_ms"] = round(self.metrics.get("queue_update_ms", 0.0) + elapsed_ms, 3)
        self.metrics["queue_update_calls"] = int(self.metrics.get("queue_update_calls", 0)) + 1
        self.metrics["queue_update_changed"] = len(added)
        self.perf["queue_update_ms"] = round(elapsed_ms, 3)
        self.perf["queue_update_changed"] = len(added)

    def requeue(self):
        """Full rebuild of remaining + dispatch_order (scene/bind/restore)."""
        started = time.perf_counter()
        inflight_positions = self._inflight_positions()
        # Drop force markers for cells no longer desired — never turn them into mass release.
        self.forced = {p for p in self.forced if p in self.desired}
        changed = {
            p for p, block in self.desired.items()
            if p in self.forced or self.acknowledged.get(p) != block
        }
        changed.difference_update(self.blocked)
        changed.difference_update(inflight_positions)
        self.remaining = changed
        self._rebuild_unit_ranks(changed)
        ordered = sorted(changed, key=self._queue_key)
        self.dispatch_order = deque(ordered)
        self._in_dispatch = set(ordered)
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        self.metrics["requeue_ms"] = round(self.metrics.get("requeue_ms", 0.0) + elapsed_ms, 3)
        self.metrics["requeue_calls"] = int(self.metrics.get("requeue_calls", 0)) + 1
        self.metrics["requeue_changed"] = len(changed)
        self.perf["requeue_ms"] = round(elapsed_ms, 3)
        self.perf["requeue_changed"] = len(changed)

    def unbind(self, data):
        """R17-02: explicitly release Core binding when Minecraft clears its reference point."""
        session = data.get("session_id")
        if not isinstance(session, str) or not session:
            raise ValueError("session_id must be a non-empty string")
        with self.lock:
            if self.recovery_error:
                raise Conflict(
                    f"Core recovery failed; rebind and synchronize selection ({self.recovery_error})",
                    code=RECOVERY_REQUIRED,
                )
            if not self.binding or self.binding.get("session_id") != session:
                return self.status()
            if self.computing.locked() or (self.scene_job and self.scene_job.get("state") == "computing"):
                raise Conflict("Scene computing; retry unbind shortly")
            self.binding = None
            self.reverse_job = None
            self.reverse_receipt = None
            self.revision = 0
            self.meshes, self.instances, self.contributions = {}, {}, {}
            self.mesh_geometry_hashes.clear()
            self._material_match_cache.clear()
            self._instance_unit_maps.clear()
            self.settings, self.last_request, self.last_ack = None, None, None
            self.desired, self.desired_units, self.conflicts = {}, {}, {}
            self.scene_target, self.scene_target_units = {}, {}
            self._unit_rank = {}
            self.inflight, self.sequence, self.ready = None, 0, False
            self.retired.clear()
            self.retired_acks.clear()
            self.forced.clear()
            self.remaining, self.skipped = set(), 0
            self.clipped_out_of_world = 0
            self.blocked.clear()
            self.dispatch_order.clear()
            self._in_dispatch.clear()
            self.scene_job = None
            self.acknowledged = {}
            self.acknowledged_seq = {}
            self._invalidate_ownership_stats()
            self.bind_generation += 1
            self.last_mc_seen = None
            if self.state_path:
                try:
                    self._durable_checkpoint(promote_bak=True)
                except Exception as persist_error:
                    logging.warning("Unbind checkpoint failed: %s", persist_error)
            return self.status()

    def reverse_upload(self, data):
        session = data['session_id']
        job_id = data['job_id']
        if not isinstance(job_id, str) or not 1 <= len(job_id) <= 80:
            raise ValueError('Invalid export job ID')
        fingerprint = digest(data)
        with self.lock:
            self.check(session)
            if self.reverse_receipt and self.reverse_receipt['session_id'] == session and self.reverse_receipt['job_id'] == job_id:
                if self.reverse_receipt['digest'] != fingerprint:
                    raise Conflict('Export job ID reused with different data')
                return {'job_id': job_id, 'stats': self.reverse_receipt['stats']}
            if self.reverse_job and self.reverse_job['session_id'] == session:
                if (
                    self.reverse_job['job_id'] == job_id
                    and self.reverse_receipt
                    and self.reverse_receipt.get('digest') == fingerprint
                ):
                    return {'job_id': job_id, 'stats': self.reverse_job['stats']}
                raise Conflict('A reverse import is awaiting SketchUp receipt', code='REVERSE_AWAITING_RECEIPT')
            binding = dict(self.binding)
        if not self.reverse_computing.acquire(blocking=False):
            raise Conflict('Reverse export computing; retry', code='REVERSE_COMPUTING')
        try:
            result = mesh_area(data)
            with self.lock:
                self.check(session)
                if self.reverse_receipt and self.reverse_receipt['job_id'] == job_id:
                    if self.reverse_receipt['digest'] != fingerprint:
                        raise Conflict('Export job ID reused with different data')
                    return {'job_id': job_id, 'stats': self.reverse_receipt['stats']}
                if self.reverse_job:
                    if (
                        self.reverse_job['job_id'] != job_id
                        or not self.reverse_receipt
                        or self.reverse_receipt.get('digest') != fingerprint
                    ):
                        raise Conflict('A reverse import is awaiting SketchUp receipt', code='REVERSE_AWAITING_RECEIPT')
                    return {'job_id': job_id, 'stats': self.reverse_job['stats']}
                self.reverse_job = {**result, 'job_id': job_id, 'session_id': session,
                                    'anchor': binding['anchor'], 'dimension': binding['dimension']}
                self.reverse_receipt = {'job_id': job_id, 'session_id': session, 'digest': fingerprint, 'stats': result['stats']}
                self.last_mc_seen = self.clock()
                self.persist()
            return {'job_id': job_id, 'stats': result['stats']}
        finally:
            self.reverse_computing.release()

    def reverse_get(self, session):
        with self.lock:
            self.check(session)
            job = self.reverse_job
            return dict(job) if job and job['session_id'] == session else {'job_id': None}

    def reverse_ack(self, data):
        with self.lock:
            self.check(data['session_id'])
            if self.reverse_job and self.reverse_job['job_id'] != data['job_id']:
                raise Conflict('Reverse job changed')
            self.reverse_job = None
            self.persist()
            return {'received': True}

    def status(self):
        with self.lock:
            queued = len(self.remaining) if self.ready else 0
            inflight_count = len(self.inflight["operations"]) if self.inflight else 0
            pending = queued + inflight_count if self.ready else 0
            # R7-02: owned_blocks = full MC ownership inventory (incl. retained orphans).
            # matched_blocks = ownership still on the current target; orphan_blocks = retained.
            # pending==0 means dispatch converged — not that the world equals the model.
            # R8-02: cache counts across ack/status polls until ownership maps change.
            orphan_blocks, matched_blocks, owned_total = self._ownership_stats_tuple()
            return {"protocol": 1, "binding": self.binding, "revision": self.revision,
                    "reverse_pending": (
                        self.reverse_job['job_id']
                        if self.reverse_job and self.binding and self.reverse_job.get('session_id') == self.binding.get('session_id')
                        else None
                    ),
                    # 60s lease: singleplayer pause / tick lag commonly exceeds the old 15s
                    # window and falsely showed "游戏离线" while MC was still bound.
                    "minecraft_online": self.last_mc_seen is not None and self.clock()-self.last_mc_seen <= MC_ONLINE_LEASE_SECONDS,
                    "ready": self.ready, "computing": self.computing.locked() or bool(self.scene_job and self.scene_job["state"] == "computing"), "scene_job": self.scene_job,
                    "target_blocks": len(self.desired), "owned_blocks": owned_total,
                    "matched_blocks": matched_blocks,
                    "orphan_blocks": orphan_blocks,
                    "build_min_y": self.build_min_y, "build_max_y": self.build_max_y,
                    "clipped_out_of_world": self.clipped_out_of_world,
                    "queued": queued, "inflight": inflight_count, "pending": pending,
                    "skipped": self.skipped, "conflicts": len(self.conflicts), "metrics": dict(self.metrics),
                    "perf": dict(self.perf),
                    "palette_version": PALETTE_VERSION, "candidate_count": self.candidate_count,
                    "catalog_count": len(CATALOG), "palette_categories": [{"id":key, "label":label, "count":len(CATEGORY_BLOCKS[key])} for key,label in CATEGORY_LABELS.items()],
                    "exclude": list(self.exclude), "color_count": self.color_count,
                    "color_matches": self.color_matches, "migration_warning": self.last_migration_warning,
                    "revoke_epoch": self.revoke_epoch, "bind_generation": self.bind_generation,
                    "recovery_error": self.recovery_error,
                    # C-06: surface WAL append lock so operators can see half-stuck dispatch.
                    "wal_append_blocked": bool(getattr(self.store, "append_blocked", False))}
