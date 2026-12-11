package com.su2mc;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Optional Minecraft-side timing histogram for Phase 2.3 baselines.
 * Disabled by default; enable via {@link #enable()} or {@code SU2MC_MC_PERF=1}.
 * P95/P99 use a bounded ring of the last {@link #SAMPLE_CAP} samples; avg/max cover all samples.
 */
public final class McPerfStats {
    private static final int SAMPLE_CAP = 1024;
    private static final int SLOW_SAMPLE_CAP = 32;
    private static final int SLOW_TOP_CAP = 10;

    public static final String APPLY_TICK = "apply_tick_ms";
    public static final String BRIDGE_TICK = "bridge_tick_ms";
    public static final String SERVER_MSPT = "server_mspt_ms";
    public static final String PREPARE_SCAN = "prepare_scan_ms";
    /** L28: ensureImportChunk / load waits inside prepare scan. */
    public static final String PREPARE_CHUNK = "prepare_chunk_ms";
    /** L28: getBlockState / owned / before_* inside prepare scan. */
    public static final String PREPARE_WORLD_READ = "prepare_world_read_ms";
    /** L28: prepareRow / early result construction. */
    public static final String PREPARE_ROW_BUILD = "prepare_row_build_ms";
    public static final String PREPARE_WAL = "prepare_wal_ms";
    public static final String BLOCK_APPLY = "block_apply_ms";
    /** L14: import window sync inside apply/undo mutate. */
    public static final String CHUNK_WINDOW = "chunk_window_ms";
    /** L14: ticket / ensureImportChunk request cost. */
    public static final String CHUNK_REQUEST = "chunk_request_ms";
    /** L14: live world/owned reads before mutate. */
    public static final String WORLD_READ = "world_read_ms";
    /** L14: sum of setBlockState wall time. */
    public static final String BLOCK_SET = "block_set_ms";
    /** L14: slowest single setBlockState in the scene. */
    public static final String BLOCK_SET_MAX = "block_set_max_ms";
    /** L14: RESULT / history JSON build after mutate. */
    public static final String RESULT_BUILD = "result_build_ms";
    public static final String RESULT_WAL = "result_wal_ms";
    public static final String UNDO_LOG = "undo_log_ms";
    public static final String UNDO_TICK = "undo_tick_ms";
    public static final String UNDO_ENQUEUE = "undo_enqueue_ms";
    public static final String UNDO_WORLD_REMOVE = "undo_world_remove_ms";
    public static final String UNDO_RESULT_WAL = "undo_result_wal_ms";
    public static final String UNDO_OWNED_FLUSH = "undo_owned_flush_ms";
    public static final String UNDO_NOTICE = "undo_notice_ms";
    public static final String UNDO_HISTORY = "undo_history_ms";
    public static final String UNDO_DRAIN_META = "undo_drain_meta_ms";
    public static final String OWNED_SORT = "owned_sort_ms";
    /** JSON object construction for owned entries (not full state string encode). */
    public static final String OWNED_JSON_BUILD = "owned_json_build_ms";
    /** Alias for older call sites / report keys. */
    @Deprecated
    public static final String OWNED_ENCODE = OWNED_JSON_BUILD;
    public static final String STATE_JSON_ENCODE = "state_json_encode_ms";
    public static final String STATE_FILE_WRITE = "state_file_write_ms";
    public static final String STATE_REPLACE = "state_replace_ms";
    public static final String STATE_WRITE = "state_write_ms";
    public static final String OWNED_CHECKPOINT = "owned_checkpoint_ms";
    public static final String ACK_RTT = "ack_rtt_ms";

    private boolean enabled = "1".equals(System.getenv("SU2MC_MC_PERF"))
            || "1".equals(System.getenv("SU2MC_MC_PERF_LARGE"))
            || "1".equals(System.getenv("SU2MC_MC_PERF_XLARGE"));
    private final Map<String, Metric> metrics = new LinkedHashMap<>();
    private final ArrayDeque<JsonObject> slowSamples = new ArrayDeque<>();
    private final List<JsonObject> slowTop = new ArrayList<>();
    private long stateWriteBytes;
    private long stateWriteCalls;
    private long ownedCheckpointBytes;
    private long ownedCheckpointWriteBytes;
    private long ownedCheckpointDiskBytes;
    private long batchWalBytes;
    private long batchWalCompactBytes;
    private long undoLogBytes;
    private long undoNoticeBytes;
    private long fullOwnedSnapshots;
    private long prepareWalCalls;
    private long resultWalCalls;
    private long undoForceCalls;
    private long batchWalForceCalls;
    private long batchWalForceMsSum;
    private long persistQueueWaitMsSum;
    private long persistQueueWaitCalls;
    private long chunkWaitTicks;
    private long chunkWaitChecks;
    private long chunkTicketRequests;
    private long chunkTicketReleases;
    private long chunkReloadCount;
    private long chunkLoadLatencyMsSum;
    private long chunkLoadLatencySamples;
    private long chunkTicketHoldMsSum;
    private long chunkTicketHoldSamples;
    private long chunkPrefetchHits;
    private long chunkActiveTicketsMax;
    /** J07: last SyncBridge.tick seq that counted a wait (not wall-clock 45ms). */
    private long lastChunkWaitTickSeq = -1;
    private long blocksApplied;
    private long worldMutations;
    /** E29-P01: Real Tick samples with zero world mutations this waitTick. */
    private long idleTicks;
    private long productiveTicks;
    private long idleMutationBaseline;
    private long recoveredAir;
    private long ownershipChanges;
    private long wallStartNanos;
    private long ackReadyNanos;
    private double blockSetMaxMs;
    private long gcMarkMillis = -1L;
    private long perfTickSeq;
    private long simTickSeq;
    private String tickKind = "server";
    /** L27: accumulators for the current path / server tick (reset via beginTickLocal). */
    private double tickBlockSetSumMs;
    private double tickBlockSetMaxMs;
    private double tickChunkWindowMs;
    private double tickChunkRequestMs;
    private double tickWorldReadMs;
    private double tickResultBuildMs;
    private long tickMutations;
    private int tickFocusCx = Integer.MIN_VALUE;
    private int tickFocusCz = Integer.MIN_VALUE;
    private long tickMutationsBaseline;

    public void enable() { enabled = true; }
    public void disable() { enabled = false; }
    public boolean enabled() { return enabled; }

    public void reset() {
        metrics.clear();
        slowSamples.clear();
        slowTop.clear();
        stateWriteBytes = 0;
        stateWriteCalls = 0;
        ownedCheckpointBytes = 0;
        ownedCheckpointWriteBytes = 0;
        ownedCheckpointDiskBytes = 0;
        batchWalBytes = 0;
        batchWalCompactBytes = 0;
        undoLogBytes = 0;
        undoNoticeBytes = 0;
        fullOwnedSnapshots = 0;
        prepareWalCalls = 0;
        resultWalCalls = 0;
        undoForceCalls = 0;
        batchWalForceCalls = 0;
        batchWalForceMsSum = 0;
        persistQueueWaitMsSum = 0;
        persistQueueWaitCalls = 0;
        chunkWaitTicks = 0;
        chunkWaitChecks = 0;
        chunkTicketRequests = 0;
        chunkTicketReleases = 0;
        chunkReloadCount = 0;
        chunkLoadLatencyMsSum = 0;
        chunkLoadLatencySamples = 0;
        chunkTicketHoldMsSum = 0;
        chunkTicketHoldSamples = 0;
        chunkPrefetchHits = 0;
        chunkActiveTicketsMax = 0;
        lastChunkWaitTickSeq = -1;
        blocksApplied = 0;
        worldMutations = 0;
        idleTicks = 0;
        productiveTicks = 0;
        idleMutationBaseline = 0;
        recoveredAir = 0;
        ownershipChanges = 0;
        wallStartNanos = 0;
        ackReadyNanos = 0;
        blockSetMaxMs = 0;
        gcMarkMillis = -1L;
        perfTickSeq = 0;
        simTickSeq = 0;
        tickKind = "server";
        clearTickLocal();
    }

    public void markWallStart() {
        if (!enabled) return;
        wallStartNanos = System.nanoTime();
    }

    /** L25: snapshot GC collection time (call at START_SERVER_TICK / path start). */
    public void markGcBaseline() {
        if (!enabled) return;
        gcMarkMillis = totalGcMillis();
    }

    /** L26: align to shared server tick id from START_SERVER_TICK (does not invent a new id). */
    public void alignServerTick(long serverTickSeq) {
        if (!enabled) return;
        perfTickSeq = serverTickSeq;
        tickKind = "server";
        beginTickLocal();
        markGcBaseline();
    }

    /** L26: Fast Drain simulated tick — separate from real server tick ids. */
    public long nextSimTickSeq() {
        if (!enabled) return simTickSeq;
        simTickSeq++;
        perfTickSeq = simTickSeq;
        tickKind = "sim";
        beginTickLocal();
        return simTickSeq;
    }

    public long nextPerfTickSeq() {
        return nextSimTickSeq();
    }

    public long perfTickSeq() {
        return perfTickSeq;
    }

    /** L27: reset per-tick sub-timer buckets. */
    public void beginTickLocal() {
        if (!enabled) return;
        tickBlockSetSumMs = 0;
        tickBlockSetMaxMs = 0;
        tickChunkWindowMs = 0;
        tickChunkRequestMs = 0;
        tickWorldReadMs = 0;
        tickResultBuildMs = 0;
        tickMutations = 0;
        tickFocusCx = Integer.MIN_VALUE;
        tickFocusCz = Integer.MIN_VALUE;
        tickMutationsBaseline = worldMutations;
    }

    private void clearTickLocal() {
        tickBlockSetSumMs = 0;
        tickBlockSetMaxMs = 0;
        tickChunkWindowMs = 0;
        tickChunkRequestMs = 0;
        tickWorldReadMs = 0;
        tickResultBuildMs = 0;
        tickMutations = 0;
        tickFocusCx = Integer.MIN_VALUE;
        tickFocusCz = Integer.MIN_VALUE;
        tickMutationsBaseline = 0;
    }

    public void recordNanos(String name, long nanos) {
        if (!enabled || nanos < 0) return;
        double ms = nanos / 1_000_000.0;
        metrics.computeIfAbsent(name, k -> new Metric()).add(ms);
        if (CHUNK_WINDOW.equals(name)) tickChunkWindowMs += ms;
        else if (CHUNK_REQUEST.equals(name) || PREPARE_CHUNK.equals(name)) tickChunkRequestMs += ms;
        else if (WORLD_READ.equals(name) || PREPARE_WORLD_READ.equals(name)) tickWorldReadMs += ms;
        else if (RESULT_BUILD.equals(name) || PREPARE_ROW_BUILD.equals(name)) tickResultBuildMs += ms;
    }

    /** L14/L27: record one setBlockState wall sample into scene + tick-local max/sum. */
    public void recordBlockSet(long nanos) {
        recordBlockSet(nanos, Integer.MIN_VALUE, Integer.MIN_VALUE);
    }

    public void recordBlockSet(long nanos, int chunkX, int chunkZ) {
        if (!enabled || nanos < 0) return;
        double ms = nanos / 1_000_000.0;
        metrics.computeIfAbsent(BLOCK_SET, k -> new Metric()).add(ms);
        if (ms > blockSetMaxMs) blockSetMaxMs = ms;
        metrics.computeIfAbsent(BLOCK_SET_MAX, k -> new Metric()).noteExtreme(ms);
        tickBlockSetSumMs += ms;
        if (ms > tickBlockSetMaxMs) {
            tickBlockSetMaxMs = ms;
            if (chunkX != Integer.MIN_VALUE) {
                tickFocusCx = chunkX;
                tickFocusCz = chunkZ;
            }
        }
    }

    /**
     * L01: when a path tick exceeds 10/50/100 ms, keep a compact diagnostic sample
     * (dev log + bounded ring for JSON export). Not shown on the user panel.
     */
    public void noteSlowTick(String path, double ms, String detail) {
        noteSlowTick(path, ms, detail, null);
    }

    /** L15/L16/L17/L25/L27: slow sample with tick-local sub-timers + GC collection delta. */
    public void noteSlowTick(String path, double ms, String detail, JsonObject context) {
        if (!enabled || ms < 10.0) return;
        String tier = ms >= 100.0 ? "100ms+" : (ms >= 50.0 ? "50ms+" : "10ms+");
        JsonObject sample = new JsonObject();
        sample.addProperty("path", path == null ? "?" : path);
        sample.addProperty("ms", round3(ms));
        sample.addProperty("duration_ms", round3(ms));
        sample.addProperty("tier", tier);
        if (detail != null && !detail.isEmpty()) sample.addProperty("detail", detail);
        sample.addProperty("wall_nanos", System.nanoTime());
        sample.addProperty("tick", perfTickSeq);
        sample.addProperty("tick_kind", tickKind);
        double gcDelta = gcCollectionDeltaMs();
        if (gcDelta >= 0) sample.addProperty("gc_collection_delta_ms", round3(gcDelta));
        sample.addProperty("block_set_sum_ms", round3(tickBlockSetSumMs));
        sample.addProperty("block_set_max_ms", round3(tickBlockSetMaxMs));
        sample.addProperty("chunk_window_ms", round3(tickChunkWindowMs));
        sample.addProperty("chunk_request_ms", round3(tickChunkRequestMs));
        sample.addProperty("world_read_ms", round3(tickWorldReadMs));
        sample.addProperty("result_build_ms", round3(tickResultBuildMs));
        long mutDelta = Math.max(tickMutations, worldMutations - tickMutationsBaseline);
        sample.addProperty("mutations", mutDelta);
        if (tickFocusCx != Integer.MIN_VALUE) {
            JsonArray chunk = new JsonArray();
            chunk.add(tickFocusCx);
            chunk.add(tickFocusCz);
            sample.add("chunk", chunk);
        }
        if (context != null) {
            for (var e : context.entrySet()) {
                if (!sample.has(e.getKey())) sample.add(e.getKey(), e.getValue());
            }
        }
        while (slowSamples.size() >= SLOW_SAMPLE_CAP) slowSamples.removeFirst();
        slowSamples.addLast(sample);
        insertSlowTop(sample.deepCopy());
        SU2MC.LOGGER.info("SU2MC slow tick {}: {} ms ({}) {}", path, round3(ms), tier,
                detail == null ? "" : detail);
    }

    public void addStateWrite(long bytes) {
        if (!enabled) return;
        stateWriteCalls++;
        stateWriteBytes += Math.max(0, bytes);
    }

    public void addOwnedCheckpointBytes(long bytes) {
        // Legacy alias: treat as write bytes for older call sites.
        addOwnedCheckpointWriteBytes(bytes);
    }

    public void addOwnedCheckpointWriteBytes(long bytes) {
        if (!enabled) return;
        long n = Math.max(0, bytes);
        ownedCheckpointWriteBytes += n;
        ownedCheckpointBytes += n;
    }

    public void addOwnedCheckpointDiskBytes(long bytes) {
        if (enabled) ownedCheckpointDiskBytes += Math.max(0, bytes);
    }

    public void addBatchWalBytes(long bytes) {
        if (enabled) batchWalBytes += Math.max(0, bytes);
    }

    public void addBatchWalCompactBytes(long bytes) {
        if (enabled) batchWalCompactBytes += Math.max(0, bytes);
    }

    public void addUndoLogBytes(long bytes) {
        if (enabled) undoLogBytes += Math.max(0, bytes);
    }

    public void addUndoNoticeBytes(long bytes) {
        if (enabled) undoNoticeBytes += Math.max(0, bytes);
    }

    public void addFullOwnedSnapshot() {
        if (enabled) fullOwnedSnapshots++;
    }

    public long totalPersistBytes() {
        return stateWriteBytes + ownedCheckpointWriteBytes + batchWalBytes
                + batchWalCompactBytes + undoLogBytes + undoNoticeBytes;
    }

    public void addPrepareWalCall() { if (enabled) prepareWalCalls++; }
    public void addResultWalCall() { if (enabled) resultWalCalls++; }
    public void addUndoForceCall() { if (enabled) undoForceCalls++; }
    /** Real FileChannel.force path counter (C10). */
    public void addBatchWalForceCall(long nanos) {
        if (!enabled) return;
        batchWalForceCalls++;
        batchWalForceMsSum += Math.max(0, nanos) / 1_000_000L;
        recordNanos("batch_wal_force_ms", nanos);
    }
    public void addPersistQueueWait(long nanos) {
        if (!enabled) return;
        persistQueueWaitCalls++;
        persistQueueWaitMsSum += Math.max(0, nanos) / 1_000_000L;
        recordNanos("persist_queue_wait_ms", nanos);
    }

    /** D12: record queue / disk / callback / e2e from Worker timing marks. */
    public void addPersistenceTiming(long queueWaitNanos, long diskNanos, long callbackNanos, long e2eNanos) {
        if (!enabled) return;
        if (queueWaitNanos >= 0) {
            persistQueueWaitCalls++;
            persistQueueWaitMsSum += queueWaitNanos / 1_000_000L;
            recordNanos("persist_queue_wait_ms", queueWaitNanos);
        }
        if (diskNanos >= 0) recordNanos("persist_disk_ms", diskNanos);
        if (callbackNanos >= 0) recordNanos("persist_callback_ms", callbackNanos);
        if (e2eNanos >= 0) recordNanos("persist_e2e_ms", e2eNanos);
    }
    /** @deprecated use {@link #addChunkWaitTick(long)} with SyncBridge tick seq. */
    @Deprecated
    public void addChunkWaitTick() {
        addChunkWaitTick(System.nanoTime());
    }

    /**
     * J07: at most one wait tick per SyncBridge.tick() sequence.
     * {@code chunk_load_latency_ms} remains first-observed loaded time (not Future completion).
     */
    public void addChunkWaitTick(long bridgeTickSeq) {
        if (!enabled) return;
        if (bridgeTickSeq == lastChunkWaitTickSeq) return;
        lastChunkWaitTickSeq = bridgeTickSeq;
        chunkWaitTicks++;
    }
    public void addChunkWaitCheck(long n) { if (enabled) chunkWaitChecks += Math.max(0, n); }
    public void addChunkTicketRequest(long n) { if (enabled) chunkTicketRequests += Math.max(0, n); }
    public void addChunkTicketRelease(long n) { if (enabled) chunkTicketReleases += Math.max(0, n); }
    public void addChunkReload(long n) { if (enabled) chunkReloadCount += Math.max(0, n); }
    public void addChunkPrefetchHit(long n) { if (enabled) chunkPrefetchHits += Math.max(0, n); }
    public void addChunkLoadLatencyMs(long ms) {
        if (!enabled) return;
        chunkLoadLatencyMsSum += Math.max(0, ms);
        chunkLoadLatencySamples++;
    }
    public void addChunkTicketHoldMs(long ms) {
        if (!enabled) return;
        chunkTicketHoldMsSum += Math.max(0, ms);
        chunkTicketHoldSamples++;
    }
    public void noteActiveTickets(long held) {
        if (!enabled) return;
        if (held > chunkActiveTicketsMax) chunkActiveTicketsMax = held;
    }
    public void addBlocksApplied(int count) {
        if (!enabled || count <= 0) return;
        blocksApplied += count;
    }

    /** Successful setBlockState mutations (not ownership-only recoveries). */
    public void addWorldMutation(int count) {
        if (!enabled || count <= 0) return;
        worldMutations += count;
        tickMutations += count;
    }

    /**
     * E29-P01: after one Real Tick applyTick + waitTick, classify idle vs productive.
     * Call once per paced real tick (not Fast Drain sim ticks).
     */
    public void noteRealTickSample() {
        if (!enabled) return;
        if (worldMutations == idleMutationBaseline) idleTicks++;
        else productiveTicks++;
        idleMutationBaseline = worldMutations;
    }

    public long idleTicks() { return idleTicks; }
    public long productiveTicks() { return productiveTicks; }

    /** Already-air ownership recoveries (crash/resume path). */
    public void addRecoveredAir(int count) {
        if (!enabled || count <= 0) return;
        recoveredAir += count;
    }

    /** L19: ownership map inserts/removes independent of world mutations. */
    public void addOwnershipChange(int count) {
        if (!enabled || count <= 0) return;
        ownershipChanges += count;
    }

    public void markAckReady() {
        if (!enabled) return;
        ackReadyNanos = System.nanoTime();
    }

    public void recordAckAccepted() {
        if (!enabled || ackReadyNanos <= 0) return;
        recordNanos(ACK_RTT, System.nanoTime() - ackReadyNanos);
        ackReadyNanos = 0;
    }

    public long stateWriteCalls() { return stateWriteCalls; }
    public long fullOwnedSnapshots() { return fullOwnedSnapshots; }
    public long chunkWaitTicks() { return chunkWaitTicks; }
    public long blocksApplied() { return blocksApplied; }
    public long worldMutations() { return worldMutations; }
    public long recoveredAir() { return recoveredAir; }
    public long ownershipChanges() { return ownershipChanges; }
    public long chunkTicketRequests() { return chunkTicketRequests; }

    public JsonObject snapshot() {
        JsonObject out = new JsonObject();
        out.addProperty("enabled", enabled);
        out.addProperty("percentile_sample_cap", SAMPLE_CAP);
        for (var entry : metrics.entrySet()) {
            out.add(entry.getKey(), entry.getValue().toJson());
        }
        if (blockSetMaxMs > 0 && !out.has(BLOCK_SET_MAX)) {
            Metric extreme = new Metric();
            extreme.noteExtreme(blockSetMaxMs);
            out.add(BLOCK_SET_MAX, extreme.toJson());
        }
        out.addProperty("state_write_bytes", stateWriteBytes);
        out.addProperty("state_write_calls", stateWriteCalls);
        out.addProperty("owned_checkpoint_bytes", ownedCheckpointBytes);
        out.addProperty("owned_checkpoint_write_bytes", ownedCheckpointWriteBytes);
        out.addProperty("owned_checkpoint_disk_bytes", ownedCheckpointDiskBytes);
        out.addProperty("batch_wal_bytes", batchWalBytes);
        out.addProperty("batch_wal_compact_bytes", batchWalCompactBytes);
        out.addProperty("undo_log_bytes", undoLogBytes);
        out.addProperty("undo_notice_bytes", undoNoticeBytes);
        out.addProperty("total_persist_bytes", totalPersistBytes());
        out.addProperty("full_owned_snapshots", fullOwnedSnapshots);
        out.addProperty("prepare_wal_calls", prepareWalCalls);
        out.addProperty("result_wal_calls", resultWalCalls);
        out.addProperty("undo_force_calls", undoForceCalls);
        out.addProperty("batch_wal_force_calls", batchWalForceCalls);
        out.addProperty("batch_wal_force_ms", batchWalForceMsSum);
        out.addProperty("persist_queue_wait_ms", persistQueueWaitMsSum);
        out.addProperty("persist_queue_wait_calls", persistQueueWaitCalls);
        out.addProperty("chunk_wait_ticks", chunkWaitTicks);
        out.addProperty("chunk_wait_checks", chunkWaitChecks);
        out.addProperty("chunk_ticket_requests", chunkTicketRequests);
        out.addProperty("chunk_ticket_releases", chunkTicketReleases);
        out.addProperty("chunk_reload_count", chunkReloadCount);
        out.addProperty("chunk_load_latency_ms", chunkLoadLatencySamples == 0 ? 0.0
                : round3((double) chunkLoadLatencyMsSum / chunkLoadLatencySamples));
        out.addProperty("chunk_ticket_hold_ms", chunkTicketHoldSamples == 0 ? 0.0
                : round3((double) chunkTicketHoldMsSum / chunkTicketHoldSamples));
        out.addProperty("chunk_prefetch_hits", chunkPrefetchHits);
        out.addProperty("chunk_active_tickets_max", chunkActiveTicketsMax);
        out.addProperty("blocks_applied", blocksApplied);
        out.addProperty("world_mutations", worldMutations);
        out.addProperty("idle_ticks", idleTicks);
        out.addProperty("productive_ticks", productiveTicks);
        out.addProperty("idle_tick_ratio",
                (idleTicks + productiveTicks) > 0
                        ? round3((double) idleTicks / (idleTicks + productiveTicks))
                        : 0.0);
        out.addProperty("recovered_air", recoveredAir);
        out.addProperty("ownership_changes", ownershipChanges);
        double wallSec = wallStartNanos > 0 ? (System.nanoTime() - wallStartNanos) / 1_000_000_000.0 : 0.0;
        out.addProperty("wall_seconds", round3(wallSec));
        out.addProperty("blocks_per_second", wallSec > 0 ? round3(blocksApplied / wallSec) : 0.0);
        out.addProperty("ops_per_s", wallSec > 0 ? round3(blocksApplied / wallSec) : 0.0);
        out.addProperty("mutations_per_s", wallSec > 0 ? round3(worldMutations / wallSec) : 0.0);
        out.addProperty("ownership_changes_per_s", wallSec > 0 ? round3(ownershipChanges / wallSec) : 0.0);
        JsonArray slow = new JsonArray();
        for (JsonObject sample : slowSamples) slow.add(sample);
        out.add("slow_ticks", slow);
        JsonArray top = new JsonArray();
        for (JsonObject sample : slowTop) top.add(sample);
        out.add("slow_ticks_top", top);
        return out;
    }

    private void insertSlowTop(JsonObject sample) {
        slowTop.add(sample);
        slowTop.sort(Comparator.comparingDouble((JsonObject o) -> o.get("ms").getAsDouble()).reversed());
        while (slowTop.size() > SLOW_TOP_CAP) slowTop.remove(slowTop.size() - 1);
    }

    /** L25: JVM GC collection-time delta since markGcBaseline (not exact STW pause). */
    private double gcCollectionDeltaMs() {
        if (gcMarkMillis < 0) return -1;
        long now = totalGcMillis();
        if (now < gcMarkMillis) return 0;
        return now - gcMarkMillis;
    }

    private static long totalGcMillis() {
        long sum = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long t = bean.getCollectionTime();
            if (t > 0) sum += t;
        }
        return sum;
    }

    private static double round3(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    private static final class Metric {
        private double sum;
        private long count;
        private double max;
        private final double[] samples = new double[SAMPLE_CAP];
        private int sampleCount;
        private int sampleIndex;

        void add(double ms) {
            sum += ms;
            count++;
            if (ms > max) max = ms;
            samples[sampleIndex] = ms;
            sampleIndex = (sampleIndex + 1) % SAMPLE_CAP;
            if (sampleCount < SAMPLE_CAP) sampleCount++;
        }

        /** Extreme-only sample (used for block_set_max_ms). */
        void noteExtreme(double ms) {
            if (count == 0 || ms > max) {
                sum = ms;
                count = 1;
                max = ms;
                samples[0] = ms;
                sampleCount = 1;
                sampleIndex = 1 % SAMPLE_CAP;
            }
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("sum", round3(sum));
            o.addProperty("count", count);
            o.addProperty("avg", count == 0 ? 0.0 : round3(sum / count));
            o.addProperty("max", round3(max));
            o.addProperty("p95", round3(percentile(0.95)));
            o.addProperty("p99", round3(percentile(0.99)));
            o.addProperty("percentile_window", sampleCount);
            return o;
        }

        private double percentile(double fraction) {
            if (sampleCount == 0) return 0.0;
            double[] copy = new double[sampleCount];
            System.arraycopy(samples, 0, copy, 0, sampleCount);
            java.util.Arrays.sort(copy);
            int index = Math.min(sampleCount - 1, Math.max(0, (int) Math.ceil(fraction * sampleCount) - 1));
            return copy[index];
        }
    }
}
