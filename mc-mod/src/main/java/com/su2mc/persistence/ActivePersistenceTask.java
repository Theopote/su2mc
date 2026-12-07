package com.su2mc.persistence;

/**
 * Server-thread handle for one in-flight persistence submission (D01).
 * Callbacks clear state only when {@link #taskId()} still matches the active handle.
 */
public record ActivePersistenceTask(
        long taskId,
        PersistenceContext context,
        long walEpoch
) {
    public boolean matches(ActivePersistenceTask other) {
        return other != null && taskId == other.taskId;
    }
}
