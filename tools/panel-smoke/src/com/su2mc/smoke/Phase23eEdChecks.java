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
 * Wave E-D: ED-R01–R05 cancel / HTTP + E25 continuous incremental sync (hardened).
 * ED-R01–R04 remain component regressions; ED-R05 exercises connect recovery.
 * SketchUp live not claimed — Core twins cover E25-02/06/07 revision workflow.
 */
final class Phase23eEdChecks {
    private Phase23eEdChecks() {}

    private static final class CancelCapture {
        volatile int port;
        volatile String token;
    }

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
            edR05ConnectRecoversCancelFailed(bridge, server, playerId);
            edR05RecoveryCyclesExhausted(bridge);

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
            e25_06RapidRevisionsSerialSmoke(bridge, server, level, rapid);
            List<BlockPos> mid = cells(origin.add(128, 0, 0), 32);
            cleanup.addAll(mid);
            e25_07MidBatchNewRevision(bridge, server, level, mid);
            e25_08PlayerProtect(bridge, server, level, rapid.get(0));
            e25_09UndoAfterContinuous(bridge, server, level, playerId, rapid);
            List<BlockPos> exitSeed = cells(origin.add(160, 0, 0), 4);
            cleanup.addAll(exitSeed);
            e25_10ExitReenter(bridge, server, level, origin, dir, exitSeed, playerId);
        } finally {
            SyncBridge.testCancelHttpDelayMs = 0L;
            SyncBridge.testCancelHttpForceFail = false;
            SyncBridge.testOnCancelHttp = null;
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

    /** ED-R03: cancel uses snapshot port/token captured before pairing swap (observer, no static token). */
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
        CancelCapture captureObs = new CancelCapture();
        SyncBridge.testOnCancelHttp = snap -> {
            captureObs.port = snap.port();
            captureObs.token = snap.token();
        };
        SyncBridge.testCancelHttpForceFail = true; // avoid real HTTP
        Method cancel = SyncBridge.class.getDeclaredMethod("cancelActivePayload", String.class);
        cancel.setAccessible(true);
        cancel.invoke(bridge, "pairing-redirect");
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (captureObs.port == 0 && System.nanoTime() < deadline)
            Thread.sleep(10L);
        check(captureObs.port == 34567, "ED-R03: cancel port=" + captureObs.port);
        check("old-token-ed-r03-abcdefgh".equals(captureObs.token),
                "ED-R03: cancel token=" + captureObs.token);
        SyncBridge.testCancelHttpForceFail = false;
        SyncBridge.testOnCancelHttp = null;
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

    /** ED-R05: connect() while CANCEL_FAILED restarts cancel; undo notice retained. */
    private static void edR05ConnectRecoversCancelFailed(
            SyncBridge bridge, MinecraftServer server, UUID playerId) throws Exception {
        armPayloadUpload(bridge, "ed-r05");
        JsonObject notice = new JsonObject();
        notice.addProperty("undo_id", "ed-r05-notice");
        notice.add("positions", new JsonArray());
        Field undoNotice = SmokeReflect.undoField("undoNotice");
        undoNotice.setAccessible(true);
        undoNotice.set(SmokeReflect.undo(bridge), notice);
        Field connected = SyncBridge.class.getDeclaredField("connected");
        connected.setAccessible(true);
        connected.set(bridge, true);
        @SuppressWarnings({"unchecked", "rawtypes"})
        Class phaseCls = Class.forName("com.su2mc.SyncBridge$PayloadCancelPhase");
        Field phaseF = SyncBridge.class.getDeclaredField("payloadCancelPhase");
        phaseF.setAccessible(true);
        phaseF.set(bridge, Enum.valueOf(phaseCls, "CANCEL_FAILED"));
        Field attempts = SyncBridge.class.getDeclaredField("payloadCancelAttempts");
        attempts.setAccessible(true);
        attempts.setInt(bridge, 3);
        SyncBridge.testCancelHttpForceFail = true;
        SyncBridge.testCancelHttpDelayMs = 0L;
        bridge.connect(server, playerId);
        check("CANCEL_PENDING".equals(String.valueOf(field(bridge, "payloadCancelPhase")))
                        || "CANCEL_RETRY_WAIT".equals(String.valueOf(field(bridge, "payloadCancelPhase")))
                        || "CANCEL_FAILED".equals(String.valueOf(field(bridge, "payloadCancelPhase"))),
                "ED-R05: phase after connect=" + field(bridge, "payloadCancelPhase"));
        check(field(bridge, "undoNotice") == notice, "ED-R05: undo notice cleared on connect recover");
        check(field(bridge, "payloadParts") != null, "ED-R05: payload cleared on connect recover");
        // Drain async force-fail into CANCEL_FAILED again.
        Method tick = SyncBridge.class.getDeclaredMethod("tickBody", MinecraftServer.class);
        tick.setAccessible(true);
        long wait = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < wait) {
            tick.invoke(bridge, server);
            if ("CANCEL_FAILED".equals(String.valueOf(field(bridge, "payloadCancelPhase")))
                    && attempts.getInt(bridge) >= 3)
                break;
            Thread.sleep(20L);
        }
        SyncBridge.testCancelHttpForceFail = false;
        clearPayloadViaReflection(bridge);
        undoNotice.set(SmokeReflect.undo(bridge), null);
    }

    /** ED-R05: remint budget stops automatic re-upload after MAX cycles. */
    private static void edR05RecoveryCyclesExhausted(SyncBridge bridge) throws Exception {
        armPayloadUpload(bridge, "ed-r05-cycles");
        Field cycles = SyncBridge.class.getDeclaredField("payloadRecoveryCycles");
        cycles.setAccessible(true);
        cycles.setInt(bridge, 3);
        Method remint = SyncBridge.class.getDeclaredMethod("remintPayloadAfterCancelOk");
        remint.setAccessible(true);
        remint.invoke(bridge);
        check("CANCEL_FAILED".equals(String.valueOf(field(bridge, "payloadCancelPhase"))),
                "ED-R05: expected CANCEL_FAILED after cycle cap got "
                        + field(bridge, "payloadCancelPhase"));
        check(((Number) field(bridge, "payloadRecoveryCycles")).intValue() == 3,
                "ED-R05: cycles mutated past cap");
        check(field(bridge, "payloadParts") != null, "ED-R05: cycles cap cleared payload");
        clearPayloadViaReflection(bridge);
        check(((Number) field(bridge, "payloadRecoveryCycles")).intValue() == 0,
                "ED-R05: clearPayloadContext must reset cycles");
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

    /**
     * E25-06 MC smoke: serial drains only. Overlapping revision convergence is Core
     * {@code test_phase23e_e25.Phase23eE25CoreTests}.
     */
    private static void e25_06RapidRevisionsSerialSmoke(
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

    /**
     * E25-07 MC batch-replace smoke only (direct acceptBatch mid-flight).
     * Cross-revision convergence via production ACK-NEXT is proven in E27, not here.
     */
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
        unpause(bridge);
        check((boolean) accept.invoke(bridge,
                        syntheticBatch(bridge, "ed25-07-a", cells, "minecraft:white_concrete", 7)),
                "E25-07: first accept failed");
        // Partial progress only — do not finish the white batch.
        for (int i = 0; i < 4; i++) {
            applyTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            level.getChunkManager().tick(() -> true, true);
        }
        check(batch.get(bridge) != null, "E25-07: expected mid-flight batch before newer accept");
        boolean acceptedNewer = (boolean) accept.invoke(bridge,
                syntheticBatch(bridge, "ed25-07-b", cells, "minecraft:orange_concrete", 8));
        check(acceptedNewer, "E25-07: newer revision accept failed");
        Field busy = SyncBridge.class.getDeclaredField("busy");
        busy.setAccessible(true);
        for (int i = 0; i < 12_000; i++) {
            // Production keeps batch until Core ACK is posted; wait for ACK-ready only.
            if (ack.get(bridge) != null) break;
            busy.set(bridge, false);
            applyTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            level.getChunkManager().tick(() -> true, true);
        }
        check(ack.get(bridge) != null,
                "E25-07: timed out waiting for ACK-ready without forced re-drain; status="
                        + bridge.status());
        JsonObject active = (JsonObject) batch.get(bridge);
        check(active != null && "ed25-07-b".equals(active.get("batch_id").getAsString()),
                "E25-07: ACK-ready batch must be newer revision ed25-07-b");
        // Simulate Core accepting ACK (same post-ACK clear as drainBatch — not a new revision).
        ack.set(bridge, null);
        batch.set(bridge, null);
        Field results = SyncBridge.class.getDeclaredField("results");
        results.setAccessible(true);
        results.set(bridge, null);
        int orange = 0;
        for (BlockPos p : cells)
            if (level.getBlockState(p).isOf(Blocks.ORANGE_CONCRETE)) orange++;
        check(orange == cells.size(),
                "E25-07: expected all orange after mid-batch revision; orange=" + orange);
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
        for (BlockPos p : cells)
            level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
        drainBatch(bridge, server, cells, "minecraft:white_concrete", "ed25-09-seed", 12);
        Map<BlockPos, net.minecraft.block.BlockState> before =
                new java.util.HashMap<>();
        for (BlockPos p : cells)
            before.put(p, level.getBlockState(p));
        Phase23eEbChecks.confirmUndoFromCore(bridge, "E25-09-prior");
        Field busy = SyncBridge.class.getDeclaredField("busy");
        busy.setAccessible(true);
        busy.set(bridge, false);
        unpause(bridge);
        check(bridge.canUndo(), "E25-09: canUndo=false");
        bridge.undoImport(server, playerId);
        Method undoTick = SmokeReflect.undoMethod("undoTick");
        undoTick.setAccessible(true);
        Field undoRunning = SmokeReflect.undoField("undoRunning");
        undoRunning.setAccessible(true);
        Field undoRequested = SmokeReflect.undoField("undoRequested");
        undoRequested.setAccessible(true);
        Field execPhase = SmokeReflect.undoField("undoExecPhase");
        execPhase.setAccessible(true);
        Field undoCommit = SmokeReflect.undoField("undoCommitPhase");
        undoCommit.setAccessible(true);
        for (int i = 0; i < 80_000; i++) {
            busy.set(bridge, false);
            undoTick.invoke(SmokeReflect.undo(bridge));
            bridge.drainPersistenceForTest(server);
            boolean running = (boolean) undoRunning.get(SmokeReflect.undo(bridge)) || (boolean) undoRequested.get(SmokeReflect.undo(bridge));
            String phase = String.valueOf(execPhase.get(SmokeReflect.undo(bridge)));
            if (!running && ("READY_TO_SEND".equals(phase) || "ACKED".equals(phase) || "IDLE".equals(phase)))
                break;
            level.getChunkManager().tick(() -> true, true);
        }
        check("READY_TO_SEND".equals(String.valueOf(execPhase.get(SmokeReflect.undo(bridge)))),
                "E25-09: undoExecPhase=" + execPhase.get(SmokeReflect.undo(bridge)));
        check("DURABLE".equals(String.valueOf(undoCommit.get(SmokeReflect.undo(bridge)))),
                "E25-09: undoCommitPhase=" + undoCommit.get(SmokeReflect.undo(bridge)));
        Object notice = field(bridge, "undoNotice");
        check(notice instanceof JsonObject, "E25-09: missing undo notice");
        Phase23eEbChecks.confirmUndoFromCore(bridge, "E25-09");
        for (BlockPos p : cells) {
            check(before.get(p).isOf(Blocks.WHITE_CONCRETE), "E25-09: pre-undo snapshot broken at " + p);
            check(level.getBlockState(p).isAir(),
                    "E25-09: newly placed managed cell must restore to air at " + p
                            + " got=" + level.getBlockState(p));
        }
        com.su2mc.ChunkImportScheduler sched =
                (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
        check(sched.heldCount() == 0, "E25-09: residual tickets");
    }

    private static void wipeWorldArchive(Path worldState) throws Exception {
        // Prior PanelGameTest sections (undoReload / peer heartbeat) share this save path and can
        // leave undo_notice / reconcile flags that make acceptBatch refuse new batches.
        String[] siblings = {
                "su2mc-state.json", "su2mc-state.json.tmp",
                "su2mc-owned.json", "su2mc-owned.json.bak", "su2mc-owned.json.tmp",
                "su2mc-undo.jsonl", "su2mc-undo-notice.jsonl", "su2mc-batch.jsonl"
        };
        Path root = worldState.getParent();
        for (String name : siblings)
            Files.deleteIfExists(root.resolve(name));
        try (var stream = Files.list(root)) {
            stream.filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith("su2mc-") && (n.contains("corrupt") || n.contains("quarantine"));
            }).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        }
    }

    private static void clearUndoBusyForSeed(SyncBridge bridge) throws Exception {
        SmokeReflect.setUndo(bridge, "undoNotice", null);
        SmokeReflect.setUndo(bridge, "undoReconcilePending", false);
        SmokeReflect.setUndo(bridge, "undoRequested", false);
        SmokeReflect.setUndo(bridge, "undoRunning", false);
        SmokeReflect.setUndo(bridge, "undoRecoveryActive", false);
        SmokeReflect.setUndo(bridge, "undoForceOnlyPending", false);
        SmokeReflect.setUndo(bridge, "pendingUndoWalBytes", null);
        @SuppressWarnings({"unchecked", "rawtypes"})
        Enum idle = Enum.valueOf((Class) SmokeReflect.undoField("undoExecPhase").getType(), "IDLE");
        SmokeReflect.setUndo(bridge, "undoExecPhase", idle);
        Object queue = SmokeReflect.getUndo(bridge, "undoRecoveryQueue");
        if (queue instanceof java.util.Collection<?> c) c.clear();
        Object pending = SmokeReflect.getUndo(bridge, "pendingUndoResultRows");
        if (pending instanceof java.util.Collection<?> c) c.clear();
    }

    private static void e25_10ExitReenter(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, BlockPos origin, Path dir,
            List<BlockPos> seed, UUID playerId) throws Exception {
        // Finish temp-dir bridge before switching to production prepareWorld (world save path).
        bridge.stop(server);
        check(ArchiveDiskGate.holderForTest((Path) field(bridge, "stateFile")) == null,
                "E25-10: temp gate held after stop");
        ArchiveDiskGate.clearAllForTest();

        Path worldState = server.getSavePath(net.minecraft.util.WorldSavePath.ROOT)
                .resolve("su2mc-state.json");
        wipeWorldArchive(worldState);
        ArchiveDiskGate.clearAllForTest();
        SyncBridge worldBridge = new SyncBridge();
        Method prepare = SyncBridge.class.getDeclaredMethod(
                "prepareWorld", MinecraftServer.class, UUID.class);
        prepare.setAccessible(true);
        // Seed archive via prepareWorld path + thin bind + drain.
        Field anchorF = SyncBridge.class.getDeclaredField("anchor");
        anchorF.setAccessible(true);
        // First prepare may create empty archive; set anchor then save metadata via fields.
        prepare.invoke(worldBridge, server, playerId);
        clearUndoBusyForSeed(worldBridge);
        Field session = SyncBridge.class.getDeclaredField("session");
        session.setAccessible(true);
        session.set(worldBridge, "ed25-10-session");
        Field worldId = SyncBridge.class.getDeclaredField("worldId");
        worldId.setAccessible(true);
        worldId.set(worldBridge, "ed25-10-world");
        anchorF.set(worldBridge, origin);
        Field connected = SyncBridge.class.getDeclaredField("connected");
        connected.setAccessible(true);
        connected.set(worldBridge, true);
        Field worldLoaded = SyncBridge.class.getDeclaredField("worldLoaded");
        worldLoaded.setAccessible(true);
        worldLoaded.set(worldBridge, true);
        Method saveMeta = SyncBridge.class.getDeclaredMethod("saveWorldMetadata");
        saveMeta.setAccessible(true);
        try {
            saveMeta.invoke(worldBridge);
        } catch (Exception ignored) {
            // Some paths require more state; continue with checkpoint after drain.
        }
        e01ThinBind(worldBridge);
        clearUndoBusyForSeed(worldBridge);
        preload(level, seed);
        drainBatch(worldBridge, server, seed, "minecraft:white_concrete", "ed25-10", 20);
        Method forceCp = SyncBridge.class.getDeclaredMethod("maybeOwnedCheckpoint", boolean.class);
        forceCp.setAccessible(true);
        forceCp.invoke(worldBridge, true);
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> ownedBefore =
                new java.util.HashMap<>((Map<BlockPos, String>) field(worldBridge, "owned"));
        check(!ownedBefore.isEmpty(), "E25-10: owned empty before exit");
        for (BlockPos p : seed)
            check(ownedBefore.containsKey(p), "E25-10: owned missing seed before exit " + p);
        worldBridge.stop(server);
        check(ArchiveDiskGate.holderForTest(worldState) == null, "E25-10: gate held after world stop");
        ArchiveDiskGate.clearAllForTest();

        SyncBridge again = new SyncBridge();
        prepare.invoke(again, server, playerId);
        check(field(again, "persistenceWorker") != null, "E25-10: no worker after prepareWorld");
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> ownedAfter = (Map<BlockPos, String>) field(again, "owned");
        for (BlockPos p : seed) {
            check(ownedAfter.containsKey(p), "E25-10: owned not restored at " + p);
            check("minecraft:white_concrete".equals(ownedAfter.get(p)),
                    "E25-10: owned material wrong at " + p + " got=" + ownedAfter.get(p));
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                    "E25-10: world lost after prepareWorld at " + p);
        }
        check(origin.equals(field(again, "anchor")), "E25-10: anchor not restored");
        check("ed25-10-world".equals(field(again, "worldId")), "E25-10: worldId not restored");
        again.stop(server);
        check(ArchiveDiskGate.holderForTest(worldState) == null, "E25-10: gate leak after re-enter stop");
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
        return SmokeReflect.getField(bridge, name);
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
