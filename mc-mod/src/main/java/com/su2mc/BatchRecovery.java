package com.su2mc;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Pure helpers for batch recovery ownership decisions.
 * Prefer missing ownership over claiming player-built blocks.
 */
public final class BatchRecovery {
    public enum ClaimResult {
        VERIFIED,
        NOT_EXECUTED,
        UNLOADED,
        AMBIGUOUS,
        EXTERNALLY_MODIFIED
    }

    private BatchRecovery() {}

    public static ClaimResult classifySet(String opState, boolean chunkLoaded, boolean beforeAir, boolean currentMatchesTarget) {
        if (!chunkLoaded) {
            if ("APPLIED".equals(opState) || "COMMITTED".equals(opState) || "PREPARED".equals(opState) || "WAITING_CHUNK".equals(opState))
                return ClaimResult.UNLOADED;
            return ClaimResult.NOT_EXECUTED;
        }
        if ("WAITING_CHUNK".equals(opState) || "SKIPPED_EXISTING".equals(opState))
            return ClaimResult.NOT_EXECUTED;
        if ("PREPARED".equals(opState)) {
            if (!beforeAir) return ClaimResult.AMBIGUOUS;
            return currentMatchesTarget ? ClaimResult.AMBIGUOUS : ClaimResult.NOT_EXECUTED;
        }
        if ("APPLIED".equals(opState) || "COMMITTED".equals(opState)) {
            if (currentMatchesTarget) return ClaimResult.VERIFIED;
            return ClaimResult.EXTERNALLY_MODIFIED;
        }
        return ClaimResult.AMBIGUOUS;
    }

    /** Claim only when execution evidence is reliable. */
    public static boolean mayClaim(ClaimResult result) {
        return result == ClaimResult.VERIFIED;
    }

    public static boolean recoveryComplete(ClaimResult result) {
        return result == ClaimResult.VERIFIED
                || result == ClaimResult.NOT_EXECUTED
                || result == ClaimResult.AMBIGUOUS;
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
