package com.su2mc;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import net.minecraft.util.math.BlockPos;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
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
        /** Standalone ownership deltas (e.g. undo) outside batch transactions. */
        public final List<JsonObject> ownershipDeltas;
        public final String error;

        public WalGrouping(List<WalGroup> committed, WalGroup open, String error) {
            this(committed, open, List.of(), error);
        }

        public WalGrouping(List<WalGroup> committed, WalGroup open, List<JsonObject> ownershipDeltas, String error) {
            this.committed = List.copyOf(committed);
            this.open = open;
            this.ownershipDeltas = List.copyOf(ownershipDeltas == null ? List.of() : ownershipDeltas);
            this.error = error;
        }

        public boolean ok() {
            return error == null;
        }
    }

    private static final Set<String> RESULT_STATES = Set.of(
            "APPLIED", "COMMITTED", "SKIPPED_EXISTING");
    private static final Set<String> TERMINAL_MARKERS = Set.of("batch_commit", "batch_recovered");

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
     * (crash mid-write). Earlier corrupt lines throw unless covered by {@code afterLsn} (J-04).
     */
    public static List<JsonObject> parseWalLines(List<String> lines) {
        return parseWalLines(lines, 0L);
    }

    /**
     * @param afterLsn checkpoint floor — unparsable mid-file lines whose peekable {@code lsn}
     *                 is {@code <= afterLsn} are skipped (same policy as Core C-02 residual).
     */
    public static List<JsonObject> parseWalLines(List<String> lines, long afterLsn) {
        List<JsonObject> rows = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line == null || line.isBlank()) continue;
            try {
                JsonObject row = JsonParser.parseString(line).getAsJsonObject();
                if (row.has("lsn") && row.get("lsn").getAsLong() <= afterLsn) continue;
                rows.add(row);
            } catch (RuntimeException e) {
                if (i == lines.size() - 1) continue; // truncated tail after crash
                Long peeked = peekLsn(line);
                if (peeked != null && peeked <= afterLsn) continue; // J-04: covered by checkpoint
                throw new IllegalArgumentException("Corrupt batch WAL line " + (i + 1), e);
            }
        }
        return rows;
    }

    /**
     * Streaming equivalent of {@link #parseWalLines(List, long)}: reads one line at a time
     * with 1-line lookahead so large WAL files are never loaded wholesale into heap memory.
     */
    public static List<JsonObject> parseWalReader(BufferedReader reader, long afterLsn) throws IOException {
        List<JsonObject> rows = new ArrayList<>();
        String current = reader.readLine();
        int lineNumber = 0;
        while (current != null) {
            lineNumber++;
            String next = reader.readLine();
            if (!current.isBlank()) {
                try {
                    JsonObject row = JsonParser.parseString(current).getAsJsonObject();
                    if (!row.has("lsn") || row.get("lsn").getAsLong() > afterLsn) {
                        rows.add(row);
                    }
                } catch (RuntimeException e) {
                    if (next != null) {
                        Long peeked = peekLsn(current);
                        if (peeked == null || peeked > afterLsn) {
                            throw new IllegalArgumentException("Corrupt batch WAL line " + lineNumber, e);
                        }
                    }
                }
            }
            current = next;
        }
        return rows;
    }

    private static final java.util.regex.Pattern LSN_PATTERN =
            java.util.regex.Pattern.compile("\"lsn\"\\s*:\\s*(\\d+)");

    /** Best-effort LSN extract from a corrupt JSON line ({@code "lsn": N}). */
    static Long peekLsn(String line) {
        if (line == null) return null;
        java.util.regex.Matcher matcher = LSN_PATTERN.matcher(line);
        if (!matcher.find()) return null;
        try { return Long.parseLong(matcher.group(1)); }
        catch (NumberFormatException e) { return null; }
    }

    /**
     * Group WAL rows into committed transactions plus at most one trailing open group.
     * Non-final incomplete groups or illegal marker order yield {@link WalGrouping#error}.
     */
    public static WalGrouping groupWalTransactions(List<JsonObject> rows) {
        if (rows == null || rows.isEmpty())
            return new WalGrouping(List.of(), null, null);

        List<WalGroup> committed = new ArrayList<>();
        List<JsonObject> ownershipDeltas = new ArrayList<>();
        String batchId = null;
        String sessionId = null;
        boolean sawBegin = false;
        boolean sawCommit = false;
        List<JsonObject> current = new ArrayList<>();

        for (JsonObject row : rows) {
            if (!row.has("type"))
                return new WalGrouping(List.of(), null, "WAL row missing required fields");
            String type = row.get("type").getAsString();
            // Undo / standalone ownership events sit outside batch transaction structure.
            // U01: undo_begin/prepare/result/commit have undo_id, not batch_id — never fail grouping.
            if ("owned_delta".equals(type)
                    || "undo_begin".equals(type)
                    || "undo_prepare".equals(type)
                    || "undo_result".equals(type)
                    || "undo_commit".equals(type)) {
                ownershipDeltas.add(row);
                continue;
            }
            if (!row.has("batch_id") || !row.has("session_id"))
                return new WalGrouping(List.of(), null, "WAL row missing required fields");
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

            if (TERMINAL_MARKERS.contains(type)) {
                if (sawCommit)
                    return new WalGrouping(List.of(), null, ownershipDeltas, "WAL duplicate terminal marker");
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
                return new WalGrouping(List.of(), null, ownershipDeltas, "Unknown WAL type: " + type);
            current.add(row);
        }

        WalGroup open = null;
        if (!current.isEmpty()) {
            if (sawCommit)
                return new WalGrouping(List.of(), null, ownershipDeltas, "WAL rows after commit without new begin");
            open = new WalGroup(batchId, sessionId, false, current);
            // Open groups without begin are allowed only as sole content (legacy single-batch WAL).
            if (!sawBegin && !committed.isEmpty())
                return new WalGrouping(List.of(), null, ownershipDeltas, "Open WAL group missing batch_begin");
        }
        return new WalGrouping(committed, open, ownershipDeltas, null);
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
     * Collect ownership SET/REMOVE evidence from {@code result} / {@code owned_delta} rows with
     * {@code lsn > checkpointLsn}. Rows without {@code lsn} are treated as unreclaimed history
     * (always included) for upgrade safety. Does not mutate caller-owned maps until apply.
     * <p>
     * Callers that need correct cross-type ordering (batch result vs undo {@code owned_delta})
     * must pass the <em>original WAL row list</em> — never ownershipDeltas then committed groups.
     */
    public static void collectOwnedDeltas(
            List<JsonObject> rows,
            long checkpointLsn,
            Predicate<String> allowBlock,
            Map<BlockPos, String> sets,
            List<BlockPos> removes) {
        collectOwnedDeltasInWalOrder(rows, checkpointLsn, allowBlock, sets, removes);
    }

    /**
     * Single-pass ownership replay in original WAL order (T01). Same semantics as
     * {@link #collectOwnedDeltas}; named explicitly so callers do not reintroduce type-ordered replay.
     */
    public static void collectOwnedDeltasInWalOrder(
            List<JsonObject> rows,
            long checkpointLsn,
            Predicate<String> allowBlock,
            Map<BlockPos, String> sets,
            List<BlockPos> removes) {
        if (rows == null || rows.isEmpty()) return;
        for (JsonObject row : rows) {
            String type = row.has("type") ? row.get("type").getAsString() : "";
            // U13/L06: durable undo_result is authoritative for ownership remove
            // (idempotent with legacy owned_delta; new undos omit owned_delta).
            if ("undo_result".equals(type)) {
                if (!row.has("pos") || !row.get("pos").isJsonArray()) continue;
                if (row.has("lsn") && row.get("lsn").getAsLong() <= checkpointLsn) continue;
                String state = row.has("state") ? row.get("state").getAsString() : "";
                boolean ownedRemove = row.has("owned_remove") && row.get("owned_remove").getAsBoolean();
                if (!"REMOVED".equals(state) && !ownedRemove) continue;
                BlockPos undoPos = new BlockPos(
                        row.getAsJsonArray("pos").get(0).getAsInt(),
                        row.getAsJsonArray("pos").get(1).getAsInt(),
                        row.getAsJsonArray("pos").get(2).getAsInt());
                sets.remove(undoPos);
                removes.add(undoPos);
                continue;
            }
            if (!"result".equals(type) && !"owned_delta".equals(type)) continue;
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

    /**
     * Stable LSN order for compact rewrite (T02). Missing LSN sorts last; equal LSN keeps
     * input relative order via {@code index}.
     */
    public static List<JsonObject> sortRowsByLsnStable(List<JsonObject> rows) {
        if (rows == null || rows.isEmpty()) return List.of();
        List<IndexedRow> indexed = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) indexed.add(new IndexedRow(i, rows.get(i)));
        indexed.sort((a, b) -> {
            long la = a.row.has("lsn") ? a.row.get("lsn").getAsLong() : Long.MAX_VALUE;
            long lb = b.row.has("lsn") ? b.row.get("lsn").getAsLong() : Long.MAX_VALUE;
            int cmp = Long.compare(la, lb);
            return cmp != 0 ? cmp : Integer.compare(a.index, b.index);
        });
        List<JsonObject> out = new ArrayList<>(indexed.size());
        for (IndexedRow item : indexed) out.add(item.row);
        return out;
    }

    private static final class IndexedRow {
        final int index;
        final JsonObject row;
        IndexedRow(int index, JsonObject row) { this.index = index; this.row = row; }
    }

    /**
     * Terminal marker type for a pending identity in a grouping, or null if open/absent.
     * Used by sealRecoveredBatch idempotency (T03).
     */
    public static String terminalTypeForPending(WalGrouping grouping, JsonObject pending) {
        if (grouping == null || pending == null || !pending.has("batch_id") || !pending.has("session_id"))
            return null;
        String batchId = pending.get("batch_id").getAsString();
        String sessionId = pending.get("session_id").getAsString();
        if (grouping.open != null
                && batchId.equals(grouping.open.batchId)
                && sessionId.equals(grouping.open.sessionId))
            return null; // still open
        for (WalGroup group : grouping.committed) {
            if (!batchId.equals(group.batchId) || !sessionId.equals(group.sessionId)) continue;
            for (int i = group.rows.size() - 1; i >= 0; i--) {
                JsonObject row = group.rows.get(i);
                String type = row.has("type") ? row.get("type").getAsString() : "";
                if (TERMINAL_MARKERS.contains(type)) return type;
            }
        }
        return null;
    }

    /**
     * Validate a committed WAL group's operation content before applying ownership deltas.
     * @return null when valid, otherwise an error message
     */
    public static String validateWalGroup(WalGroup group) {
        if (group == null || group.rows.isEmpty())
            return "empty WAL group";
        if (!group.committed)
            return "validateWalGroup requires a committed group";
        JsonObject begin = null;
        JsonObject terminal = null;
        Map<Integer, JsonObject> results = new LinkedHashMap<>();
        long lastLsn = -1;
        Integer lastEqualIndex = null;
        // J-05: legacy pre-LSN groups are all-or-nothing — refuse mixed LSN / no-LSN rows.
        boolean anyLsn = false;
        boolean allLsn = true;
        for (JsonObject row : group.rows) {
            if (row.has("lsn")) anyLsn = true;
            else allLsn = false;
        }
        if (anyLsn && !allLsn)
            return "mixed LSN and legacy rows in committed group";
        for (JsonObject row : group.rows) {
            String type = row.has("type") ? row.get("type").getAsString() : "";
            if (allLsn && row.has("lsn")) {
                long lsn = row.get("lsn").getAsLong();
                if (lsn < lastLsn)
                    return "WAL LSN decreased within group";
                if (lsn == lastLsn) {
                    Integer idx = row.has("index") ? row.get("index").getAsInt() : null;
                    if (idx == null || lastEqualIndex == null || !idx.equals(lastEqualIndex))
                        return "WAL LSN not strictly increasing within group";
                } else {
                    lastEqualIndex = row.has("index") ? row.get("index").getAsInt() : null;
                }
                lastLsn = lsn;
            }
            if ("batch_begin".equals(type)) {
                if (begin != null) return "duplicate batch_begin";
                begin = row;
                continue;
            }
            if (TERMINAL_MARKERS.contains(type)) {
                if (terminal != null) return "duplicate terminal marker";
                terminal = row;
                continue;
            }
            if ("prepare".equals(type)) continue;
            if ("result".equals(type)) {
                if (!row.has("index")) return "result missing index";
                results.put(row.get("index").getAsInt(), row);
                continue;
            }
            if ("owned_delta".equals(type)) continue;
            return "unknown row type in committed group: " + type;
        }
        if (begin == null) return "committed group missing batch_begin";
        if (terminal == null) return "committed group missing terminal marker";
        if (!begin.has("operations") || !begin.get("operations").isJsonArray())
            return "batch_begin missing operations";
        JsonArray ops = begin.getAsJsonArray("operations");
        int opCount = ops.size();
        boolean recovered = "batch_recovered".equals(terminal.get("type").getAsString());
        if (!begin.get("batch_id").getAsString().equals(terminal.get("batch_id").getAsString())
                || !begin.get("session_id").getAsString().equals(terminal.get("session_id").getAsString()))
            return "terminal marker identity mismatch";
        if (begin.has("revision") && terminal.has("revision")
                && begin.get("revision").getAsInt() != terminal.get("revision").getAsInt())
            return "BEGIN/terminal revision mismatch";
        if (!recovered) {
            for (int i = 0; i < opCount; i++) {
                if (!results.containsKey(i))
                    return "missing terminal result for op index " + i;
            }
        }
        for (var entry : results.entrySet()) {
            int index = entry.getKey();
            JsonObject result = entry.getValue();
            if (index < 0 || index >= opCount)
                return "RESULT index out of range: " + index;
            JsonObject op = ops.get(index).getAsJsonObject();
            if (!result.has("pos") || !op.has("pos"))
                return "RESULT/op missing pos at " + index;
            JsonArray resultPos = result.getAsJsonArray("pos");
            JsonArray opPos = op.getAsJsonArray("pos");
            if (resultPos.size() < 3 || opPos.size() < 3
                    || resultPos.get(0).getAsInt() != opPos.get(0).getAsInt()
                    || resultPos.get(1).getAsInt() != opPos.get(1).getAsInt()
                    || resultPos.get(2).getAsInt() != opPos.get(2).getAsInt())
                return "RESULT pos mismatch at " + index;
            if (!result.has("state") || !RESULT_STATES.contains(result.get("state").getAsString()))
                return "RESULT illegal state at " + index;
            String action = op.get("op").getAsString();
            if (result.has("owned_set")) {
                if (!"set".equals(action))
                    return "owned_set on non-SET op at " + index;
                if (!op.has("block") || !op.get("block").getAsString().equals(result.get("owned_set").getAsString()))
                    return "owned_set mismatch at " + index;
            }
            if (result.has("owned_remove") && result.get("owned_remove").getAsBoolean()) {
                if (!"release".equals(action))
                    return "owned_remove on non-RELEASE op at " + index;
            }
            String state = result.get("state").getAsString();
            String resultText = result.has("result") ? result.get("result").getAsString() : "";
            if (("APPLIED".equals(state) || "COMMITTED".equals(state)) && !"ok".equals(resultText))
                return "RESULT state/result mismatch at " + index;
            if ("SKIPPED_EXISTING".equals(state)
                    && !("conflict".equals(resultText) || "skipped".equals(resultText)))
                return "RESULT state/result mismatch at " + index;
        }
        return null;
    }

    public static long maxLsn(List<JsonObject> rows) {
        long max = 0;
        if (rows == null) return max;
        for (JsonObject row : rows) {
            if (row.has("lsn")) max = Math.max(max, row.get("lsn").getAsLong());
        }
        return max;
    }

    /** U15: open undo prepares plus incomplete-COMMIT detection. */
    public static final class UndoOpenScan {
        public final List<JsonObject> openPrepares;
        /** Non-null when undo_commit appears while PREPARE lacks RESULT. */
        public final String incompleteCommitError;

        public UndoOpenScan(List<JsonObject> openPrepares, String incompleteCommitError) {
            this.openPrepares = List.copyOf(openPrepares == null ? List.of() : openPrepares);
            this.incompleteCommitError = incompleteCommitError;
        }
    }

    /**
     * U06/U15: undo_prepare rows that lack a later matching undo_result for the same undo_id+pos.
     * {@code undo_commit} clears opens only when every PREPARE for that undo_id already has RESULT;
     * otherwise opens are retained and {@link UndoOpenScan#incompleteCommitError} is set.
     */
    public static UndoOpenScan scanOpenUndo(List<JsonObject> rows) {
        if (rows == null || rows.isEmpty()) return new UndoOpenScan(List.of(), null);
        Map<String, JsonObject> open = new LinkedHashMap<>();
        String incomplete = null;
        for (JsonObject row : rows) {
            if (!row.has("type")) continue;
            String type = row.get("type").getAsString();
            if ("undo_commit".equals(type)) {
                if (!row.has("undo_id")) continue;
                String undoId = row.get("undo_id").getAsString();
                boolean stillOpen = false;
                for (String key : open.keySet()) {
                    if (key.startsWith(undoId + "|")) { stillOpen = true; break; }
                }
                if (stillOpen) {
                    if (incomplete == null)
                        incomplete = "undo_commit with incomplete PREPARE/RESULT for " + undoId;
                    // U15: do not discard unfinished PREPARE rows.
                }
                continue;
            }
            if (!row.has("undo_id") || !row.has("pos") || !row.get("pos").isJsonArray()) continue;
            String undoId = row.get("undo_id").getAsString();
            JsonArray pos = row.getAsJsonArray("pos");
            if (pos.size() < 3) continue;
            String key = undoId + "|" + pos.get(0).getAsInt() + "," + pos.get(1).getAsInt() + "," + pos.get(2).getAsInt();
            if ("undo_prepare".equals(type)) open.put(key, row);
            else if ("undo_result".equals(type)) open.remove(key);
        }
        return new UndoOpenScan(List.copyOf(open.values()), incomplete);
    }

    /** Backward-compatible wrapper — open prepares only (ignores incomplete-commit error). */
    public static List<JsonObject> openUndoPrepares(List<JsonObject> rows) {
        return scanOpenUndo(rows).openPrepares;
    }

    /**
     * U13/U26: durable undo_result rows for Notice/history rebuild.
     * Ignores {@code checkpointLsn} (ownership uses {@link #collectOwnedDeltasInWalOrder} separately).
     * Skips results that are followed by a complete undo_commit with no remaining open prepares.
     */
    public static List<JsonObject> durableUndoResultsForRebuild(List<JsonObject> rows, long checkpointLsn) {
        if (rows == null || rows.isEmpty()) return List.of();
        Map<String, Boolean> committedComplete = new LinkedHashMap<>();
        Map<String, Set<String>> openKeysByUndo = new LinkedHashMap<>();
        for (JsonObject row : rows) {
            if (!row.has("type") || !row.has("undo_id")) continue;
            String type = row.get("type").getAsString();
            String undoId = row.get("undo_id").getAsString();
            if ("undo_prepare".equals(type) && row.has("pos")) {
                openKeysByUndo.computeIfAbsent(undoId, k -> new java.util.LinkedHashSet<>()).add(row.get("pos").toString());
            } else if ("undo_result".equals(type) && row.has("pos")) {
                Set<String> open = openKeysByUndo.get(undoId);
                if (open != null) open.remove(row.get("pos").toString());
            } else if ("undo_commit".equals(type)) {
                Set<String> open = openKeysByUndo.get(undoId);
                if (open == null || open.isEmpty()) committedComplete.put(undoId, Boolean.TRUE);
            }
        }
        List<JsonObject> out = new ArrayList<>();
        for (JsonObject row : rows) {
            if (!row.has("type") || !"undo_result".equals(row.get("type").getAsString())) continue;
            if (!row.has("undo_id") || !row.has("pos")) continue;
            // U26: notice rebuild ignores ownedCheckpointLsn (param retained for call-site compat).
            String undoId = row.get("undo_id").getAsString();
            if (Boolean.TRUE.equals(committedComplete.get(undoId))) continue;
            out.add(row);
        }
        return List.copyOf(out);
    }

    /**
     * U18/U44: undo WAL rows that must be retained as whole undo_id spans during compact.
     * Incomplete / uncommitted undo transactions are never partially dropped.
     * {@code protectUndoIds}: committed-but-unacked notice ids kept until Core ACK.
     */
    public static void markUndoRowsToKeep(
            List<JsonObject> rows,
            long compactLsn,
            IdentityHashMap<JsonObject, Boolean> keep) {
        markUndoRowsToKeep(rows, compactLsn, keep, null);
    }

    public static void markUndoRowsToKeep(
            List<JsonObject> rows,
            long compactLsn,
            IdentityHashMap<JsonObject, Boolean> keep,
            Collection<String> protectUndoIds) {
        if (rows == null || rows.isEmpty() || keep == null) return;
        Set<String> protect = protectUndoIds == null || protectUndoIds.isEmpty()
                ? Set.of() : Set.copyOf(protectUndoIds);
        Map<String, List<JsonObject>> byUndo = new LinkedHashMap<>();
        for (JsonObject row : rows) {
            if (!row.has("type") || !row.has("undo_id")) continue;
            String type = row.get("type").getAsString();
            if (!type.startsWith("undo_")) continue;
            byUndo.computeIfAbsent(row.get("undo_id").getAsString(), k -> new ArrayList<>()).add(row);
        }
        for (var entry : byUndo.entrySet()) {
            String undoId = entry.getKey();
            List<JsonObject> span = entry.getValue();
            boolean hasCommit = false;
            Map<String, JsonObject> open = new LinkedHashMap<>();
            long spanMax = 0;
            boolean missingLsn = false;
            for (JsonObject row : span) {
                String type = row.get("type").getAsString();
                if (!row.has("lsn")) missingLsn = true;
                else spanMax = Math.max(spanMax, row.get("lsn").getAsLong());
                if ("undo_commit".equals(type)) hasCommit = true;
                if (!row.has("pos") || !row.get("pos").isJsonArray()) continue;
                JsonArray pos = row.getAsJsonArray("pos");
                if (pos.size() < 3) continue;
                String key = pos.get(0).getAsInt() + "," + pos.get(1).getAsInt() + "," + pos.get(2).getAsInt();
                if ("undo_prepare".equals(type)) open.put(key, row);
                else if ("undo_result".equals(type)) open.remove(key);
            }
            boolean incomplete = !open.isEmpty() || !hasCommit;
            boolean protectedId = protect.contains(undoId);
            if (incomplete || missingLsn || spanMax > compactLsn || protectedId) {
                for (JsonObject row : span) keep.put(row, Boolean.TRUE);
            }
        }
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
            // Phase 2.3b transaction markers / ownership deltas / undo markers — identity only.
            if ("batch_begin".equals(type) || "batch_commit".equals(type)
                    || "batch_recovered".equals(type) || "owned_delta".equals(type)
                    || "undo_begin".equals(type) || "undo_prepare".equals(type)
                    || "undo_result".equals(type) || "undo_commit".equals(type)) continue;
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
