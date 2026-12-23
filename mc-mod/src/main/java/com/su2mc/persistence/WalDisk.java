package com.su2mc.persistence;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shared WAL append/force primitives with partial-write truncate (D04).
 */
public final class WalDisk {
    private WalDisk() {}

    /**
     * Append bytes; on failure truncate back to {@code priorSize}.
     * If truncate itself fails, {@code appendBlocked} is set when non-null.
     */
    public static void appendBytes(Path target, byte[] bytes, String failToken, AtomicBoolean appendBlocked)
            throws IOException {
        PersistenceIoFault.maybeFailWrite(failToken);
        long priorSize = Files.isRegularFile(target) ? Files.size(target) : 0L;
        try (FileChannel channel = FileChannel.open(target,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                int written = channel.write(buffer);
                if (written < 0) throw new IOException("WAL channel closed during append");
            }
        } catch (IOException e) {
            try {
                if (Files.isRegularFile(target)) {
                    try (FileChannel channel = FileChannel.open(target, StandardOpenOption.WRITE)) {
                        channel.truncate(priorSize);
                        channel.force(true);
                    }
                }
            } catch (IOException truncateError) {
                if (appendBlocked != null) appendBlocked.set(true);
                e.addSuppressed(truncateError);
            }
            throw e;
        }
    }

    public static void force(Path target, String failToken) throws IOException {
        PersistenceIoFault.maybeFailForce(failToken);
        if (!Files.isRegularFile(target)) return;
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    /** Write all bytes to {@code target} and fsync before atomic rename. */
    public static void writeAndForce(Path target, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(target,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                int written = channel.write(buffer);
                if (written < 0) throw new IOException("Channel closed during write: " + target);
            }
            channel.force(true);
        }
    }

    /**
     * Remove persisted session files so the next world entry or reference starts completely fresh.
     *
     * @return filenames that could not be deleted (empty list means all files were removed or absent).
     */
    public static java.util.List<String> deleteArchiveFilesForFreshSession(Path statePath) {
        if (statePath == null) return java.util.List.of();
        Path[] files = {
                statePath.resolveSibling("su2mc-owned.json"),
                statePath.resolveSibling("su2mc-owned.json.bak"),
                statePath.resolveSibling("su2mc-batch.jsonl"),
                statePath.resolveSibling("su2mc-undo.jsonl"),
                statePath.resolveSibling("su2mc-undo-notice.jsonl"),
                statePath
        };
        java.util.List<String> failed = new java.util.ArrayList<>();
        for (Path file : files) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                failed.add(file.getFileName().toString());
            }
        }
        return failed;
    }

    /**
     * Delete only historical ownership/WAL/undo files while keeping {@code su2mc-state.json}
     * (used when auto-clearing oversized history so world blocks and anchor remain intact).
     */
    public static java.util.List<String> deleteHistoryFilesKeepState(Path statePath) {
        if (statePath == null) return java.util.List.of();
        Path[] files = {
                statePath.resolveSibling("su2mc-owned.json"),
                statePath.resolveSibling("su2mc-owned.json.bak"),
                statePath.resolveSibling("su2mc-batch.jsonl"),
                statePath.resolveSibling("su2mc-undo.jsonl"),
                statePath.resolveSibling("su2mc-undo-notice.jsonl")
        };
        java.util.List<String> failed = new java.util.ArrayList<>();
        for (Path file : files) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                failed.add(file.getFileName().toString());
            }
        }
        return failed;
    }

    /** Clean leftover SU2MC temporary {@code .tmp} files in the world save directory on clean exit. */
    public static void cleanTempJunk(Path statePath) {
        if (statePath == null) return;
        Path dir = statePath.getParent();
        if (dir == null || !Files.isDirectory(dir)) return;
        try (var stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile).forEach(path -> {
                String name = path.getFileName().toString();
                if (name.startsWith("su2mc-") && name.endsWith(".tmp")) {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                        /* best-effort temp cleanup */
                    }
                }
            });
        } catch (IOException ignored) {
            /* best-effort temp cleanup */
        }
    }
}
