package com.su2mc.persistence;

import java.io.IOException;

/**
 * Outcome of a {@link PersistenceTask}. Carries timing and whether force ran.
 * Timing marks (D12): T0 submit, T1 start, T2 disk done, T3 callback fill.
 */
public final class PersistenceResult {
    private final PersistenceTask task;
    private final boolean success;
    private final IOException error;
    private final long durationNanos;
    private final boolean forceExecuted;
    private final long t0Nanos;
    private final long t1Nanos;
    private final long t2Nanos;
    private final long t3Nanos;

    private PersistenceResult(
            PersistenceTask task,
            boolean success,
            IOException error,
            long durationNanos,
            boolean forceExecuted,
            long t0Nanos,
            long t1Nanos,
            long t2Nanos,
            long t3Nanos
    ) {
        this.task = task;
        this.success = success;
        this.error = error;
        this.durationNanos = durationNanos;
        this.forceExecuted = forceExecuted;
        this.t0Nanos = t0Nanos;
        this.t1Nanos = t1Nanos;
        this.t2Nanos = t2Nanos;
        this.t3Nanos = t3Nanos;
    }

    public static PersistenceResult ok(PersistenceTask task, long durationNanos, boolean forceExecuted) {
        return new PersistenceResult(task, true, null, durationNanos, forceExecuted, 0, 0, 0, 0);
    }

    public static PersistenceResult failed(PersistenceTask task, IOException error, long durationNanos, boolean forceExecuted) {
        return new PersistenceResult(task, false, error, durationNanos, forceExecuted, 0, 0, 0, 0);
    }

    public PersistenceResult withTiming(long t0, long t1, long t2, long t3) {
        return new PersistenceResult(task, success, error, durationNanos, forceExecuted, t0, t1, t2, t3);
    }

    public PersistenceTask task() { return task; }
    public boolean success() { return success; }
    public IOException error() { return error; }
    public long durationNanos() { return durationNanos; }
    public boolean forceExecuted() { return forceExecuted; }
    public long t0Nanos() { return t0Nanos; }
    public long t1Nanos() { return t1Nanos; }
    public long t2Nanos() { return t2Nanos; }
    public long t3Nanos() { return t3Nanos; }
    /** Queue wait: T1 − T0 */
    public long queueWaitNanos() { return t1Nanos > t0Nanos ? t1Nanos - t0Nanos : 0; }
    /** Disk execution: T2 − T1 */
    public long diskNanos() { return t2Nanos > t1Nanos ? t2Nanos - t1Nanos : durationNanos; }
}
