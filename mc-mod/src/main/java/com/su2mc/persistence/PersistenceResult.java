package com.su2mc.persistence;

import java.io.IOException;

/**
 * Outcome of a {@link PersistenceTask}. Carries timing and whether force ran.
 */
public final class PersistenceResult {
    private final PersistenceTask task;
    private final boolean success;
    private final IOException error;
    private final long durationNanos;
    private final boolean forceExecuted;

    private PersistenceResult(
            PersistenceTask task,
            boolean success,
            IOException error,
            long durationNanos,
            boolean forceExecuted
    ) {
        this.task = task;
        this.success = success;
        this.error = error;
        this.durationNanos = durationNanos;
        this.forceExecuted = forceExecuted;
    }

    public static PersistenceResult ok(PersistenceTask task, long durationNanos, boolean forceExecuted) {
        return new PersistenceResult(task, true, null, durationNanos, forceExecuted);
    }

    public static PersistenceResult failed(PersistenceTask task, IOException error, long durationNanos, boolean forceExecuted) {
        return new PersistenceResult(task, false, error, durationNanos, forceExecuted);
    }

    public PersistenceTask task() { return task; }
    public boolean success() { return success; }
    public IOException error() { return error; }
    public long durationNanos() { return durationNanos; }
    public boolean forceExecuted() { return forceExecuted; }
}
