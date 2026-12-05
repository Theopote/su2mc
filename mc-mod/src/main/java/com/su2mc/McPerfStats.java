package com.su2mc;

import com.google.gson.JsonObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Optional Minecraft-side timing histogram for Phase 2.3a baselines.
 * Disabled by default; enable via {@link #enable()} or {@code SU2MC_MC_PERF=1}.
 */
public final class McPerfStats {
    private static final int SAMPLE_CAP = 1024;

    public static final String APPLY_TICK = "apply_tick_ms";
    public static final String PREPARE_SCAN = "prepare_scan_ms";
    public static final String PREPARE_WAL = "prepare_wal_ms";
    public static final String BLOCK_APPLY = "block_apply_ms";
    public static final String RESULT_WAL = "result_wal_ms";
    public static final String UNDO_LOG = "undo_log_ms";
    public static final String OWNED_SORT = "owned_sort_ms";
    public static final String OWNED_ENCODE = "owned_encode_ms";
    public static final String STATE_WRITE = "state_write_ms";
    public static final String ACK_RTT = "ack_rtt_ms";

    private boolean enabled = "1".equals(System.getenv("SU2MC_MC_PERF"))
            || "1".equals(System.getenv("SU2MC_MC_PERF_LARGE"));
    private final Map<String, Metric> metrics = new LinkedHashMap<>();
    private long stateWriteBytes;
    private long stateWriteCalls;
    private long prepareWalCalls;
    private long resultWalCalls;
    private long undoForceCalls;
    private long chunkWaitTicks;
    private long blocksApplied;
    private long wallStartNanos;
    private long ackReadyNanos;

    public void enable() { enabled = true; }
    public void disable() { enabled = false; }
    public boolean enabled() { return enabled; }

    public void reset() {
        metrics.clear();
        stateWriteBytes = 0;
        stateWriteCalls = 0;
        prepareWalCalls = 0;
        resultWalCalls = 0;
        undoForceCalls = 0;
        chunkWaitTicks = 0;
        blocksApplied = 0;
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

    public void addStateWrite(long bytes) {
        if (!enabled) return;
        stateWriteCalls++;
        stateWriteBytes += Math.max(0, bytes);
    }

    public void addPrepareWalCall() { if (enabled) prepareWalCalls++; }
    public void addResultWalCall() { if (enabled) resultWalCalls++; }
    public void addUndoForceCall() { if (enabled) undoForceCalls++; }
    public void addChunkWaitTick() { if (enabled) chunkWaitTicks++; }
    public void addBlocksApplied(int count) {
        if (!enabled || count <= 0) return;
        blocksApplied += count;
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
    public long chunkWaitTicks() { return chunkWaitTicks; }
    public long blocksApplied() { return blocksApplied; }

    public JsonObject snapshot() {
        JsonObject out = new JsonObject();
        out.addProperty("enabled", enabled);
        for (var entry : metrics.entrySet()) {
            out.add(entry.getKey(), entry.getValue().toJson());
        }
        out.addProperty("state_write_bytes", stateWriteBytes);
        out.addProperty("state_write_calls", stateWriteCalls);
        out.addProperty("prepare_wal_calls", prepareWalCalls);
        out.addProperty("result_wal_calls", resultWalCalls);
        out.addProperty("undo_force_calls", undoForceCalls);
        out.addProperty("chunk_wait_ticks", chunkWaitTicks);
        out.addProperty("blocks_applied", blocksApplied);
        double wallSec = wallStartNanos > 0 ? (System.nanoTime() - wallStartNanos) / 1_000_000_000.0 : 0.0;
        out.addProperty("wall_seconds", round3(wallSec));
        out.addProperty("blocks_per_second", wallSec > 0 ? round3(blocksApplied / wallSec) : 0.0);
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
