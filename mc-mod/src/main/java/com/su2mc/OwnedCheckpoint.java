package com.su2mc;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.su2mc.persistence.OwnedCheckpointEncode;
import net.minecraft.util.math.BlockPos;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Periodic full-ownership snapshots for Phase 2.3b / 2.3b.1.
 * Hot-path batches append deltas to the Batch WAL; checkpoints rewrite this file.
 * {@code lsn} is the covered WAL log sequence number (not merely a version counter).
 */
public final class OwnedCheckpoint {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();

    public static final long BATCH_INTERVAL = 1024;
    public static final long WAL_BYTES_THRESHOLD = 64L * 1024L * 1024L;

    public final Path primary;
    public final Path backup;

    public OwnedCheckpoint(Path stateFile) {
        this.primary = stateFile.resolveSibling("su2mc-owned.json");
        this.backup = stateFile.resolveSibling("su2mc-owned.json.bak");
    }

    /** User-facing status when owned checkpoint load fail-closes (single or dual corrupt). */
    public static final String CORRUPT_STATUS =
            "所有权检查点损坏已隔离，请重新同步后再生成";

    /**
     * @param dualCorruptQuarantined true when primary (and bak if present) were unreadable and
     *     isolated — fail-closed empty load (J-03 / D10-01). Includes primary-only corrupt with no bak.
     */
    public record Loaded(long lsn, Map<BlockPos, String> owned, Path source, boolean dualCorruptQuarantined) {
        public Loaded(long lsn, Map<BlockPos, String> owned, Path source) {
            this(lsn, owned, source, false);
        }
    }

    /**
     * Load primary; on missing/invalid JSON try bak. Both missing → empty.
     * Unreadable primary (with or without bak) → quarantine and return empty with
     * {@code dualCorruptQuarantined} so the caller can pause generation (J-03 / D10-01).
     */
    public Loaded load() throws IOException {
        IOException primaryError = null;
        if (Files.isRegularFile(primary)) {
            try {
                return parse(primary);
            } catch (RuntimeException | IOException e) {
                primaryError = e instanceof IOException io ? io
                        : new IOException("owned checkpoint primary corrupt: " + primary, e);
            }
        }
        if (Files.isRegularFile(backup)) {
            try {
                return parse(backup);
            } catch (RuntimeException | IOException e) {
                IOException bakError = e instanceof IOException io ? io
                        : new IOException("owned checkpoint bak corrupt: " + backup, e);
                if (primaryError != null) {
                    quarantineCorrupt(primary, primaryError);
                    quarantineCorrupt(backup, bakError);
                    return new Loaded(0, new LinkedHashMap<>(), null, true);
                }
                throw bakError;
            }
        }
        if (primaryError != null) {
            // D10-01: primary alone corrupt with no valid bak — fail closed (do not silently start empty
            // or revive stale legacy owned from su2mc-state.json).
            quarantineCorrupt(primary, primaryError);
            return new Loaded(0, new LinkedHashMap<>(), null, true);
        }
        return new Loaded(0, new LinkedHashMap<>(), null, false);
    }

    private static void quarantineCorrupt(Path file, IOException cause) {
        if (!Files.isRegularFile(file)) return;
        Path quarantine = file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis());
        try {
            try {
                Files.move(file, quarantine, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(file, quarantine, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException moveError) {
            cause.addSuppressed(moveError);
        }
    }

    /** Peek LSN from a checkpoint file by streaming JSON without building a full DOM. */
    public static long readLsn(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return -1;
        try (var reader = new com.google.gson.stream.JsonReader(Files.newBufferedReader(file, StandardCharsets.UTF_8))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("lsn".equals(name)) {
                    return reader.nextLong();
                }
                reader.skipValue();
            }
            reader.endObject();
            return 0;
        } catch (RuntimeException e) {
            throw new IOException("cannot read checkpoint lsn: " + file, e);
        }
    }

    /** Stream-parse checkpoint without building an intermediate Gson DOM tree. */
    private Loaded parse(Path src) throws IOException {
        long lsn = 0;
        Map<BlockPos, String> owned = new LinkedHashMap<>();
        try (var reader = new com.google.gson.stream.JsonReader(Files.newBufferedReader(src, StandardCharsets.UTF_8))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("lsn".equals(name)) {
                    lsn = reader.nextLong();
                } else if ("owned".equals(name)) {
                    reader.beginArray();
                    while (reader.hasNext()) {
                        int x = 0, y = 0, z = 0;
                        boolean hasPos = false;
                        String block = null;
                        reader.beginObject();
                        while (reader.hasNext()) {
                            String field = reader.nextName();
                            if ("pos".equals(field)) {
                                reader.beginArray();
                                x = reader.nextInt();
                                y = reader.nextInt();
                                z = reader.nextInt();
                                reader.endArray();
                                hasPos = true;
                            } else if ("block".equals(field)) {
                                block = reader.nextString();
                            } else {
                                reader.skipValue();
                            }
                        }
                        reader.endObject();
                        if (!hasPos || block == null) {
                            throw new IOException("Malformed owned entry in checkpoint: " + src);
                        }
                        owned.put(new BlockPos(x, y, z), block);
                    }
                    reader.endArray();
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();
            if (reader.peek() != com.google.gson.stream.JsonToken.END_DOCUMENT) {
                throw new IOException("Trailing data in owned checkpoint: " + src);
            }
            return new Loaded(lsn, owned, src);
        } catch (RuntimeException e) {
            throw new IOException("Malformed owned checkpoint: " + src, e);
        }
    }

    /** Zero-allocation streaming validation used before promoting primary -> .bak. */
    private static void validateReadable(Path src) throws IOException {
        try (var reader = new com.google.gson.stream.JsonReader(Files.newBufferedReader(src, StandardCharsets.UTF_8))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("lsn".equals(name)) {
                    reader.nextLong();
                } else if ("owned".equals(name)) {
                    reader.beginArray();
                    while (reader.hasNext()) {
                        boolean hasPos = false;
                        boolean hasBlock = false;
                        reader.beginObject();
                        while (reader.hasNext()) {
                            String field = reader.nextName();
                            if ("pos".equals(field)) {
                                reader.beginArray();
                                reader.nextInt();
                                reader.nextInt();
                                reader.nextInt();
                                reader.endArray();
                                hasPos = true;
                            } else if ("block".equals(field)) {
                                reader.nextString();
                                hasBlock = true;
                            } else {
                                reader.skipValue();
                            }
                        }
                        reader.endObject();
                        if (!hasPos || !hasBlock) {
                            throw new IOException("Malformed owned entry in checkpoint: " + src);
                        }
                    }
                    reader.endArray();
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();
            if (reader.peek() != com.google.gson.stream.JsonToken.END_DOCUMENT) {
                throw new IOException("Trailing data in owned checkpoint: " + src);
            }
        } catch (RuntimeException e) {
            throw new IOException("Malformed owned checkpoint: " + src, e);
        }
    }

    /**
     * Atomically write primary and promote previous primary to bak.
     * Forces the temp file before rename so a crash after move cannot leave an empty/unflushed primary
     * while WAL has already been compacted.
     */
    public void save(long lsn, JsonArray ownedEntries) throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("lsn", lsn);
        root.add("owned", ownedEntries);
        saveBytes(JSON.toJson(root).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Atomically stream-write checkpoint entries directly to disk with a 64 KB buffer
     * (zero multi-hundred-MB StringBuilder/String/byte[] heap spikes on million-block worlds).
     */
    public void saveStreaming(long coveredLsn, List<OwnedCheckpointEncode.Entry> entries) throws IOException {
        Path temp = primary.resolveSibling(primary.getFileName().toString() + ".tmp");
        try (var out = Files.newOutputStream(temp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
             var writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8), 65536)) {
            OwnedCheckpointEncode.writeRootJson(coveredLsn, entries == null ? List.of() : entries, writer);
            writer.flush();
        }
        try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        promoteAndReplacePrimary(temp);
    }

    /**
     * Atomically write pre-serialized checkpoint bytes (Worker path, Phase 2.3c.3 E06).
     * Same bak promotion / force / rename semantics as {@link #save}.
     */
    public void saveBytes(byte[] rootJson) throws IOException {
        Path temp = primary.resolveSibling(primary.getFileName().toString() + ".tmp");
        Files.write(temp, rootJson, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        promoteAndReplacePrimary(temp);
    }

    private void promoteAndReplacePrimary(Path temp) throws IOException {
        if (Files.isRegularFile(primary)) {
            boolean primaryReadable = false;
            try {
                validateReadable(primary);
                primaryReadable = true;
            } catch (RuntimeException | IOException ignored) {
                // Never promote a corrupt primary over a healthy bak.
            }
            if (primaryReadable) {
                try {
                    Files.move(primary, backup, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(primary, backup, StandardCopyOption.REPLACE_EXISTING);
                }
            } else {
                Path quarantine = primary.resolveSibling(
                        primary.getFileName() + ".corrupt-" + System.currentTimeMillis());
                try {
                    Files.move(primary, quarantine, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(primary, quarantine, StandardCopyOption.REPLACE_EXISTING);
                }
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
