package com.su2mc;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Periodic full-ownership snapshots for Phase 2.3b.
 * Hot-path batches append deltas to the Batch WAL; checkpoints rewrite this file.
 */
public final class OwnedCheckpoint {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();

    public static final long BATCH_INTERVAL = 128;
    public static final long WAL_BYTES_THRESHOLD = 16L * 1024L * 1024L;

    public final Path primary;
    public final Path backup;

    public OwnedCheckpoint(Path stateFile) {
        this.primary = stateFile.resolveSibling("su2mc-owned.json");
        this.backup = stateFile.resolveSibling("su2mc-owned.json.bak");
    }

    public record Loaded(long lsn, Map<BlockPos, String> owned) {}

    public Loaded load() throws IOException {
        Path src = Files.isRegularFile(primary) ? primary
                : (Files.isRegularFile(backup) ? backup : null);
        if (src == null) return new Loaded(0, new LinkedHashMap<>());
        JsonObject root = JsonParser.parseString(Files.readString(src, StandardCharsets.UTF_8)).getAsJsonObject();
        long lsn = root.has("lsn") ? root.get("lsn").getAsLong() : 0;
        Map<BlockPos, String> owned = new LinkedHashMap<>();
        if (root.has("owned") && root.get("owned").isJsonArray()) {
            for (JsonElement el : root.getAsJsonArray("owned")) {
                JsonObject row = el.getAsJsonObject();
                JsonArray pos = row.getAsJsonArray("pos");
                owned.put(new BlockPos(pos.get(0).getAsInt(), pos.get(1).getAsInt(), pos.get(2).getAsInt()),
                        row.get("block").getAsString());
            }
        }
        return new Loaded(lsn, owned);
    }

    /** Atomically write primary and promote previous primary to bak. */
    public void save(long lsn, JsonArray ownedEntries) throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("lsn", lsn);
        root.add("owned", ownedEntries);
        Path temp = primary.resolveSibling(primary.getFileName().toString() + ".tmp");
        Files.writeString(temp, JSON.toJson(root), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        if (Files.isRegularFile(primary)) {
            try {
                Files.move(primary, backup, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(primary, backup, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        try {
            Files.move(temp, primary, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, primary, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public long sizeBytes() throws IOException {
        long n = 0;
        if (Files.isRegularFile(primary)) n += Files.size(primary);
        if (Files.isRegularFile(backup)) n += Files.size(backup);
        return n;
    }
}
