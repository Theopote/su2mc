package com.su2mc.persistence;

/**
 * Inclusive LSN span for one WAL append group (Phase 2.3c wrap-up F05).
 * Durable coverage advances by {@link #lastLsn()}, never by a racing global cursor.
 */
public record WalGroupRange(long firstLsn, long lastLsn) {
    public WalGroupRange {
        if (lastLsn < firstLsn)
            throw new IllegalArgumentException("lastLsn < firstLsn");
    }

    public static WalGroupRange empty() {
        return new WalGroupRange(0, 0);
    }

    public boolean isEmpty() {
        return firstLsn <= 0 || lastLsn <= 0;
    }
}
