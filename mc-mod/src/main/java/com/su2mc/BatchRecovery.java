package com.su2mc;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure helpers for batch recovery ownership decisions and WAL merge.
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

    /** Outcome of merging su2mc-batch.jsonl rows into a pending snapshot. */
    public static final class WalMerge {
        public final boolean identityMismatch;
        public final String message;
        public final int appliedPrepares;
        public final int appliedResults;

        public WalMerge(boolean identityMismatch, String message, int appliedPrepares, int appliedResults) {
            this.identityMismatch = identityMismatch;
            this.message = message;
            this.appliedPrepares = appliedPrepares;
            this.appliedResults = appliedResults;
        }
    }

    private static final Set<String> RESULT_STATES = Set.of(
            "APPLIED", "COMMITTED", "SKIPPED_EXISTING");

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

    /** Terminal verification outcomes that must not block the sync loop. */
    public static boolean recoveryComplete(ClaimResult result) {
        return result == ClaimResult.VERIFIED
                || result == ClaimResult.NOT_EXECUTED
                || result == ClaimResult.AMBIGUOUS
                || result == ClaimResult.EXTERNALLY_MODIFIED;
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

    /**
     * Parse WAL text lines. Blank lines ignored; a trailing incomplete JSON line is skipped
     * (crash mid-write). Earlier corrupt lines throw.
     */
    public static List<JsonObject> parseWalLines(List<String> lines) {
        List<JsonObject> rows = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line == null || line.isBlank()) continue;
            try {
                rows.add(JsonParser.parseString(line).getAsJsonObject());
            } catch (RuntimeException e) {
                if (i == lines.size() - 1) continue; // truncated tail after crash
                throw new IllegalArgumentException("Corrupt batch WAL line " + (i + 1), e);
            }
        }
        return rows;
    }

    /**
     * Last-write-wins per (type,index). Validates batch/session identity against pending when present.
     * Mutates pending op_states / before_* in place when identity matches.
     * Incomplete execution evidence is rejected — never defaulted to APPLIED.
     */
    public static WalMerge mergeWalIntoPending(JsonObject pending, List<JsonObject> rows) {
        if (rows == null || rows.isEmpty())
            return new WalMerge(false, "empty", 0, 0);
        if (pending == null || !pending.has("op_states") || !pending.has("operations"))
            return new WalMerge(true, "WAL present without modern pending journal", 0, 0);

        String pendingBatch = pending.has("batch_id") ? pending.get("batch_id").getAsString() : null;
        String pendingSession = pending.has("session_id") ? pending.get("session_id").getAsString() : null;
        int opCount = pending.getAsJsonArray("operations").size();

        Map<String, JsonObject> latest = new LinkedHashMap<>();
        for (JsonObject row : rows) {
            if (!row.has("type") || !row.has("batch_id") || !row.has("session_id"))
                throw new IllegalArgumentException("WAL row missing required fields");
            String batchId = row.get("batch_id").getAsString();
            String sessionId = row.get("session_id").getAsString();
            if (pendingBatch != null && !pendingBatch.equals(batchId))
                return new WalMerge(true, "WAL batch_id mismatch", 0, 0);
            if (pendingSession != null && !pendingSession.equals(sessionId))
                return new WalMerge(true, "WAL session_id mismatch", 0, 0);
            String type = row.get("type").getAsString();
            // Phase 2.3b transaction markers — identity only, no op_states merge.
            if ("batch_begin".equals(type) || "batch_commit".equals(type)) continue;
            if (!row.has("index"))
                throw new IllegalArgumentException("WAL row missing index for type " + type);
            int index = row.get("index").getAsInt();
            if (index < 0 || index >= opCount)
                throw new IllegalArgumentException("WAL index out of range: " + index);
            if (!"prepare".equals(type) && !"result".equals(type))
                throw new IllegalArgumentException("Unknown WAL type: " + type);
            if ("prepare".equals(type)) {
                if (!row.has("before_air") || !row.has("before_block") || !row.has("before_owned"))
                    throw new IllegalArgumentException("prepare WAL missing before_* evidence at " + index);
            } else {
                if (!row.has("state") || !row.has("result"))
                    throw new IllegalArgumentException("result WAL missing state/result at " + index);
                String state = row.get("state").getAsString();
                if (!RESULT_STATES.contains(state))
                    throw new IllegalArgumentException("result WAL illegal state at " + index + ": " + state);
                String result = row.get("result").getAsString();
                if ("APPLIED".equals(state) || "COMMITTED".equals(state)) {
                    if (!"ok".equals(result))
                        throw new IllegalArgumentException("result WAL state/result mismatch at " + index);
                } else if ("SKIPPED_EXISTING".equals(state)) {
                    if (!("conflict".equals(result) || "skipped".equals(result)))
                        throw new IllegalArgumentException("result WAL state/result mismatch at " + index);
                }
            }
            latest.put(type + ":" + index, row);
        }

        ensureBeforeArrays(pending, opCount);
        JsonArray states = pending.getAsJsonArray("op_states");
        JsonArray beforeBlocks = pending.getAsJsonArray("before_blocks");
        JsonArray beforeOwned = pending.getAsJsonArray("before_owned");
        JsonArray beforeAir = pending.getAsJsonArray("before_air");
        int prepares = 0, results = 0;
        for (JsonObject row : latest.values()) {
            int index = row.get("index").getAsInt();
            String type = row.get("type").getAsString();
            if ("prepare".equals(type)) {
                states.set(index, new JsonPrimitive("PREPARED"));
                beforeBlocks.set(index, new JsonPrimitive(row.get("before_block").getAsString()));
                beforeOwned.set(index, new JsonPrimitive(row.get("before_owned").getAsBoolean()));
                beforeAir.set(index, new JsonPrimitive(row.get("before_air").getAsBoolean()));
                prepares++;
            } else {
                states.set(index, new JsonPrimitive(row.get("state").getAsString()));
                results++;
            }
        }
        return new WalMerge(false, "merged", prepares, results);
    }

    private static void ensureBeforeArrays(JsonObject pending, int opCount) {
        if (!pending.has("before_blocks")) {
            JsonArray a = new JsonArray();
            for (int i = 0; i < opCount; i++) a.add(JsonNull.INSTANCE);
            pending.add("before_blocks", a);
        }
        if (!pending.has("before_owned")) {
            JsonArray a = new JsonArray();
            for (int i = 0; i < opCount; i++) a.add(false);
            pending.add("before_owned", a);
        }
        if (!pending.has("before_air")) {
            JsonArray a = new JsonArray();
            for (int i = 0; i < opCount; i++) a.add(false);
            pending.add("before_air", a);
        }
    }
}
