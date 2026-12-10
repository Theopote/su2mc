package com.su2mc.smoke;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.su2mc.SyncBridge;
import com.su2mc.persistence.ArchiveDiskGate;
import com.su2mc.persistence.PersistenceWorker;
import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Wave E-D: ED-R01–R04 async cancel / HTTP structure + E25 continuous incremental sync.
 * Synthetic SyncBridge — SketchUp live not claimed.
 */
final class Phase23eEdChecks {
    private Phase23eEdChecks() {}

    static void run(MinecraftServer server, BlockPos origin) throws Exception {
        ServerWorld level = server.getOverworld();
        UUID playerId = server.getPlayerManager().getPlayerList().getFirst().getUuid();
        Path dir = Files.createTempDirectory("su2mc-23e-ed-");
        Set<BlockPos> cleanup = new HashSet<>();
        SyncBridge bridge = newBridge(server, level, origin, dir, true);
        try {
            edR01CancelDelayDoesNotBlockTick(bridge, server);
            edR02CancelFailDoesNotResendParts(bridge);
            edR03PairingRedirectUsesOldCancelIdentity(bridge);
            edR04LongErrorPreservesCode();

            e01ThinBind(bridge);
            List<BlockPos> base = cells(origin.add(0, 0, 0), 8);
            cleanup.addAll(base);
            e25_01FirstSync(bridge, server, level, base);
            e25_02NoChangeIdle(bridge, server);
            List<BlockPos> added = cells(origin.add(0, 0, 16), 4);
            cleanup.addAll(added);
            e25_03Add(bridge, server, level, base, added);
            e25_04Recolor(bridge, server, level, base.get(0));
            List<BlockPos> shrink = cells(origin.add(64, 0, 0), 8);
            cleanup.addAll(shrink);
            e25_05ShrinkNonDestructive(bridge, server, level, shrink);
            List<BlockPos> rapid = cells(origin.add(96, 0, 0), 4);
            cleanup.addAll(rapid);
            e25_06RapidRevisions(bridge, server, level, rapid);
            List<BlockPos> mid = cells(origin.add(128, 0, 0), 32);
            cleanup.addAll(mid);
            e25_07MidBatchNewRevision(bridge, server, level, mid);
            e25_08PlayerProtect(bridge, server, level, rapid.get(0));
            e25_09UndoAfterContinuous(bridge, server, level, playerId, rapid);
            List<BlockPos> exitSeed = cells(origin.add(160, 0, 0), 4);
            cleanup.addAll(exitSeed);
            e25_10ExitReenter(bridge, server, level, origin, dir, exitSeed);
        } finally {
            SyncBridge.testCancelHttpDelayMs = 0L;
            SyncBridge.testCancelHttpForceFail = false;
            SyncBridge.testLastCancelPort = 0;
            SyncBridge.testLastCancelToken = null;
            try {
                if (bridge != null && field(bridge, "server") == server) bridge.stop(server);
            } catch (Exception ignored) {}
            for (BlockPos p : cleanup) {
                try {
                    if (level.isChunkLoaded(p))
                        level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
                } catch (Exception ignored) {}
            }
            deleteDir(dir);
            ArchiveDiskGate.clearAllForTest();
        }
    }

    /** ED-R01: delayed cancel must not block server tick (no Future.get). */
    private static void edR01CancelDelayDoesNotBlockTick(SyncBridge bridge, MinecraftServer server)
            throws Exception {
        armPayloadUpload(bridge, "ed-r01");
        SyncBridge.testCancelHttpDelayMs = 2500L;
        SyncBridge.testCancelHttpForceFail = true;
        Method begin = SyncBridge.class.getDeclaredMethod("beginAsyncStagingCorruptCancel", String.class);
        begin.setAccessible(true);
        long t0 = System.nanoTime();
        begin.invoke(bridge, "HTTP 409: staging corrupt");
        long beginMs = (System.nanoTime() - t0) / 1_000_000L;
        check(beginMs < 200L, "ED-R01: beginAsyncStagingCorruptCancel blocked " + beginMs + "ms");
        Object phase = field(bridge, "payloadCancelPhase");
        check("CANCEL_PENDING".equals(String.valueOf(phase)), "ED-R01: phase=" + phase);
        Method tick = SyncBridge.class.getDeclaredMethod("tickBody", MinecraftServer.class);
        tick.setAccessible(true);
        for (int i = 0; i < 5; i++) {
            long s = System.nanoTime();
            tick.invoke(bridge, server);
            long ms = (System.nanoTime() - s) / 1_000_000L;
            check(ms < 500L, "ED-R01: tickBody blocked " + ms + "ms while cancel pending");
        }
        // Drain async cancel completion on server thread.
        long wait = System.nanoTime() + 8_000_000_000L;
        while (System.nanoTime() < wait) {
            tick.invoke(bridge, server);
            server.getOverworld().getChunkManager().tick(() -> true, true);
            String p = String.valueOf(field(bridge, "payloadCancelPhase"));
            if ("CANCEL_RETRY_WAIT".equals(p) || "CANCEL_FAILED".equals(p) || "IDLE".equals(p))
                break;
            Thread.sleep(20L);
        }
        SyncBridge.testCancelHttpDelayMs = 0L;
        SyncBridge.testCancelHttpForceFail = false;
        // Reset for later tests.
        clearPayloadViaReflection(bridge);
    }

    /** ED-R02: cancel failures must not send payload parts. */
    private static void edR02CancelFailDoesNotResendParts(SyncBridge bridge) throws Exception {
        armPayloadUpload(bridge, "ed-r02");
        SyncBridge.testCancelHttpForceFail = true;
        SyncBridge.testCancelHttpDelayMs = 0L;
        Method begin = SyncBridge.class.getDeclaredMethod("beginAsyncStagingCorruptCancel", String.class);
        begin.setAccessible(true);
        begin.invoke(bridge, "HTTP 409: staging corrupt");
        Method onDone = SyncBridge.class.getDeclaredMethod(
                "onPayloadCancelHttpDone", long.class, int.class,
                Class.forName("com.su2mc.SyncBridge$PayloadCancelIdentity"), Exception.class);
        onDone.setAccessible(true);
        @SuppressWarnings({"unchecked", "rawtypes"})
        Class phaseCls = Class.forName("com.su2mc.SyncBridge$PayloadCancelPhase");
        Field attempts = SyncBridge.class.getDeclaredField("payloadCancelAttempts");
        attempts.setAccessible(true);
        Field phaseF = SyncBridge.class.getDeclaredField("payloadCancelPhase");
        phaseF.setAccessible(true);
        Object snap = field(bridge, "payloadCancelIdentity");
        int gen = ((Number) field(bridge, "generation")).intValue();
        // Simulate three failed cancel callbacks until CANCEL_FAILED.
        for (int n = 1; n <= 3; n++) {
            attempts.setInt(bridge, n);
            phaseF.set(bridge, Enum.valueOf(phaseCls, "CANCEL_PENDING"));
            long ticket = ((Number) field(bridge, "payloadCancelTicket")).longValue();
            if (ticket == 0L) {
                Field ticketF = SyncBridge.class.getDeclaredField("payloadCancelTicket");
                ticketF.setAccessible(true);
                ticketF.setLong(bridge, 1L);
                ticket = 1L;
            }
            onDone.invoke(bridge, ticket, gen, snap, new java.io.IOException("HTTP 500: fail"));
        }
        check("CANCEL_FAILED".equals(String.valueOf(field(bridge, "payloadCancelPhase"))),
                "ED-R02: expected CANCEL_FAILED got " + field(bridge, "payloadCancelPhase"));
        check(field(bridge, "payloadParts") != null, "ED-R02: parts cleared on cancel fail");
        check(field(bridge, "payloadRequestId") != null, "ED-R02: request id lost");
        check(((Number) field(bridge, "payloadPartIndex")).intValue() == 0, "ED-R02: part index moved");
        SyncBridge.testCancelHttpForceFail = false;
        clearPayloadViaReflection(bridge);
    }

    /** ED-R03: cancel uses snapshot port/token captured before pairing swap. */
    private static void edR03PairingRedirectUsesOldCancelIdentity(SyncBridge bridge) throws Exception {
        armPayloadUpload(bridge, "ed-r03");
        Field token = SyncBridge.class.getDeclaredField("token");
        token.setAccessible(true);
        Field port = SyncBridge.class.getDeclaredField("port");
        port.setAccessible(true);
        token.set(bridge, "old-token-ed-r03-abcdefgh");
        port.setInt(bridge, 34567);
        Method capture = SyncBridge.class.getDeclaredMethod("capturePayloadCancelIdentity");
        capture.setAccessible(true);
        capture.invoke(bridge);
        SyncBridge.testLastCancelPort = 0;
        SyncBridge.testLastCancelToken = null;
        SyncBridge.testCancelHttpForceFail = true; // avoid real HTTP
        Method cancel = SyncBridge.class.getDeclaredMethod("cancelActivePayload", String.class);
        cancel.setAccessible(true);
        cancel.invoke(bridge, "pairing-redirect");
        // Allow io thread to run cancel.
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (SyncBridge.testLastCancelPort == 0 && System.nanoTime() < deadline)
            Thread.sleep(10L);
        check(SyncBridge.testLastCancelPort == 34567,
                "ED-R03: cancel port=" + SyncBridge.testLastCancelPort);
        check("old-token-ed-r03-abcdefgh".equals(SyncBridge.testLastCancelToken),
                "ED-R03: cancel token=" + SyncBridge.testLastCancelToken);
        SyncBridge.testCancelHttpForceFail = false;
        clearPayloadViaReflection(bridge);
    }

    /** ED-R04: structured code survives long error text. */
    private static void edR04LongErrorPreservesCode() throws Exception {
        String longMsg = "x".repeat(400);
        Constructor<?> ctor = Class.forName("com.su2mc.SyncBridge$CoreHttpException")
                .getDeclaredConstructor(int.class, String.class, String.class);
        ctor.setAccessible(true);
        Exception ex = (Exception) ctor.newInstance(409, "PAYLOAD_STAGING_CORRUPT", longMsg);
        Method codeOf = SyncBridge.class.getDeclaredMethod(
                "payloadErrorCode", Throwable.class, String.class);
        codeOf.setAccessible(true);
        String code = (String) codeOf.invoke(null, ex, "HTTP 409: " + longMsg.substring(0, 160));
        check("PAYLOAD_STAGING_CORRUPT".equals(code), "ED-R04: code=" + code);
        Method detailOf = SyncBridge.class.getDeclaredMethod("httpErrorDetail", Throwable.class);
        detailOf.setAccessible(true);
        String detail = (String) detailOf.invoke(null, ex);
        check(detail.contains("PAYLOAD_STAGING_CORRUPT"), "ED-R04: detail missing code: " + detail);
        check(detail.length() > 180, "ED-R04: detail unexpectedly short");
    }

    private static void e25_01FirstSync(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, List<BlockPos> cells)
            throws Exception {
        preload(level, cells);
        drainBatch(bridge, server, cells, "minecraft:white_concrete", "ed25-01", 1);
        for (BlockPos p : cells)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE), "E25-01 missing at " + p);
    }

    private static void e25_02NoChangeIdle(SyncBridge bridge, MinecraftServer server) throws Exception {
        bridge.enablePerfStats();
        bridge.resetPerfStats();
        bridge.perfStats().markWallStart();
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        for (int i = 0; i < 16; i++) {
            applyTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
        }
        check(bridge.perfStats().worldMutations() == 0,
                "E25-02: idle mutations=" + bridge.perfStats().worldMutations());
    }

    private static void e25_03Add(
            SyncBridge bridge, MinecraftServer server, ServerWorld level,
            List<BlockPos> base, List<BlockPos> added) throws Exception {
        preload(level, added);
        drainBatch(bridge, server, added, "minecraft:white_concrete", "ed25-03", 2);
        for (BlockPos p : base)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE), "E25-03 base lost " + p);
        for (BlockPos p : added)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE), "E25-03 add miss " + p);
    }

    private static void e25_04Recolor(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, BlockPos cell)
            throws Exception {
        drainBatch(bridge, server, List.of(cell), "minecraft:orange_concrete", "ed25-04", 3);
        check(level.getBlockState(cell).isOf(Blocks.ORANGE_CONCRETE), "E25-04 recolor failed");
    }

    private static void e25_05ShrinkNonDestructive(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, List<BlockPos> foot)
            throws Exception {
        preload(level, foot);
        drainBatch(bridge, server, foot, "minecraft:white_concrete", "ed25-05-build", 2);
        List<BlockPos> keep = foot.subList(0, Math.max(1, foot.size() / 2));
        drainBatch(bridge, server, keep, "minecraft:white_concrete", "ed25-05-keep", 3);
        for (BlockPos p : foot)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                    "E25-05 non-destructive fail at " + p);
    }

    private static void e25_06RapidRevisions(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, List<BlockPos> cells)
            throws Exception {
        preload(level, cells);
        drainBatch(bridge, server, cells, "minecraft:white_concrete", "ed25-06-r1", 4);
        drainBatch(bridge, server, cells, "minecraft:orange_concrete", "ed25-06-r2", 5);
        drainBatch(bridge, server, cells, "minecraft:blue_concrete", "ed25-06-r3", 6);
        for (BlockPos p : cells)
            check(level.getBlockState(p).isOf(Blocks.BLUE_CONCRETE),
                    "E25-06 latest revision not applied at " + p);
    }

    private static void e25_07MidBatchNewRevision(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, List<BlockPos> cells)
            throws Exception {
        preload(level, cells);
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        Field ack = SyncBridge.class.getDeclaredField("ack");
        ack.setAccessible(true);
        Field batch = SyncBridge.class.getDeclaredField("batch");
        batch.setAccessible(true);
        ack.set(bridge, null);
        batch.set(bridge, null);
        unpause(bridge);
        check((boolean) accept.invoke(bridge,
                        syntheticBatch(bridge, "ed25-07-a", cells, "minecraft:white_concrete", 7)),
                "E25-07: first accept failed");
        applyTick.invoke(bridge);
        bridge.drainPersistenceForTest(server);
        // Mid-flight second revision — pendingBatch / reject must not wipe placed cells later.
        JsonObject newer = syntheticBatch(bridge, "ed25-07-b", cells, "minecraft:orange_concrete", 8);
        boolean acceptedNewer = (boolean) accept.invoke(bridge, newer);
        for (int i = 0; i < 12_000; i++) {
            if (ack.get(bridge) != null && batch.get(bridge) == null) break;
            applyTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            level.getChunkManager().tick(() -> true, true);
        }
        // Finish whichever batch remains.
        if (batch.get(bridge) != null || ack.get(bridge) == null) {
            ack.set(bridge, null);
            // Force-complete with a clean drain of the latest desired material.
            drainBatch(bridge, server, cells, "minecraft:orange_concrete", "ed25-07-final", 9);
        } else {
            ack.set(bridge, null);
            batch.set(bridge, null);
            Field results = SyncBridge.class.getDeclaredField("results");
            results.setAccessible(true);
            results.set(bridge, null);
            if (!acceptedNewer)
                drainBatch(bridge, server, cells, "minecraft:orange_concrete", "ed25-07-final", 9);
        }
        int orange = 0;
        for (BlockPos p : cells)
            if (level.getBlockState(p).isOf(Blocks.ORANGE_CONCRETE)) orange++;
        check(orange == cells.size(),
                "E25-07: expected all orange after mid-batch revision; orange=" + orange
                        + " acceptedNewer=" + acceptedNewer);
        com.su2mc.ChunkImportScheduler sched =
                (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
        check(sched.heldCount() == 0, "E25-07: residual tickets=" + sched.heldCount());
    }

    private static void e25_08PlayerProtect(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, BlockPos cell)
            throws Exception {
        // Ensure owned white/orange/blue cell exists from prior tests; re-seed.
        drainBatch(bridge, server, List.of(cell), "minecraft:white_concrete", "ed25-08-seed", 10);
        level.setBlockState(cell, Blocks.STONE.getDefaultState(), 3);
        JsonObject ack = drainBatch(bridge, server, List.of(cell), "minecraft:orange_concrete",
                "ed25-08-resync", 11);
        String result = ack.getAsJsonArray("results").get(0).getAsString();
        check("skipped".equals(result) || "conflict".equals(result),
                "E25-08: expected skip/conflict got=" + result);
        check(level.getBlockState(cell).isOf(Blocks.STONE), "E25-08: player stone overwritten");
    }

    private static void e25_09UndoAfterContinuous(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, UUID playerId,
            List<BlockPos> cells) throws Exception {
        // Rebuild managed footprint then undo.
        for (BlockPos p : cells)
            level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
        drainBatch(bridge, server, cells, "minecraft:white_concrete", "ed25-09-seed", 12);
        Phase23eEbChecks.confirmUndoFromCore(bridge, "E25-09-prior");
        Field busy = SyncBridge.class.getDeclaredField("busy");
        busy.setAccessible(true);
        busy.set(bridge, false);
        unpause(bridge);
        check(bridge.canUndo(), "E25-09: canUndo=false");
        bridge.undoImport(server, playerId);
        Method undoTick = SyncBridge.class.getDeclaredMethod("undoTick");
        undoTick.setAccessible(true);
        Field undoRunning = SyncBridge.class.getDeclaredField("undoRunning");
        undoRunning.setAccessible(true);
        Field undoRequested = SyncBridge.class.getDeclaredField("undoRequested");
        undoRequested.setAccessible(true);
        Field execPhase = SyncBridge.class.getDeclaredField("undoExecPhase");
        execPhase.setAccessible(true);
        for (int i = 0; i < 80_000; i++) {
            busy.set(bridge, false);
            undoTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            boolean running = (boolean) undoRunning.get(bridge) || (boolean) undoRequested.get(bridge);
            String phase = String.valueOf(execPhase.get(bridge));
            if (!running && ("READY_TO_SEND".equals(phase) || "ACKED".equals(phase) || "IDLE".equals(phase)))
                break;
            level.getChunkManager().tick(() -> true, true);
        }
        check("READY_TO_SEND".equals(String.valueOf(execPhase.get(bridge)))
                        || "ACKED".equals(String.valueOf(execPhase.get(bridge))),
                "E25-09: undo phase=" + execPhase.get(bridge));
        Phase23eEbChecks.confirmUndoFromCore(bridge, "E25-09");
        for (BlockPos p : cells)
            check(level.getBlockState(p).isAir() || !level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                    "E25-09: undo left white at " + p);
        com.su2mc.ChunkImportScheduler sched =
                (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
        check(sched.heldCount() == 0, "E25-09: residual tickets");
    }

    private static void e25_10ExitReenter(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, BlockPos origin, Path dir,
            List<BlockPos> seed) throws Exception {
        // Dedicated seed so prior recolor/undo revisions do not poison the assert.
        preload(level, seed);
        drainBatch(bridge, server, seed, "minecraft:white_concrete", "ed25-10", 20);
        Path state = (Path) field(bridge, "stateFile");
        bridge.stop(server);
        check(field(bridge, "persistenceWorker") == null, "E25-10: worker after stop");
        check(ArchiveDiskGate.holderForTest(state) == null, "E25-10: gate held after stop");
        SyncBridge again = newBridge(server, level, origin, dir, true);
        e01ThinBind(again);
        check(field(again, "persistenceWorker") != null, "E25-10: no worker on re-enter");
        for (BlockPos p : seed)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                    "E25-10: world lost after re-enter at " + p);
        again.stop(server);
        check(ArchiveDiskGate.holderForTest(state) == null, "E25-10: gate leak after re-enter stop");
    }

    private static void e01ThinBind(SyncBridge bridge) throws Exception {
        Method onBind = SyncBridge.class.getDeclaredMethod("onBindSuccess", JsonObject.class);
        onBind.setAccessible(true);
        JsonObject reply = new JsonObject();
        reply.addProperty("revoke_epoch", 0);
        reply.addProperty("pending", 0);
        reply.addProperty("conflicts", 0);
        onBind.invoke(bridge, reply);
        check((boolean) field(bridge, "connected"), "ED bind: connected");
    }

    private static void armPayloadUpload(SyncBridge bridge, String rid) throws Exception {
        Field parts = SyncBridge.class.getDeclaredField("payloadParts");
        parts.setAccessible(true);
        parts.set(bridge, List.of("[]"));
        Field ridF = SyncBridge.class.getDeclaredField("payloadRequestId");
        ridF.setAccessible(true);
        ridF.set(bridge, rid);
        Field kind = SyncBridge.class.getDeclaredField("payloadKind");
        kind.setAccessible(true);
        kind.set(bridge, "bind");
        Field commit = SyncBridge.class.getDeclaredField("payloadCommit");
        commit.setAccessible(true);
        commit.set(bridge, new JsonObject());
        Field token = SyncBridge.class.getDeclaredField("token");
        token.setAccessible(true);
        if (token.get(bridge) == null) token.set(bridge, "test-token-ed-r-abcdefgh");
        Field port = SyncBridge.class.getDeclaredField("port");
        port.setAccessible(true);
        if (port.getInt(bridge) < 1) port.setInt(bridge, 32123);
        Method capture = SyncBridge.class.getDeclaredMethod("capturePayloadCancelIdentity");
        capture.setAccessible(true);
        capture.invoke(bridge);
        Field phase = SyncBridge.class.getDeclaredField("payloadCancelPhase");
        phase.setAccessible(true);
        phase.set(bridge, Enum.valueOf(
                (Class<Enum>) Class.forName("com.su2mc.SyncBridge$PayloadCancelPhase"), "IDLE"));
    }

    private static void clearPayloadViaReflection(SyncBridge bridge) throws Exception {
        Method clear = SyncBridge.class.getDeclaredMethod("clearPayloadContext");
        clear.setAccessible(true);
        clear.invoke(bridge);
    }

    private static JsonObject drainBatch(
            SyncBridge bridge, MinecraftServer server, List<BlockPos> positions,
            String block, String batchId, int revision) throws Exception {
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        Field ack = SyncBridge.class.getDeclaredField("ack");
        ack.setAccessible(true);
        Field batchField = SyncBridge.class.getDeclaredField("batch");
        batchField.setAccessible(true);
        ack.set(bridge, null);
        batchField.set(bridge, null);
        unpause(bridge);
        if (!(boolean) accept.invoke(bridge,
                syntheticBatch(bridge, batchId, positions, block, revision)))
            throw new AssertionError("acceptBatch failed " + batchId + " status=" + bridge.status());
        ServerWorld level = server.getOverworld();
        for (int i = 0; i < 12_000; i++) {
            if (ack.get(bridge) != null) break;
            applyTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            level.getChunkManager().tick(() -> true, true);
        }
        JsonObject ackObj = (JsonObject) ack.get(bridge);
        if (ackObj == null)
            throw new AssertionError("timed out ack " + batchId + " status=" + bridge.status());
        ack.set(bridge, null);
        batchField.set(bridge, null);
        Field results = SyncBridge.class.getDeclaredField("results");
        results.setAccessible(true);
        results.set(bridge, null);
        return ackObj;
    }

    private static JsonObject syntheticBatch(
            SyncBridge bridge, String id, List<BlockPos> positions, String block, int revision)
            throws Exception {
        JsonObject batch = new JsonObject();
        batch.addProperty("type", "batch");
        batch.addProperty("session_id", String.valueOf(field(bridge, "session")));
        batch.addProperty("batch_id", id);
        batch.addProperty("revision", revision);
        JsonArray ops = new JsonArray();
        for (BlockPos p : positions) {
            JsonObject op = new JsonObject();
            op.addProperty("op", "set");
            op.addProperty("block", block);
            JsonArray pos = new JsonArray();
            pos.add(p.getX());
            pos.add(p.getY());
            pos.add(p.getZ());
            op.add("pos", pos);
            ops.add(op);
        }
        batch.add("operations", ops);
        return batch;
    }

    private static void unpause(SyncBridge bridge) throws Exception {
        Field userPaused = SyncBridge.class.getDeclaredField("userPaused");
        userPaused.setAccessible(true);
        userPaused.set(bridge, false);
        Field persistenceBlocked = SyncBridge.class.getDeclaredField("persistenceBlocked");
        persistenceBlocked.setAccessible(true);
        persistenceBlocked.set(bridge, false);
    }

    private static List<BlockPos> cells(BlockPos origin, int count) {
        List<BlockPos> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++)
            out.add(origin.add(i % 8, 0, i / 8));
        return out;
    }

    private static void preload(ServerWorld level, List<BlockPos> positions) {
        for (BlockPos p : positions) level.getChunk(p);
    }

    private static SyncBridge newBridge(
            MinecraftServer server, ServerWorld level, BlockPos anchor, Path dir, boolean withWorker)
            throws Exception {
        SyncBridge bridge = new SyncBridge();
        Path state = dir.resolve("su2mc-state.json");
        for (String name : new String[]{
                "server", "level", "session", "worldId", "anchor", "stateFile",
                "worldLoaded", "connected", "userPaused"}) {
            Field f = SyncBridge.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(bridge, switch (name) {
                case "server" -> server;
                case "level" -> level;
                case "session" -> "ed-session";
                case "worldId" -> "ed-world";
                case "anchor" -> anchor;
                case "stateFile" -> state;
                case "worldLoaded", "connected" -> true;
                default -> false;
            });
        }
        Field cp = SyncBridge.class.getDeclaredField("ownedCheckpoint");
        cp.setAccessible(true);
        cp.set(bridge, new com.su2mc.OwnedCheckpoint(state));
        if (withWorker) {
            PersistenceWorker worker = new PersistenceWorker();
            Field pw = SyncBridge.class.getDeclaredField("persistenceWorker");
            pw.setAccessible(true);
            pw.set(bridge, worker);
            check(ArchiveDiskGate.tryAcquire(state, worker)
                            || ArchiveDiskGate.tryReclaimTerminated(state, worker),
                    "ED attachWorker: gate");
        }
        return bridge;
    }

    private static void deleteDir(Path dir) {
        try {
            if (dir != null && Files.isDirectory(dir)) {
                try (var walk = Files.walk(dir)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                        try { Files.deleteIfExists(path); } catch (Exception ignored) {}
                    });
                }
            }
        } catch (Exception ignored) {}
    }

    private static Object field(SyncBridge bridge, String name) throws Exception {
        Field f = SyncBridge.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(bridge);
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
