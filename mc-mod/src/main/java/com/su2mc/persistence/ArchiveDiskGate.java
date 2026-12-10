package com.su2mc.persistence;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-archive (world save root) exclusive writer gate (Phase 2.3c.3 E03/E04 / wrap-up F02).
 * A PersistenceWorker may hold the gate; a replacement Worker cannot write until
 * the previous holder {@linkplain PersistenceWorker#isTerminated() terminates} or
 * {@link #release releases} explicitly.
 */
public final class ArchiveDiskGate {
    private static final ConcurrentHashMap<String, AtomicReference<PersistenceWorker>> HOLDERS =
            new ConcurrentHashMap<>();

    private ArchiveDiskGate() {}

    private static String key(Path stateFile) {
        Path root = stateFile.toAbsolutePath().normalize().getParent();
        return root == null ? stateFile.toAbsolutePath().normalize().toString()
                : root.toString();
    }

    /** Claim exclusive write rights for {@code worker} on the archive containing {@code stateFile}. */
    public static boolean tryAcquire(Path stateFile, PersistenceWorker worker) {
        Objects.requireNonNull(stateFile, "stateFile");
        Objects.requireNonNull(worker, "worker");
        AtomicReference<PersistenceWorker> slot =
                HOLDERS.computeIfAbsent(key(stateFile), k -> new AtomicReference<>());
        return slot.compareAndSet(null, worker) || slot.get() == worker;
    }

    /**
     * Like {@link #tryAcquire}, but may replace a previous holder that has
     * {@linkplain PersistenceWorker#isTerminated() fully terminated}. Idle or
     * shutting-down holders are <em>not</em> stealable (F02).
     */
    public static boolean tryReclaimTerminated(Path stateFile, PersistenceWorker worker) {
        Objects.requireNonNull(stateFile, "stateFile");
        Objects.requireNonNull(worker, "worker");
        AtomicReference<PersistenceWorker> slot =
                HOLDERS.computeIfAbsent(key(stateFile), k -> new AtomicReference<>());
        if (slot.compareAndSet(null, worker) || slot.get() == worker) return true;
        PersistenceWorker current = slot.get();
        if (current != null && current.isTerminated()) {
            return slot.compareAndSet(current, worker);
        }
        return false;
    }

    /** @deprecated use {@link #tryReclaimTerminated}; kept for binary callers during wrap-up. */
    @Deprecated
    public static boolean tryReclaimIdle(Path stateFile, PersistenceWorker worker) {
        return tryReclaimTerminated(stateFile, worker);
    }

    /** Release if {@code worker} currently holds the archive. */
    public static void release(Path stateFile, PersistenceWorker worker) {
        if (stateFile == null || worker == null) return;
        AtomicReference<PersistenceWorker> slot = HOLDERS.get(key(stateFile));
        if (slot != null) slot.compareAndSet(worker, null);
    }

    /** True when another non-terminated worker still owns this archive. */
    public static boolean blockedByOther(Path stateFile, PersistenceWorker self) {
        if (stateFile == null) return false;
        AtomicReference<PersistenceWorker> slot = HOLDERS.get(key(stateFile));
        if (slot == null) return false;
        PersistenceWorker holder = slot.get();
        if (holder == null || holder == self) return false;
        return !holder.isTerminated();
    }

    /** Test helper — current holder for the archive containing {@code stateFile}, or null. */
    public static PersistenceWorker holderForTest(Path stateFile) {
        if (stateFile == null) return null;
        AtomicReference<PersistenceWorker> slot = HOLDERS.get(key(stateFile));
        return slot == null ? null : slot.get();
    }

    /** Test helper — clear all gates. */
    public static void clearAllForTest() {
        HOLDERS.clear();
    }
}
