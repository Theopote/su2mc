package com.su2mc.persistence;

/**
 * Distinguishes append vs force failure for durable WAL groups (Phase 2.3c.3 E01).
 * Callers must retry accordingly — never treat a failed append as {@link #APPENDED_NOT_DURABLE}.
 */
public enum WalWriteOutcome {
    /** Bytes never landed (or were rolled back). Retry full append+force. */
    NOT_APPENDED,
    /** Append succeeded; force/fsync failed. Retry force only. */
    APPENDED_NOT_DURABLE,
    /** Append + force completed. */
    DURABLE,
    /** Partial write could not be truncated — fail closed. */
    TRUNCATION_FAILED;

    /**
     * Classify a chained append→force {@link PersistenceResult}.
     * When append fails the chain short-circuits with an APPEND_BYTES task result.
     * When force fails the result's task kind is FORCE (append already OK).
     */
    public static WalWriteOutcome fromChain(Throwable error, PersistenceResult result, boolean appendBlocked) {
        if (appendBlocked) return TRUNCATION_FAILED;
        if (error != null) {
            // Unexpected completion exception before a typed result — treat as not appended.
            return NOT_APPENDED;
        }
        if (result == null) return NOT_APPENDED;
        if (result.success()) return DURABLE;
        PersistenceTask task = result.task();
        if (task != null && task.kind() == PersistenceTask.Kind.FORCE) {
            return APPENDED_NOT_DURABLE;
        }
        return NOT_APPENDED;
    }
}
