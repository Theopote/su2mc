package com.su2mc.persistence;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Test-only fault injection for persistence I/O (C09).
 * Counts down remaining failures for force/write operations.
 */
public final class PersistenceIoFault {
    private static final AtomicInteger remainingForceFailures = new AtomicInteger(0);
    private static final AtomicInteger remainingWriteFailures = new AtomicInteger(0);

    private PersistenceIoFault() {}

    /** Next {@code count} force operations throw. */
    public static void failNextForces(int count) {
        remainingForceFailures.set(Math.max(0, count));
    }

    /** Next {@code count} write/append/atomic operations throw. */
    public static void failNextWrites(int count) {
        remainingWriteFailures.set(Math.max(0, count));
    }

    public static void clear() {
        remainingForceFailures.set(0);
        remainingWriteFailures.set(0);
    }

    public static void maybeFailForce(String detail) throws IOException {
        if (remainingForceFailures.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
            throw new IOException("PersistenceIoFault force: " + (detail == null ? "injected" : detail));
        }
    }

    public static void maybeFailWrite(String detail) throws IOException {
        if (remainingWriteFailures.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
            throw new IOException("PersistenceIoFault write: " + (detail == null ? "injected" : detail));
        }
    }
}
