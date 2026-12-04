package com.su2mc;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Pure helpers for batch recovery ownership decisions.
 * Prefer missing ownership over claiming player-built blocks.
 */
public final class BatchRecovery {
    private BatchRecovery() {}

    public static boolean mayClaimSet(String opState, boolean beforeAir, boolean currentMatchesTarget) {
        if (!currentMatchesTarget) return false;
        if ("APPLIED".equals(opState) || "COMMITTED".equals(opState)) return true;
        return "PREPARED".equals(opState) && beforeAir;
    }

    public static boolean mayClaimLegacyEligible(boolean wasEligible, boolean currentMatchesTarget) {
        return wasEligible && currentMatchesTarget;
    }

    public static boolean legacyEligibleFalseNeverClaims(JsonObject pending, int index) {
        if (!pending.has("eligible")) return true;
        JsonArray checks = pending.getAsJsonArray("eligible");
        JsonElement entry = checks.get(index);
        return !entry.getAsBoolean();
    }
}
