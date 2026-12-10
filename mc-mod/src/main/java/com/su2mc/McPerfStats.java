package com.su2mc;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Optional Minecraft-side timing histogram for Phase 2.3 baselines.
 * Disabled by default; enable via {@link #enable()} or {@code SU2MC_MC_PERF=1}.
 * P95/P99 use a bounded ring of the last {@link #SAMPLE_CAP} samples; avg/max cover all samples.
 */
public final class McPerfStats {
    private static final int SAMPLE_CAP = 1024;
    private static final int SLOW_SAMPLE_CAP = 32;

    public static final String APPLY_TICK = "apply_tick_ms";
    public static final String BRIDGE_TICK = "bridge_tick_ms";
    public static final String SERVER_MSPT = "server_mspt_ms";
    public static final String PREPARE_SCAN = "prepare_scan_ms";
    public static final String PREPARE_WAL = "prepare_wal_ms";
    public static final String BLOCK_APPLY = "block_apply_ms";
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
            || "1".equals(System.getenv("SU2MC_MC_PERF_LARGE"));
    private final Map<String, Metric> metrics = new LinkedHashMap<>();
    private final ArrayDeque<JsonObject> slowSamples = new ArrayDeque<>();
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
    private long recoveredAir;
    private long wallStartNanos;
    private long ackReadyNanos;

    public void enable() { enabled = true; }
    public void disable() { enabled = false; }
    public boolean enabled() { return enabled; }

    public void reset() {
        metrics.clear();
        slowSamples.clear();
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
        recoveredAir = 0;
        wallStartNanos = 0;
        ackReadyNanos = 0;
    }

    public void markWallStart() {
        if (!enabled) return;
        wallStartNanos = System.nanoTime();
    }

    public void recordNanos(String name, long nanos) {
        if (!enabled || nanos < 0) return;
        metrics.computeIfAbsent(name, k -> new Metric()).add(nanos / 1_000_000.0);
    }

    /**
     * L01: when a path tick exceeds 10/50/100 ms, keep a compact diagnostic sample
     * (dev log + bounded ring for JSON export). Not shown on the user panel.
     */
    public void noteSlowTick(String path, double ms, String detail) {
        if (!enabled || ms < 10.0) return;
        String tier = ms >= 100.0 ? "100ms+" : (ms >= 50.0 ? "50ms+" : "10ms+");
        JsonObject sample = new JsonObject();
        sample.addProperty("path", path == null ? "?" : path);
        sample.addProperty("ms", round3(ms));
        sample.addProperty("tier", tier);
        if (detail != null && !detail.isEmpty()) sample.addProperty("detail", detail);
        sample.addProperty("wall_nanos", System.nanoTime());
        while (slowSamples.size() >= SLOW_SAMPLE_CAP) slowSamples.removeFirst();
        slowSamples.addLast(sample);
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

    /** L03 harness: successful setBlockState mutations (not ownership-only recoveries). */
    public void addWorldMutation(int count) {
        if (!enabled || count <= 0) return;
        worldMutations += count;
    }

    /** Already-air ownership recoveries (crash/resume path). */
    public void addRecoveredAir(int count) {
        if (!enabled || count <= 0) return;
        recoveredAir += count;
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

    public JsonObject snapshot() {
        JsonObject out = new JsonObject();
        out.addProperty("enabled", enabled);
        out.addProperty("percentile_sample_cap", SAMPLE_CAP);
        for (var entry : metrics.entrySet()) {
            out.add(entry.getKey(), entry.getValue().toJson());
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
        out.addProperty("recovered_air", recoveredAir);
        double wallSec = wallStartNanos > 0 ? (System.nanoTime() - wallStartNanos) / 1_000_000_000.0 : 0.0;
        out.addProperty("wall_seconds", round3(wallSec));
        out.addProperty("blocks_per_second", wallSec > 0 ? round3(blocksApplied / wallSec) : 0.0);
        JsonArray slow = new JsonArray();
        for (JsonObject sample : slowSamples) slow.add(sample);
        out.add("slow_ticks", slow);
        return out;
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
