package com.su2mc.persistence;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Test-only fault injection for persistence I/O (C09 / U41).
 * Counts down remaining failures and optional delays for force/write operations.
 */
public final class PersistenceIoFault {
    private static final AtomicInteger remainingForceFailures = new AtomicInteger(0);
    private static final AtomicInteger remainingWriteFailures = new AtomicInteger(0);
    private static final AtomicInteger remainingForceDelays = new AtomicInteger(0);
    private static final AtomicInteger remainingWriteDelays = new AtomicInteger(0);
    private static final AtomicLong delayMillis = new AtomicLong(0L);

    private PersistenceIoFault() {}

    /** Next {@code count} force operations throw. */
    public static void failNextForces(int count) {
        remainingForceFailures.set(Math.max(0, count));
    }

    /** Next {@code count} write/append/atomic operations throw. */
    public static void failNextWrites(int count) {
        remainingWriteFailures.set(Math.max(0, count));
    }

    /** Next {@code count} force ops sleep {@code millis} before continuing (U41 slow-disk). */
    public static void delayNextForces(int count, long millis) {
        remainingForceDelays.set(Math.max(0, count));
        delayMillis.set(Math.max(0L, millis));
    }

    /** Next {@code count} write/append ops sleep {@code millis} before continuing (U41). */
    public static void delayNextWrites(int count, long millis) {
        remainingWriteDelays.set(Math.max(0, count));
        delayMillis.set(Math.max(0L, millis));
    }

    public static void clear() {
        remainingForceFailures.set(0);
        remainingWriteFailures.set(0);
        remainingForceDelays.set(0);
        remainingWriteDelays.set(0);
        delayMillis.set(0L);
    }

    public static void maybeFailForce(String detail) throws IOException {
        maybeDelay(remainingForceDelays);
        if (remainingForceFailures.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
            throw new IOException("PersistenceIoFault force: " + (detail == null ? "injected" : detail));
        }
    }

    public static void maybeFailWrite(String detail) throws IOException {
        maybeDelay(remainingWriteDelays);
        if (remainingWriteFailures.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
            throw new IOException("PersistenceIoFault write: " + (detail == null ? "injected" : detail));
        }
    }

    private static void maybeDelay(AtomicInteger remaining) {
        if (remaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) <= 0) return;
        long ms = delayMillis.get();
        if (ms <= 0L) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
