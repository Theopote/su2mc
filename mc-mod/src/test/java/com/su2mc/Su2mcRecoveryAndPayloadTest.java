package com.su2mc;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import com.su2mc.persistence.OwnedCheckpointEncode;
import com.su2mc.persistence.PersistenceWorker;
import com.su2mc.persistence.WalDisk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Pure JUnit regression tests for mc-mod persistence, recovery, and payload helpers. */
class Su2mcRecoveryAndPayloadTest {

    @Test
    void ownedCheckpointSinglePrimaryCorruptFailsClosed(@TempDir Path dir) throws Exception {
        Path state = dir.resolve("su2mc-state.json");
        OwnedCheckpoint cp = new OwnedCheckpoint(state);
        Files.writeString(cp.primary, "{corrupt-primary-json", StandardCharsets.UTF_8);
        assertFalse(Files.exists(cp.backup));

        OwnedCheckpoint.Loaded loaded = cp.load();
        assertTrue(loaded.dualCorruptQuarantined(), "D10-01: single corrupt primary with no bak must fail closed");
        assertTrue(loaded.owned().isEmpty());
        assertNull(loaded.source());
        assertFalse(Files.exists(cp.primary), "corrupt primary should be quarantined");
    }

    @Test
    void ownedCheckpointReadLsnStreamsWithoutFullDom(@TempDir Path dir) throws Exception {
        Path state = dir.resolve("su2mc-state.json");
        OwnedCheckpoint cp = new OwnedCheckpoint(state);
        JsonArray entries = new JsonArray();
        JsonObject row = new JsonObject();
        JsonArray pos = new JsonArray();
        pos.add(1); pos.add(80); pos.add(2);
        row.add("pos", pos);
        row.addProperty("block", "minecraft:stone");
        entries.add(row);
        cp.save(42L, entries);

        assertEquals(42L, OwnedCheckpoint.readLsn(cp.primary));
        OwnedCheckpoint.Loaded loaded = cp.load();
        assertFalse(loaded.dualCorruptQuarantined());
        assertEquals(42L, loaded.lsn());
        assertEquals(1, loaded.owned().size());
    }

    @Test
    void durableUndoResultsForRebuildUsesPerPositionKeys() {
        JsonObject p1 = undoRow("undo_prepare", "u1", 1, 80, 1);
        JsonObject p1Dup = undoRow("undo_prepare", "u1", 1, 80, 1);
        JsonObject r1 = undoRow("undo_result", "u1", 1, 80, 1);
        JsonObject c1 = new JsonObject();
        c1.addProperty("type", "undo_commit");
        c1.addProperty("undo_id", "u1");

        // Duplicate prepare for the same pos + single result + commit = fully committed (0 open keys).
        List<JsonObject> rebuild = BatchRecovery.durableUndoResultsForRebuild(List.of(p1, p1Dup, r1, c1), 0L);
        assertTrue(rebuild.isEmpty(), "committed undo with duplicate prepare for same pos should not stay open");
    }

    @Test
    void payloadSessionSha256HexAndSplitRoundTrip() {
        assertEquals(
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                PayloadSession.sha256Hex(new byte[0]));
        assertEquals(
                "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
                PayloadSession.sha256Hex("hello".getBytes(StandardCharsets.UTF_8)));

        String big = "a".repeat(SyncBridge.PAYLOAD_PART_CHARS * 2 + 17);
        List<String> parts = PayloadSession.splitPayloadText(big);
        assertEquals(3, parts.size());
        assertEquals(big, String.join("", parts));
    }

    @Test
    void walDiskWriteAndForcePersistsBytes(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("test-state.json.tmp");
        byte[] payload = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        WalDisk.writeAndForce(target, payload);
        assertArrayEquals(payload, Files.readAllBytes(target));
    }

    @Test
    void persistenceWorkerShutdownGracefullyTerminatesCleanly() {
        PersistenceWorker worker = new PersistenceWorker();
        assertTrue(worker.shutdownGracefully(500));
        assertTrue(worker.isShutdown());
    }

    @Test
    void deleteArchiveFilesForFreshSessionClearsAllSessionFiles(@TempDir Path dir) throws Exception {
        Path state = dir.resolve("su2mc-state.json");
        Path owned = dir.resolve("su2mc-owned.json");
        Path ownedBak = dir.resolve("su2mc-owned.json.bak");
        Path wal = dir.resolve("su2mc-batch.jsonl");
        Path undo = dir.resolve("su2mc-undo.jsonl");
        Path undoNotice = dir.resolve("su2mc-undo-notice.jsonl");
        Path unrelated = dir.resolve("level.dat");
        for (Path p : List.of(state, owned, ownedBak, wal, undo, undoNotice, unrelated)) {
            Files.writeString(p, "{}", StandardCharsets.UTF_8);
        }

        List<String> failed = WalDisk.deleteArchiveFilesForFreshSession(state);

        assertTrue(failed.isEmpty(), "all archive files should delete cleanly");
        assertFalse(Files.exists(state));
        assertFalse(Files.exists(owned));
        assertFalse(Files.exists(ownedBak));
        assertFalse(Files.exists(wal));
        assertFalse(Files.exists(undo));
        assertFalse(Files.exists(undoNotice));
        assertTrue(Files.exists(unrelated), "unrelated world save files must remain untouched");
    }

    @Test
    void deleteArchiveFilesForFreshSessionReportsFailedDeletes(@TempDir Path dir) throws Exception {
        Path state = dir.resolve("su2mc-state.json");
        Path owned = dir.resolve("su2mc-owned.json");
        Files.writeString(state, "{}", StandardCharsets.UTF_8);
        // Simulate an undeletable archive entry with a non-empty directory of the same name.
        Files.createDirectory(owned);
        Files.writeString(owned.resolve("lock"), "busy", StandardCharsets.UTF_8);

        List<String> failed = WalDisk.deleteArchiveFilesForFreshSession(state);

        assertEquals(List.of("su2mc-owned.json"), failed);
        assertFalse(Files.exists(state), "deletable siblings should still be cleaned");
    }

    @Test
    void deleteHistoryFilesKeepStateAndCleanTempJunkPreserveLiveState(@TempDir Path dir) throws Exception {
        Path state = dir.resolve("su2mc-state.json");
        Path owned = dir.resolve("su2mc-owned.json");
        Path wal = dir.resolve("su2mc-batch.jsonl");
        Path tmpJunk = dir.resolve("su2mc-owned.json.tmp");
        Path otherTmp = dir.resolve("unrelated.tmp");
        for (Path p : List.of(state, owned, wal, tmpJunk, otherTmp)) {
            Files.writeString(p, "{}", StandardCharsets.UTF_8);
        }

        List<String> failed = WalDisk.deleteHistoryFilesKeepState(state);
        assertTrue(failed.isEmpty());
        assertTrue(Files.exists(state), "su2mc-state.json must be preserved");
        assertFalse(Files.exists(owned));
        assertFalse(Files.exists(wal));

        WalDisk.cleanTempJunk(state);
        assertFalse(Files.exists(tmpJunk), "su2mc-*.tmp junk must be cleaned on exit");
        assertTrue(Files.exists(state), "live state must remain untouched");
        assertTrue(Files.exists(otherTmp), "non-su2mc tmp files must remain untouched");
    }

    @Test
    void clearReferenceConfirmLangMentionsHistoryAndUndo() throws Exception {
        Path langDir = Path.of("src/main/resources/assets/su2mc/lang");
        String zh = Files.readString(langDir.resolve("zh_cn.json"), StandardCharsets.UTF_8);
        String en = Files.readString(langDir.resolve("en_us.json"), StandardCharsets.UTF_8);
        assertTrue(zh.contains("message.su2mc.confirm.clear.body") && zh.contains("所有权") && zh.contains("撤销历史"));
        assertTrue(en.contains("message.su2mc.confirm.clear.body")
                && en.toLowerCase().contains("ownership") && en.toLowerCase().contains("undo history"));
    }

    @Test
    void streamingOwnedCheckpointEncodeSaveAndLoadRoundtrip(@TempDir Path dir) throws Exception {
        OwnedCheckpoint cp = new OwnedCheckpoint(dir.resolve("su2mc-state.json"));
        List<com.su2mc.persistence.OwnedCheckpointEncode.Entry> entries = List.of(
                new com.su2mc.persistence.OwnedCheckpointEncode.Entry(2, 64, -1, "minecraft:stone"),
                new com.su2mc.persistence.OwnedCheckpointEncode.Entry(-5, 70, 3, "minecraft:white_concrete")
        );
        byte[] bytes1 = com.su2mc.persistence.OwnedCheckpointEncode.toRootJson(42L, entries);
        cp.saveBytes(bytes1);
        OwnedCheckpoint.Loaded loaded = cp.load();
        assertFalse(loaded.dualCorruptQuarantined());
        assertEquals(42L, loaded.lsn());
        assertEquals(2, loaded.owned().size());
        assertEquals("minecraft:stone", loaded.owned().get(new net.minecraft.util.math.BlockPos(2, 64, -1)));
        assertEquals("minecraft:white_concrete", loaded.owned().get(new net.minecraft.util.math.BlockPos(-5, 70, 3)));

        // Second save promotes primary -> .bak via streaming validator (using direct 64 KB file streaming).
        cp.saveStreaming(99L, entries);
        assertEquals(99L, OwnedCheckpoint.readLsn(cp.primary));
        assertEquals(42L, OwnedCheckpoint.readLsn(cp.backup));
        OwnedCheckpoint.Loaded loaded2 = cp.load();
        assertEquals(99L, loaded2.lsn());
        assertEquals(2, loaded2.owned().size());
    }

    @Test
    void ownedCheckpointEncodeMatchesGsonDomOrderAndEscaping() {
        List<OwnedCheckpointEncode.Entry> input = List.of(
                new OwnedCheckpointEncode.Entry(1, 64, 5, "minecraft:stone"),
                new OwnedCheckpointEncode.Entry(-2, 10, 3, "custom:\"quoted\"\\slash"),
                new OwnedCheckpointEncode.Entry(1, 64, -3, "ctrl:\n\t\u0007"),
                new OwnedCheckpointEncode.Entry(1, -5, 0, "minecraft:white_concrete")
        );
        // Build reference Gson DOM using the exact (x, y, z) ordering contract.
        List<OwnedCheckpointEncode.Entry> sorted = new ArrayList<>(input);
        sorted.sort(Comparator.comparingInt(OwnedCheckpointEncode.Entry::x)
                .thenComparingInt(OwnedCheckpointEncode.Entry::y)
                .thenComparingInt(OwnedCheckpointEncode.Entry::z));
        JsonArray expectedArray = new JsonArray();
        for (OwnedCheckpointEncode.Entry e : sorted) {
            JsonObject row = new JsonObject();
            JsonArray pos = new JsonArray();
            pos.add(e.x()); pos.add(e.y()); pos.add(e.z());
            row.add("pos", pos);
            row.addProperty("block", e.block());
            expectedArray.add(row);
        }
        JsonObject expectedRoot = new JsonObject();
        expectedRoot.addProperty("lsn", 77L);
        expectedRoot.add("owned", expectedArray);

        String actualArrayJson = OwnedCheckpointEncode.toOwnedArrayJson(input);
        String actualRootJson = new String(OwnedCheckpointEncode.toRootJson(77L, input), StandardCharsets.UTF_8);

        assertEquals(expectedArray, JsonParser.parseString(actualArrayJson).getAsJsonArray());
        assertEquals(expectedRoot, JsonParser.parseString(actualRootJson).getAsJsonObject());
    }

    @Test
    void heartbeatDemoteBacksOffAndRecoversAutomatically() throws Exception {
        AtomicBoolean healthy = new AtomicBoolean(false);
        AtomicInteger hits = new AtomicInteger(0);
        HttpServer peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.createContext("/v1/heartbeat", exchange -> {
            hits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            if (healthy.get()) {
                byte[] body = "{\"ok\":true,\"pending\":0}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
            } else {
                byte[] err = "{\"error\":\"core unavailable\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, err.length);
                try (var out = exchange.getResponseBody()) { out.write(err); }
            }
        });
        peer.start();
        java.util.concurrent.atomic.AtomicLong nowMs = new java.util.concurrent.atomic.AtomicLong(100_000L);
        AtomicBoolean reachable = new AtomicBoolean(true);
        HeartbeatLoop loop = new HeartbeatLoop(new CoreHttpClient(), nowMs::get);
        int port = peer.getAddress().getPort();
        HeartbeatLoop.Callbacks callbacks = new HeartbeatLoop.Callbacks() {
            @Override public HeartbeatLoop.Snapshot snapshot() {
                return new HeartbeatLoop.Snapshot(true, reachable.get(), "sess-1", "tok-heartbeat-backoff-test", port, 1);
            }
            @Override public void onImmediateDemote() {
                reachable.set(false);
            }
            @Override public void onSuccess(int generation, JsonObject reply) {
                reachable.set(true);
            }
            @Override public void onFailure(int generation, int consecutiveFailures) {
                if (consecutiveFailures >= HeartbeatLoop.FAIL_DEMOTE_THRESHOLD) reachable.set(false);
            }
        };
        try {
            loop.start(callbacks, err -> {});

            // 3 consecutive failures demote reachable and arm 30s backoff without cancelling the schedule.
            for (int i = 0; i < HeartbeatLoop.FAIL_DEMOTE_THRESHOLD; i++) {
                loop.tick(callbacks);
            }
            assertEquals(HeartbeatLoop.FAIL_DEMOTE_THRESHOLD, hits.get());
            assertFalse(reachable.get(), "heartbeat must demote reachable after threshold failures");
            assertNotNull(loop.task, "demote must keep scheduler alive for recovery probes");
            assertFalse(loop.task.isCancelled(), "demote must not cancel scheduled heartbeat task");
            assertEquals(100_000L + HeartbeatLoop.DEMOTE_BACKOFF_MS, loop.nextProbeMs);

            // Calling again before 30s backoff elapses must not hit Core or spam.
            nowMs.addAndGet(15_000L);
            loop.tick(callbacks);
            assertEquals(HeartbeatLoop.FAIL_DEMOTE_THRESHOLD, hits.get(), "backoff must suppress ticks until deadline");

            // Once 30s elapses and Core recovers, next probe restores reachable automatically.
            nowMs.addAndGet(15_000L);
            healthy.set(true);
            loop.tick(callbacks);
            assertEquals(HeartbeatLoop.FAIL_DEMOTE_THRESHOLD + 1, hits.get());
            assertTrue(reachable.get(), "successful probe must restore reachable=true");
            assertEquals(0L, loop.nextProbeMs, "recovery must clear backoff");
        } finally {
            loop.stop();
            peer.stop(0);
        }
    }

    private static JsonObject undoRow(String type, String undoId, int x, int y, int z) {
        JsonObject row = new JsonObject();
        row.addProperty("type", type);
        row.addProperty("undo_id", undoId);
        JsonArray pos = new JsonArray();
        pos.add(x); pos.add(y); pos.add(z);
        row.add("pos", pos);
        return row;
    }
}
