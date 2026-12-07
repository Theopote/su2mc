package com.su2mc;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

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

    /** One batch_id transaction span inside a multi-batch WAL. */
    public static final class WalGroup {
        public final String batchId;
        public final String sessionId;
        public final boolean committed;
        public final List<JsonObject> rows;

        public WalGroup(String batchId, String sessionId, boolean committed, List<JsonObject> rows) {
            this.batchId = batchId;
            this.sessionId = sessionId;
            this.committed = committed;
            this.rows = List.copyOf(rows);
        }
    }

    /**
     * Multi-batch WAL parse result. Non-null {@link #error} means structure is unsafe —
     * caller must quarantine / pause without mutating owned.
     */
    public static final class WalGrouping {
        public final List<WalGroup> committed;
        public final WalGroup open;
        public final String error;

        public WalGrouping(List<WalGroup> committed, WalGroup open, String error) {
            this.committed = List.copyOf(committed);
            this.open = open;
            this.error = error;
        }

        public boolean ok() {
            return error == null;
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
     * Group WAL rows into committed transactions plus at most one trailing open group.
     * Non-final incomplete groups or illegal marker order yield {@link WalGrouping#error}.
     */
    public static WalGrouping groupWalTransactions(List<JsonObject> rows) {
        if (rows == null || rows.isEmpty())
            return new WalGrouping(List.of(), null, null);

        List<WalGroup> committed = new ArrayList<>();
        String batchId = null;
        String sessionId = null;
        boolean sawBegin = false;
        boolean sawCommit = false;
        List<JsonObject> current = new ArrayList<>();

        for (JsonObject row : rows) {
            if (!row.has("type") || !row.has("batch_id") || !row.has("session_id"))
                return new WalGrouping(List.of(), null, "WAL row missing required fields");
            String type = row.get("type").getAsString();
            String rowBatch = row.get("batch_id").getAsString();
            String rowSession = row.get("session_id").getAsString();

            if ("batch_begin".equals(type)) {
                if (!current.isEmpty()) {
                    if (!sawCommit)
                        return new WalGrouping(List.of(), null, "WAL begin while prior batch incomplete");
                    committed.add(new WalGroup(batchId, sessionId, true, current));
                    current = new ArrayList<>();
                }
                batchId = rowBatch;
                sessionId = rowSession;
                sawBegin = true;
                sawCommit = false;
                current.add(row);
                continue;
            }

            if (batchId == null) {
                // Legacy / marker-less prefix: start an implicit group.
                batchId = rowBatch;
                sessionId = rowSession;
                sawBegin = false;
                sawCommit = false;
            } else if (!batchId.equals(rowBatch) || !sessionId.equals(rowSession)) {
                if (!sawCommit)
                    return new WalGrouping(List.of(), null, "WAL batch identity changed before commit");
                committed.add(new WalGroup(batchId, sessionId, true, current));
                current = new ArrayList<>();
                batchId = rowBatch;
                sessionId = rowSession;
                sawBegin = false;
                sawCommit = false;
            }

            if ("batch_commit".equals(type)) {
                if (sawCommit)
                    return new WalGrouping(List.of(), null, "WAL duplicate batch_commit");
                current.add(row);
                sawCommit = true;
                committed.add(new WalGroup(batchId, sessionId, true, current));
                current = new ArrayList<>();
                batchId = null;
                sessionId = null;
                sawBegin = false;
                sawCommit = false;
                continue;
            }

            if (!"prepare".equals(type) && !"result".equals(type))
                return new WalGrouping(List.of(), null, "Unknown WAL type: " + type);
            current.add(row);
        }

        WalGroup open = null;
        if (!current.isEmpty()) {
            if (sawCommit)
                return new WalGrouping(List.of(), null, "WAL rows after commit without new begin");
            open = new WalGroup(batchId, sessionId, false, current);
            // Open groups without begin are allowed only as sole content (legacy single-batch WAL).
            if (!sawBegin && !committed.isEmpty())
                return new WalGrouping(List.of(), null, "Open WAL group missing batch_begin");
        }
        return new WalGrouping(committed, open, null);
    }

    /** Rows for a specific pending batch_id/session_id, or empty if none. */
    public static List<JsonObject> rowsForPending(WalGrouping grouping, JsonObject pending) {
        if (grouping == null || pending == null || !pending.has("batch_id") || !pending.has("session_id"))
            return List.of();
        String batchId = pending.get("batch_id").getAsString();
        String sessionId = pending.get("session_id").getAsString();
        if (grouping.open != null
                && batchId.equals(grouping.open.batchId)
                && sessionId.equals(grouping.open.sessionId))
            return grouping.open.rows;
        for (WalGroup group : grouping.committed) {
            if (batchId.equals(group.batchId) && sessionId.equals(group.sessionId))
                return group.rows;
        }
        return List.of();
    }

    /**
     * Collect ownership SET/REMOVE evidence from result rows with {@code lsn > checkpointLsn}.
     * Rows without {@code lsn} are treated as unreclaimed history (always included) for upgrade safety.
     * Does not mutate {@code target} until the caller decides to commit.
     */
    public static void collectOwnedDeltas(
            List<JsonObject> rows,
            long checkpointLsn,
            Predicate<String> allowBlock,
            Map<BlockPos, String> sets,
            List<BlockPos> removes) {
        if (rows == null || rows.isEmpty()) return;
        for (JsonObject row : rows) {
            if (!"result".equals(row.has("type") ? row.get("type").getAsString() : "")) continue;
            if (!row.has("pos")) continue;
            if (row.has("lsn") && row.get("lsn").getAsLong() <= checkpointLsn) continue;
            BlockPos p = new BlockPos(
                    row.getAsJsonArray("pos").get(0).getAsInt(),
                    row.getAsJsonArray("pos").get(1).getAsInt(),
                    row.getAsJsonArray("pos").get(2).getAsInt());
            if (row.has("owned_remove") && row.get("owned_remove").getAsBoolean()) {
                sets.remove(p);
                removes.add(p);
            } else if (row.has("owned_set")) {
                String id = row.get("owned_set").getAsString();
                if (allowBlock.test(id)) {
                    removes.remove(p);
                    sets.put(p, id);
                }
            }
        }
    }

    public static long maxLsn(List<JsonObject> rows) {
        long max = 0;
        if (rows == null) return max;
        for (JsonObject row : rows) {
            if (row.has("lsn")) max = Math.max(max, row.get("lsn").getAsLong());
        }
        return max;
    }

    /**
     * Last-write-wins per (type,index). Validates batch/session identity against pending when present.
     * Mutates pending op_states / before_* in place when identity matches.
     * Incomplete execution evidence is rejected — never defaulted to APPLIED.
     * Applies all prepares before results so durable apply evidence wins over later prepare noise.
     */
    public static WalMerge mergeWalIntoPending(JsonObject pending, List<JsonObject> rows) {
        if (rows == null || rows.isEmpty())
            return new WalMerge(false, "empty", 0, 0);
        if (pending == null || !pending.has("op_states") || !pending.has("operations"))
            return new WalMerge(true, "WAL present without modern pending journal", 0, 0);

        String pendingBatch = pending.has("batch_id") ? pending.get("batch_id").getAsString() : null;
        String pendingSession = pending.has("session_id") ? pending.get("session_id").getAsString() : null;
        int opCount = pending.getAsJsonArray("operations").size();

        Map<String, JsonObject> prepares = new LinkedHashMap<>();
        Map<String, JsonObject> results = new LinkedHashMap<>();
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
                prepares.put(Integer.toString(index), row);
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
                results.put(Integer.toString(index), row);
            }
        }

        ensureBeforeArrays(pending, opCount);
        JsonArray states = pending.getAsJsonArray("op_states");
        JsonArray beforeBlocks = pending.getAsJsonArray("before_blocks");
        JsonArray beforeOwned = pending.getAsJsonArray("before_owned");
        JsonArray beforeAir = pending.getAsJsonArray("before_air");
        int prepareCount = 0, resultCount = 0;
        for (JsonObject row : prepares.values()) {
            int index = row.get("index").getAsInt();
            states.set(index, new JsonPrimitive("PREPARED"));
            beforeBlocks.set(index, new JsonPrimitive(row.get("before_block").getAsString()));
            beforeOwned.set(index, new JsonPrimitive(row.get("before_owned").getAsBoolean()));
            beforeAir.set(index, new JsonPrimitive(row.get("before_air").getAsBoolean()));
            prepareCount++;
        }
        for (JsonObject row : results.values()) {
            int index = row.get("index").getAsInt();
            states.set(index, new JsonPrimitive(row.get("state").getAsString()));
            resultCount++;
        }
        return new WalMerge(false, "merged", prepareCount, resultCount);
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
