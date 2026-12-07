package com.su2mc.persistence;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-archive (world save root) exclusive writer gate (Phase 2.3c.3 E03/E04).
 * A PersistenceWorker may hold the gate; a replacement Worker cannot write until
 * the previous holder releases after shutdown.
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
     * Like {@link #tryAcquire}, but may replace a previous holder that is already
     * {@linkplain PersistenceWorker#isShutdown() shut down} or
     * {@linkplain PersistenceWorker#isIdle() idle}. Used by {@code prepareWorld} so
     * abandoned bridges (tests / reconnect without {@code stop}) do not permanently
     * seal the archive; a busy prior worker still blocks (E03/E04).
     */
    public static boolean tryReclaimIdle(Path stateFile, PersistenceWorker worker) {
        Objects.requireNonNull(stateFile, "stateFile");
        Objects.requireNonNull(worker, "worker");
        AtomicReference<PersistenceWorker> slot =
                HOLDERS.computeIfAbsent(key(stateFile), k -> new AtomicReference<>());
        if (slot.compareAndSet(null, worker) || slot.get() == worker) return true;
        PersistenceWorker current = slot.get();
        if (current != null && (current.isShutdown() || current.isIdle())) {
            return slot.compareAndSet(current, worker);
        }
        return false;
    }

    /** Release if {@code worker} currently holds the archive. */
    public static void release(Path stateFile, PersistenceWorker worker) {
        if (stateFile == null || worker == null) return;
        AtomicReference<PersistenceWorker> slot = HOLDERS.get(key(stateFile));
        if (slot != null) slot.compareAndSet(worker, null);
    }

    /** True when another non-idle worker still owns this archive. */
    public static boolean blockedByOther(Path stateFile, PersistenceWorker self) {
        if (stateFile == null) return false;
        AtomicReference<PersistenceWorker> slot = HOLDERS.get(key(stateFile));
        if (slot == null) return false;
        PersistenceWorker holder = slot.get();
        if (holder == null || holder == self) return false;
        return !holder.isShutdown() && !holder.isIdle();
    }

    /** Test helper — clear all gates. */
    public static void clearAllForTest() {
        HOLDERS.clear();
    }
}
