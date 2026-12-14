package com.su2mc.smoke;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.su2mc.SyncBridge;
import com.su2mc.persistence.ArchiveDiskGate;
import com.su2mc.persistence.PersistenceContext;
import com.su2mc.persistence.PersistenceIoFault;
import com.su2mc.persistence.PersistenceTask;
import com.su2mc.persistence.PersistenceWorker;
import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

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
 * Phase 2.3e Wave E-C (E16–E24) — lifecycle & recovery acceptance.
 * Architecture frozen; IDs ≠ 2.3c.3 WAL.
 */
final class Phase23eEcChecks {
    private Phase23eEcChecks() {}

    static void run(MinecraftServer server, BlockPos origin) throws Exception {
        ServerWorld level = server.getOverworld();
        UUID playerId = server.getPlayerManager().getPlayerList().getFirst().getUuid();
        Set<BlockPos> cleanup = new HashSet<>();
        Path dirA = Files.createTempDirectory("su2mc-23e-ec-a-");
        Path dirB = Files.createTempDirectory("su2mc-23e-ec-b-");
        // Sync WAL first (EB-R03 / pause); attach Worker when exercising stop()/gate (E21+).
        SyncBridge bridge = newBridge(server, level, origin, dirA, "ec-session-a", "ec-world-a", false);
        try {
            e01ThinBind(bridge, server);
            ebR03SameRevisionMultiBatch(bridge, server, level, origin, cleanup, playerId);
            e16e17PauseResume(bridge, server, level, origin, cleanup);
            e18CreativePark(bridge, server, level, origin, cleanup);
            attachWorker(bridge);
            e21NormalExit(bridge, server, dirA);
            // Re-bind after stop for remaining checks on a fresh worker/gate.
            bridge = newBridge(server, level, origin, dirA, "ec-session-a", "ec-world-a", true);
            e01ThinBind(bridge, server);
            e22AbnormalExitWalRecover(bridge, server, level, origin, cleanup, dirA, playerId);
            e23MultiWorldIsolation(server, level, origin, cleanup, dirA, dirB, playerId);
            bridge = newBridge(server, level, origin, dirA, "ec-session-a", "ec-world-a", true);
            e01ThinBind(bridge, server);
            e24ExitDuringRecovery(bridge, server, level, origin, cleanup, dirA, playerId);
            ecR05WorkerTimeoutReenter(server, level, origin, dirA, dirB);
            bridge = newBridge(server, level, origin, dirA, "ed00-session", "ed00-world", true);
            e01ThinBind(bridge, server);
            ed00bPayloadSupersededClearsUpload(bridge);
        } finally {
            try {
                if (bridge != null) bridge.stop(server);
            } catch (Exception ignored) {
            }
            for (BlockPos p : cleanup) {
                try {
                    if (level.isChunkLoaded(p))
                        level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
                } catch (Exception ignored) {
                }
            }
            deleteDir(dirA);
            deleteDir(dirB);
            ArchiveDiskGate.clearAllForTest();
        }
    }

    /** Thin formal bind-success identity (P1-01 slice for E-C). */
    private static void e01ThinBind(SyncBridge bridge, MinecraftServer server) throws Exception {
        Field connected = SyncBridge.class.getDeclaredField("connected");
        connected.setAccessible(true);
        Method onBind = SyncBridge.class.getDeclaredMethod("onBindSuccess", JsonObject.class);
        onBind.setAccessible(true);
        JsonObject reply = new JsonObject();
        reply.addProperty("revoke_epoch", 0);
        reply.addProperty("pending", 0);
        reply.addProperty("conflicts", 0);
        onBind.invoke(bridge, reply);
        check((boolean) connected.get(bridge), "E-C bind: connected after onBindSuccess");
        check(server.getOverworld() != null, "E-C bind: overworld present");
    }

    /** EB-R03: same-revision batches grow one undo window; one undo clears all. */
    private static void ebR03SameRevisionMultiBatch(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, BlockPos origin,
            Set<BlockPos> cleanup, UUID playerId) throws Exception {
        List<BlockPos> a = cells(origin.add(180, 0, 0), 4);
        List<BlockPos> b = cells(origin.add(180, 0, 4), 4);
        List<BlockPos> c = cells(origin.add(180, 0, 8), 2);
        cleanup.addAll(a);
        cleanup.addAll(b);
        cleanup.addAll(c);
        preload(level, a);
        drainBatch(bridge, server, a, "minecraft:white_concrete", "ec-ebr03-a", 1);
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> ub = (Map<BlockPos, String>) field(bridge, "undoBlocks");
        check(ub.size() == 4, "EB-R03: after A size=" + ub.size());
        preload(level, b);
        drainBatch(bridge, server, b, "minecraft:white_concrete", "ec-ebr03-b", 1);
        check(ub.size() == 8, "EB-R03: after B size=" + ub.size());
        preload(level, c);
        drainBatch(bridge, server, c, "minecraft:white_concrete", "ec-ebr03-c", 1);
        check(ub.size() == 10, "EB-R03: after C size=" + ub.size());
        check("ec-session-a:1".equals(String.valueOf(field(bridge, "undoStamp"))),
                "EB-R03: stamp=" + field(bridge, "undoStamp"));
        // Reuse E-B drain helpers via local undo loop (confirm path).
        Phase23eEbChecks.confirmUndoFromCore(bridge, "EB-R03-prior");
        Field busy = SyncBridge.class.getDeclaredField("busy");
        busy.setAccessible(true);
        busy.set(bridge, false);
        Field ack = SyncBridge.class.getDeclaredField("ack");
        ack.setAccessible(true);
        ack.set(bridge, null);
        Field batchField = SyncBridge.class.getDeclaredField("batch");
        batchField.setAccessible(true);
        batchField.set(bridge, null);
        Field pendingCount = SyncBridge.class.getDeclaredField("pendingCount");
        pendingCount.setAccessible(true);
        pendingCount.set(bridge, 0);
        check(bridge.canUndo(), "EB-R03: canUndo=false");
        bridge.undoImport(server, playerId);
        Method undoTick = SmokeReflect.undoMethod("undoTick");
        undoTick.setAccessible(true);
        Field undoRunning = SmokeReflect.undoField("undoRunning");
        undoRunning.setAccessible(true);
        Field undoRequested = SmokeReflect.undoField("undoRequested");
        undoRequested.setAccessible(true);
        Field execPhase = SmokeReflect.undoField("undoExecPhase");
        execPhase.setAccessible(true);
        for (int i = 0; i < 40_000; i++) {
            busy.set(bridge, false);
            undoTick.invoke(SmokeReflect.undo(bridge));
            bridge.drainPersistenceForTest(server);
            Object ticket = field(bridge, "importChunk");
            if (ticket instanceof net.minecraft.util.math.ChunkPos chunk) {
                // Force-load even when the ticket future already completed — Fast Drain
                // can leave isChunkLoaded false after ticket churn.
                level.getChunk(chunk.x, chunk.z);
            }
            @SuppressWarnings("unchecked")
            List<Map.Entry<BlockPos, String>> active =
                    (List<Map.Entry<BlockPos, String>>) field(bridge, "undoActiveGroup");
            if (active != null) {
                for (Map.Entry<BlockPos, String> e : active)
                    level.getChunk(e.getKey());
            }
            boolean running = (boolean) undoRunning.get(SmokeReflect.undo(bridge)) || (boolean) undoRequested.get(SmokeReflect.undo(bridge));
            String phase = String.valueOf(execPhase.get(SmokeReflect.undo(bridge)));
            if (!running && !"PREPARE_PENDING".equals(phase) && !"WORLD_REMOVE_READY".equals(phase)
                    && !"RESULT_PENDING".equals(phase) && !"BEGIN_PENDING".equals(phase)
                    && !"COMMIT_PENDING".equals(phase))
                break;
            level.getChunkManager().tick(() -> true, true);
        }
        check(!(boolean) undoRunning.get(SmokeReflect.undo(bridge)) && !(boolean) undoRequested.get(SmokeReflect.undo(bridge)),
                "EB-R03: undo timed out phase=" + execPhase.get(SmokeReflect.undo(bridge)));
        check("READY_TO_SEND".equals(String.valueOf(execPhase.get(SmokeReflect.undo(bridge)))),
                "EB-R03: expected READY_TO_SEND");
        check("DURABLE".equals(String.valueOf(field(bridge, "undoCommitPhase"))),
                "EB-R03: expected DURABLE");
        Phase23eEbChecks.confirmUndoFromCore(bridge, "EB-R03");
        for (BlockPos p : a)
            check(level.getBlockState(p).isAir(), "EB-R03: A not cleared at " + p);
        for (BlockPos p : b)
            check(level.getBlockState(p).isAir(), "EB-R03: B not cleared at " + p);
        for (BlockPos p : c)
            check(level.getBlockState(p).isAir(), "EB-R03: C not cleared at " + p);
        check(ub.isEmpty(), "EB-R03: undoBlocks not empty");
    }

    /** E16/E17: pause mid-batch then resume same transaction to ACK. */
    private static void e16e17PauseResume(
            SyncBridge bridge, MinecraftServer server, ServerWorld level,
            BlockPos origin, Set<BlockPos> cleanup) throws Exception {
        List<BlockPos> cells = cells(origin.add(0, 0, 0), 96);
        cleanup.addAll(cells);
        preload(level, cells);
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        Field ack = SyncBridge.class.getDeclaredField("ack");
        ack.setAccessible(true);
        Field batchField = SyncBridge.class.getDeclaredField("batch");
        batchField.setAccessible(true);
        // undoImport leaves userPaused=true; continue so mid-batch pause is a true pause edge.
        Field userPaused = SyncBridge.class.getDeclaredField("userPaused");
        userPaused.setAccessible(true);
        userPaused.set(bridge, false);
        Field persistenceBlocked = SyncBridge.class.getDeclaredField("persistenceBlocked");
        persistenceBlocked.setAccessible(true);
        persistenceBlocked.set(bridge, false);
        ack.set(bridge, null);
        batchField.set(bridge, null);
        check((boolean) accept.invoke(bridge,
                        syntheticBatch(bridge, "ec-e16", cells, "minecraft:white_concrete", 2)),
                "E16: acceptBatch failed status=" + bridge.status());
        // One partial apply tick — leave remaining ops unfinished (2 ms budget / group 64).
        applyTick.invoke(bridge);
        bridge.drainPersistenceForTest(server);
        level.getChunkManager().tick(() -> true, true);
        check(batchField.get(bridge) != null, "E16: batch discarded before pause");
        check(ack.get(bridge) == null, "E16: unexpected early ACK before pause status=" + bridge.status());
        check(!bridge.userPaused(), "E16: already paused before mid-batch toggle");
        bridge.togglePause();
        check(bridge.userPaused(),
                "E16: userPaused after togglePause status=" + bridge.status()
                        + " notice=" + (field(bridge, "undoNotice") != null)
                        + " undoRunning=" + field(bridge, "undoRunning")
                        + " blocked=" + field(bridge, "persistenceBlocked"));
        com.su2mc.ChunkImportScheduler sched =
                (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
        check(sched.heldCount() == 0, "E16: tickets not released on pause held=" + sched.heldCount());
        check(batchField.get(bridge) != null, "E16: batch lost while paused");
        // E17 resume
        bridge.togglePause();
        check(!bridge.userPaused(), "E17: still paused after continue status=" + bridge.status());
        for (int i = 0; i < 8_000; i++) {
            if (ack.get(bridge) != null) break;
            applyTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            level.getChunkManager().tick(() -> true, true);
        }
        check(ack.get(bridge) != null, "E17: timed out waiting for ACK after resume");
        int placed = 0;
        for (BlockPos p : cells)
            if (level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE)) placed++;
        check(placed == cells.size(), "E17: placed=" + placed + " expected=" + cells.size());
        ack.set(bridge, null);
        batchField.set(bridge, null);
        Field results = SyncBridge.class.getDeclaredField("results");
        results.setAccessible(true);
        results.set(bridge, null);
    }

    /** E18: creative park releases tickets and preserves owned/anchor. */
    private static void e18CreativePark(
            SyncBridge bridge, MinecraftServer server, ServerWorld level,
            BlockPos origin, Set<BlockPos> cleanup) throws Exception {
        List<BlockPos> cells = cells(origin.add(64, 0, 0), 8);
        cleanup.addAll(cells);
        preload(level, cells);
        drainBatch(bridge, server, cells, "minecraft:white_concrete", "ec-e18", 2);
        BlockPos anchorBefore = bridge.referenceAnchor();
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        int ownedBefore = owned.size();
        Field connected = SyncBridge.class.getDeclaredField("connected");
        connected.setAccessible(true);
        connected.set(bridge, true);
        Method park = SyncBridge.class.getDeclaredMethod("parkForNonCreative");
        park.setAccessible(true);
        park.invoke(bridge);
        check((boolean) field(bridge, "creativeParked"), "E18: creativeParked false");
        check(!(boolean) connected.get(bridge), "E18: still connected while parked");
        com.su2mc.ChunkImportScheduler sched =
                (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
        check(sched.heldCount() == 0, "E18: tickets held while parked");
        check(owned.size() == ownedBefore, "E18: owned wiped on park");
        check(anchorBefore == null || anchorBefore.equals(bridge.referenceAnchor())
                        || field(bridge, "anchor") != null,
                "E18: anchor lost on park");
        Method resume = SyncBridge.class.getDeclaredMethod("resumeFromCreativePark");
        resume.setAccessible(true);
        resume.invoke(bridge);
        check(!(boolean) field(bridge, "creativeParked"), "E18: still parked after resume");
        check((boolean) field(bridge, "automaticConnect") || owned.size() == ownedBefore,
                "E18: resume did not restore connect intent / owned");
    }

    /** E21 / EC-R01 / EC-R02: normal exit frees worker + gate. */
    private static void e21NormalExit(SyncBridge bridge, MinecraftServer server, Path dir)
            throws Exception {
        Path state = (Path) field(bridge, "stateFile");
        PersistenceWorker before = (PersistenceWorker) field(bridge, "persistenceWorker");
        check(before != null, "E21: expected worker before stop");
        check(ArchiveDiskGate.holderForTest(state) == before
                        || ArchiveDiskGate.holderForTest(state) != null,
                "E21: gate not held before stop");
        com.su2mc.ChunkImportScheduler sched =
                (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
        bridge.stop(server);
        check(field(bridge, "persistenceWorker") == null, "E21: worker not null after stop");
        check(ArchiveDiskGate.holderForTest(state) == null, "E21/EC-R02: gate still held after stop");
        check(sched.heldCount() == 0, "E21: residual tickets after stop");
        // Gate must be reclaimable by a new worker (next world entry).
        PersistenceWorker next = new PersistenceWorker();
        check(ArchiveDiskGate.tryAcquire(state, next), "E21: could not reclaim gate after stop");
        ArchiveDiskGate.release(state, next);
        next.shutdownGracefully(1000);
    }

    /**
     * E22: stop mid-batch; re-enter same archive; recover without crash.
     * Thin matrix row — PREPARE/RESULT paths already covered by U-series.
     */
    private static void e22AbnormalExitWalRecover(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, BlockPos origin,
            Set<BlockPos> cleanup, Path dir, UUID playerId) throws Exception {
        List<BlockPos> cells = cells(origin.add(96, 0, 0), 16);
        cleanup.addAll(cells);
        preload(level, cells);
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        check((boolean) accept.invoke(bridge,
                        syntheticBatch(bridge, "ec-e22", cells, "minecraft:orange_concrete", 1)),
                "E22: acceptBatch failed");
        applyTick.invoke(bridge);
        bridge.drainPersistenceForTest(server);
        Path state = (Path) field(bridge, "stateFile");
        bridge.stop(server);
        check(ArchiveDiskGate.holderForTest(state) == null, "E22: gate held after mid-batch stop");
        // Re-enter same archive.
        SyncBridge again = newBridge(server, level, origin, dir, "ec-session-a", "ec-world-a", true);
        e01ThinBind(again, server);
        // Finish remaining / new batch safely.
        drainBatch(again, server, cells, "minecraft:orange_concrete", "ec-e22-recover", 2);
        int placed = 0;
        for (BlockPos p : cells)
            if (level.getBlockState(p).isOf(Blocks.ORANGE_CONCRETE)) placed++;
        check(placed == cells.size(), "E22: recover placed=" + placed);
        again.stop(server);
        check(ArchiveDiskGate.holderForTest(state) == null, "E22: gate leak after recover stop");
    }

    /** E23: world A → B → A without cross-archive gate/owned pollution. */
    private static void e23MultiWorldIsolation(
            MinecraftServer server, ServerWorld level, BlockPos origin, Set<BlockPos> cleanup,
            Path dirA, Path dirB, UUID playerId) throws Exception {
        List<BlockPos> aCells = cells(origin.add(128, 0, 0), 4);
        List<BlockPos> bCells = cells(origin.add(144, 0, 0), 4);
        cleanup.addAll(aCells);
        cleanup.addAll(bCells);
        SyncBridge a = newBridge(server, level, origin, dirA, "ec-session-a", "ec-world-a", true);
        e01ThinBind(a, server);
        preload(level, aCells);
        drainBatch(a, server, aCells, "minecraft:white_concrete", "ec-e23-a", 1);
        Path stateA = (Path) field(a, "stateFile");
        a.stop(server);
        check(ArchiveDiskGate.holderForTest(stateA) == null, "E23: A gate held after stop");

        SyncBridge b = newBridge(server, level, origin.add(16, 0, 0), dirB, "ec-session-b", "ec-world-b", true);
        e01ThinBind(b, server);
        preload(level, bCells);
        drainBatch(b, server, bCells, "minecraft:orange_concrete", "ec-e23-b", 1);
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> ownedB = (Map<BlockPos, String>) field(b, "owned");
        for (BlockPos p : aCells)
            check(!ownedB.containsKey(p), "E23: world B owned polluted with A at " + p);
        Path stateB = (Path) field(b, "stateFile");
        b.stop(server);
        check(ArchiveDiskGate.holderForTest(stateB) == null, "E23: B gate held after stop");

        SyncBridge a2 = newBridge(server, level, origin, dirA, "ec-session-a", "ec-world-a", true);
        e01ThinBind(a2, server);
        check(field(a2, "persistenceWorker") != null, "E23: A2 missing worker");
        // A cells still white in world (non-destructive); B bridge must not have claimed them.
        for (BlockPos p : aCells)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                    "E23: A footprint lost after B round-trip at " + p);
        a2.stop(server);
        check(ArchiveDiskGate.holderForTest(stateA) == null, "E23: A2 gate leak");
    }

    /** E24: stop during undo READY_TO_SEND, re-enter, no double worker. */
    private static void e24ExitDuringRecovery(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, BlockPos origin,
            Set<BlockPos> cleanup, Path dir, UUID playerId) throws Exception {
        List<BlockPos> cells = cells(origin.add(160, 0, 0), 8);
        cleanup.addAll(cells);
        preload(level, cells);
        drainBatch(bridge, server, cells, "minecraft:white_concrete", "ec-e24-seed", 1);
        bridge.undoImport(server, playerId);
        Method undoTick = SmokeReflect.undoMethod("undoTick");
        undoTick.setAccessible(true);
        Field undoRunning = SmokeReflect.undoField("undoRunning");
        undoRunning.setAccessible(true);
        Field undoRequested = SmokeReflect.undoField("undoRequested");
        undoRequested.setAccessible(true);
        Field execPhase = SmokeReflect.undoField("undoExecPhase");
        execPhase.setAccessible(true);
        for (int i = 0; i < 80_000; i++) {
            undoTick.invoke(SmokeReflect.undo(bridge));
            bridge.drainPersistenceForTest(server);
            boolean running = (boolean) undoRunning.get(SmokeReflect.undo(bridge)) || (boolean) undoRequested.get(SmokeReflect.undo(bridge));
            String phase = String.valueOf(execPhase.get(SmokeReflect.undo(bridge)));
            if (!running && ("READY_TO_SEND".equals(phase) || "ACKED".equals(phase) || "IDLE".equals(phase)))
                break;
            level.getChunkManager().tick(() -> true, true);
        }
        Path state = (Path) field(bridge, "stateFile");
        // Exit while undo notice may still be pending.
        bridge.stop(server);
        check(field(bridge, "persistenceWorker") == null, "E24: worker after stop");
        check(ArchiveDiskGate.holderForTest(state) == null, "E24: gate held after undo-exit");
        SyncBridge again = newBridge(server, level, origin, dir, "ec-session-a", "ec-world-a", true);
        e01ThinBind(again, server);
        PersistenceWorker w = (PersistenceWorker) field(again, "persistenceWorker");
        check(w != null, "E24: no worker on re-enter");
        check(ArchiveDiskGate.holderForTest(state) == w
                        || !ArchiveDiskGate.blockedByOther(state, w),
                "E24: double worker / blocked gate on re-enter");
        again.stop(server);
        check(ArchiveDiskGate.holderForTest(state) == null, "E24: gate leak after final stop");
    }

    /**
     * ED-00B: SUPERSEDED recovery clears upload context and arms reconnect —
     * must not leave the same request_id scheduled for part-0 retry.
     */
    private static void ed00bPayloadSupersededClearsUpload(SyncBridge bridge) throws Exception {
        Field parts = SyncBridge.class.getDeclaredField("payloadParts");
        parts.setAccessible(true);
        Field rid = SyncBridge.class.getDeclaredField("payloadRequestId");
        rid.setAccessible(true);
        Field kind = SyncBridge.class.getDeclaredField("payloadKind");
        kind.setAccessible(true);
        Field commit = SyncBridge.class.getDeclaredField("payloadCommit");
        commit.setAccessible(true);
        Field connected = SyncBridge.class.getDeclaredField("connected");
        connected.setAccessible(true);
        Field automatic = SyncBridge.class.getDeclaredField("automaticConnect");
        automatic.setAccessible(true);
        String oldRid = "ed00b-req";
        parts.set(bridge, java.util.List.of("[]"));
        rid.set(bridge, oldRid);
        kind.set(bridge, "bind");
        commit.set(bridge, new JsonObject());
        connected.setBoolean(bridge, true);
        Method recover = SyncBridge.class.getDeclaredMethod("recoverPayloadSuperseded", String.class);
        recover.setAccessible(true);
        recover.invoke(bridge, "HTTP 409: {\"error\":\"superseded\",\"code\":\"PAYLOAD_SUPERSEDED\"}");
        check(rid.get(bridge) == null, "ED-00B: payloadRequestId retained after SUPERSEDED");
        check(parts.get(bridge) == null, "ED-00B: payloadParts retained after SUPERSEDED");
        check(kind.get(bridge) == null, "ED-00B: payloadKind retained after SUPERSEDED");
        check(!(boolean) connected.get(bridge), "ED-00B: still connected after SUPERSEDED");
        check((boolean) automatic.get(bridge), "ED-00B: automaticConnect false after SUPERSEDED");
    }

    /**
     * EC-R13: deterministic uninterruptible Worker hold + real {@link SyncBridge#stop}.
     * Must observe unified shutdown budget, gate hold while old alive, cross-archive freedom,
     * reclaim after terminate, and late callback isolation — no reflected stop outcomes.
     */
    private static void ecR05WorkerTimeoutReenter(
            MinecraftServer server, ServerWorld level, BlockPos origin, Path dirA, Path dirB)
            throws Exception {
        Path stateB = dirB.resolve("su2mc-state.json");
        PersistenceIoFault.clear();
        SyncBridge bridge = null;
        SyncBridge again = null;
        PersistenceWorker old = null;
        try {
            bridge = newBridge(server, level, origin, dirA, "ec-r05-session", "ec-r05-world", true);
            e01ThinBind(bridge, server);
            Path bridgeState = (Path) field(bridge, "stateFile");
            old = (PersistenceWorker) field(bridge, "persistenceWorker");
            check(old != null, "EC-R13: bridge missing worker");
            check(ArchiveDiskGate.holderForTest(bridgeState) == old, "EC-R13: gate not held by bridge worker");

            PersistenceIoFault.armUninterruptibleHold();
            PersistenceContext ctx = new PersistenceContext("ec-r05-world", "ec-r05", 1, bridgeState);
            var holdFuture = old.submit(PersistenceTask.testHold(ctx));
            check(PersistenceIoFault.awaitHoldEntered(3_000L), "EC-R13: hold never entered");

            long t0 = System.nanoTime();
            bridge.stop(server);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            // stop() uses 2000ms budget; latch hold ignores interrupt so timeout path is mandatory.
            check(elapsedMs >= 1500L && elapsedMs < 3500L,
                    "EC-R13: stop did not honor ~2s unified budget elapsedMs=" + elapsedMs);
            check(field(bridge, "persistenceWorker") == null, "EC-R13: stop left replacement worker");
            check((boolean) field(bridge, "archiveWriteBlocked"),
                    "EC-R13: archiveWriteBlocked false after timed-out stop");
            check(ArchiveDiskGate.holderForTest(bridgeState) == old,
                    "EC-R13: gate released while held worker still alive");
            check(!old.isTerminated(), "EC-R13: held worker terminated before release");

            PersistenceWorker sameArchive = new PersistenceWorker();
            check(!ArchiveDiskGate.tryAcquire(bridgeState, sameArchive),
                    "EC-R13: same-archive acquire while old alive");
            check(!ArchiveDiskGate.tryReclaimTerminated(bridgeState, sameArchive),
                    "EC-R13: reclaim while old not terminated");
            sameArchive.shutdownGracefully(200);

            PersistenceWorker other = new PersistenceWorker();
            check(ArchiveDiskGate.tryAcquire(stateB, other), "EC-R13: other archive blocked");
            ArchiveDiskGate.release(stateB, other);
            other.shutdownGracefully(200);

            // Late callback isolation: hold future must not resurrect bridge fields.
            Field gen = SyncBridge.class.getDeclaredField("generation");
            gen.setAccessible(true);
            int genAfterStop = gen.getInt(bridge);
            PersistenceIoFault.releaseHold();
            try {
                holdFuture.get(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception ignored) {
                /* cancelled / rejected after shutdown is OK */
            }
            long waitDeadline = System.nanoTime() + 5_000_000_000L;
            while (!old.isTerminated() && System.nanoTime() < waitDeadline) {
                try { Thread.sleep(20L); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            check(old.isTerminated(), "EC-R13: worker never terminated after release");
            check(gen.getInt(bridge) == genAfterStop, "EC-R13: late callback mutated generation");
            check(field(bridge, "persistenceWorker") == null, "EC-R13: late callback reattached worker");

            PersistenceWorker reclaim = new PersistenceWorker();
            check(ArchiveDiskGate.tryReclaimTerminated(bridgeState, reclaim),
                    "EC-R13: reclaim after terminate failed");
            ArchiveDiskGate.release(bridgeState, reclaim);
            reclaim.shutdownGracefully(200);

            // Fresh world entry on same archive after reclaim.
            again = newBridge(server, level, origin, dirA, "ec-r05-session-2", "ec-r05-world", true);
            e01ThinBind(again, server);
            check(field(again, "persistenceWorker") != null, "EC-R13: re-enter missing worker");
            check(ArchiveDiskGate.holderForTest(bridgeState) == field(again, "persistenceWorker"),
                    "EC-R13: re-enter gate holder mismatch");
            again.stop(server);
            again = null;
            check(ArchiveDiskGate.holderForTest(bridgeState) == null
                            || !ArchiveDiskGate.blockedByOther(bridgeState, new PersistenceWorker()),
                    "EC-R13: gate leak after clean re-enter stop");
        } finally {
            PersistenceIoFault.releaseHold();
            PersistenceIoFault.clear();
            if (old != null && !old.isTerminated()) {
                long waitDeadline = System.nanoTime() + 5_000_000_000L;
                while (!old.isTerminated() && System.nanoTime() < waitDeadline) {
                    try { Thread.sleep(20L); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            try {
                if (again != null && field(again, "server") == server) again.stop(server);
            } catch (Exception ignored) {}
            try {
                if (bridge != null && field(bridge, "server") == server) bridge.stop(server);
            } catch (Exception ignored) {}
            ArchiveDiskGate.clearAllForTest();
        }
    }

    private static void drainBatch(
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
        Field userPaused = SyncBridge.class.getDeclaredField("userPaused");
        userPaused.setAccessible(true);
        userPaused.set(bridge, false);
        if (!(boolean) accept.invoke(bridge,
                syntheticBatch(bridge, batchId, positions, block, revision)))
            throw new AssertionError("acceptBatch failed for " + batchId + " status=" + bridge.status());
        ServerWorld level = server.getOverworld();
        for (int i = 0; i < 8_000; i++) {
            if (ack.get(bridge) != null) break;
            applyTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            level.getChunkManager().tick(() -> true, true);
        }
        if (ack.get(bridge) == null)
            throw new AssertionError("timed out ack " + batchId + " status=" + bridge.status());
        ack.set(bridge, null);
        batchField.set(bridge, null);
        Field results = SyncBridge.class.getDeclaredField("results");
        results.setAccessible(true);
        results.set(bridge, null);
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
            MinecraftServer server, ServerWorld level, BlockPos anchor, Path dir,
            String session, String worldId, boolean withWorker) throws Exception {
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
                case "session" -> session;
                case "worldId" -> worldId;
                case "anchor" -> anchor;
                case "stateFile" -> state;
                case "worldLoaded", "connected" -> true;
                default -> false;
            });
        }
        Field cp = SyncBridge.class.getDeclaredField("ownedCheckpoint");
        cp.setAccessible(true);
        cp.set(bridge, new com.su2mc.OwnedCheckpoint(state));
        if (withWorker) attachWorker(bridge);
        return bridge;
    }

    private static void attachWorker(SyncBridge bridge) throws Exception {
        Path state = (Path) field(bridge, "stateFile");
        PersistenceWorker worker = new PersistenceWorker();
        Field pw = SyncBridge.class.getDeclaredField("persistenceWorker");
        pw.setAccessible(true);
        pw.set(bridge, worker);
        check(ArchiveDiskGate.tryAcquire(state, worker)
                        || ArchiveDiskGate.tryReclaimTerminated(state, worker),
                "attachWorker: could not acquire archive gate");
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
        } catch (Exception ignored) {
        }
    }

    private static Object field(SyncBridge bridge, String name) throws Exception {
        return SmokeReflect.getField(bridge, name);
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
