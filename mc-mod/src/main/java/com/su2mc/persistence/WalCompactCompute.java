package com.su2mc.persistence;

import com.google.gson.JsonObject;
import com.su2mc.BatchRecovery;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * G06: WAL compact parse/filter/serialize for the PersistenceWorker.
 * Returns null when the journal should be deleted (nothing retained).
 */
public final class WalCompactCompute {
    private WalCompactCompute() {}

    public record Result(byte[] bytes, boolean deleteJournal) {}

    public static Result compute(Path journal, long compactLsn, long ownedCheckpointLsn) throws IOException {
        return compute(journal, compactLsn, ownedCheckpointLsn, null);
    }

    /** U44: {@code protectUndoIds} keeps committed-but-unacked undo spans until Core ACK. */
    public static Result compute(
            Path journal,
            long compactLsn,
            long ownedCheckpointLsn,
            Collection<String> protectUndoIds
    ) throws IOException {
        if (!Files.isRegularFile(journal))
            return new Result(new byte[0], true);
        List<JsonObject> rows;
        try (BufferedReader reader = Files.newBufferedReader(journal, StandardCharsets.UTF_8)) {
            rows = BatchRecovery.parseWalReader(reader, ownedCheckpointLsn);
        } catch (IllegalArgumentException e) {
            throw new IOException("WAL compact parse failed: " + e.getMessage(), e);
        }
        if (rows.isEmpty())
            return new Result(new byte[0], true);
        BatchRecovery.WalGrouping grouping = BatchRecovery.groupWalTransactions(rows);
        if (!grouping.ok())
            throw new IOException("WAL compact structure: " + grouping.error);
        IdentityHashMap<JsonObject, Boolean> keep = new IdentityHashMap<>();
        for (BatchRecovery.WalGroup group : grouping.committed) {
            long groupMax = 0;
            boolean missingLsn = false;
            for (JsonObject row : group.rows) {
                if (!row.has("lsn")) { missingLsn = true; break; }
                groupMax = Math.max(groupMax, row.get("lsn").getAsLong());
            }
            if (missingLsn || groupMax > compactLsn) {
                for (JsonObject row : group.rows) keep.put(row, Boolean.TRUE);
            }
        }
        for (JsonObject row : grouping.ownershipDeltas) {
            String type = row.has("type") ? row.get("type").getAsString() : "";
            // U18: undo_* spans handled as whole groups below — skip per-LSN drop here.
            if (type.startsWith("undo_")) continue;
            long lsn = row.has("lsn") ? row.get("lsn").getAsLong() : Long.MAX_VALUE;
            if (lsn > compactLsn) keep.put(row, Boolean.TRUE);
        }
        // U18/U44: incomplete / uncommitted / unacked undo transactions retained as whole spans.
        BatchRecovery.markUndoRowsToKeep(rows, compactLsn, keep, protectUndoIds);
        if (grouping.open != null) {
            for (JsonObject row : grouping.open.rows) keep.put(row, Boolean.TRUE);
        }
        List<JsonObject> keepRows = new ArrayList<>();
        for (JsonObject row : rows) {
            if (keep.containsKey(row)) keepRows.add(row);
        }
        if (keepRows.isEmpty())
            return new Result(new byte[0], true);
        StringBuilder text = new StringBuilder();
        for (JsonObject row : keepRows) text.append(row).append('\n');
        return new Result(text.toString().getBytes(StandardCharsets.UTF_8), false);
    }
}
