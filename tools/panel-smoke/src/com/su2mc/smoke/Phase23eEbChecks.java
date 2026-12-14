package com.su2mc.smoke;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.su2mc.SyncBridge;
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
 * Phase 2.3e Wave E-B (E09–E15) + EB-R01/R02/R03/R04 remediations.
 * IDs are 2.3e acceptance, not 2.3c.3 WAL.
 */
final class Phase23eEbChecks {
    private Phase23eEbChecks() {}

    static void run(MinecraftServer server, BlockPos origin) throws Exception {
        ServerWorld level = server.getOverworld();
        UUID playerId = server.getPlayerManager().getPlayerList().getFirst().getUuid();
        Path dir = Files.createTempDirectory("su2mc-23e-eb-");
        SyncBridge bridge = newBridge(server, level, origin, dir);
        Set<BlockPos> cleanup = new HashSet<>();
        try {
            // --- E09 ---
            List<BlockPos> e09 = cells(origin.add(0, 0, 0), 4);
            cleanup.addAll(e09);
            preload(level, e09);
            for (BlockPos p : e09)
                level.setBlockState(p, Blocks.DIRT.getDefaultState(), 3);
            JsonObject e09Ack = drainBatch(bridge, server, e09, "minecraft:orange_concrete", "eb-e09", 1);
            JsonArray e09Results = e09Ack.getAsJsonArray("results");
            for (int i = 0; i < e09.size(); i++) {
                String r = e09Results.get(i).getAsString();
                check("skipped".equals(r) || "conflict".equals(r),
                        "E09: expected skip/conflict got=" + r + " at " + e09.get(i));
                check(level.getBlockState(e09.get(i)).isOf(Blocks.DIRT),
                        "E09: player dirt overwritten at " + e09.get(i));
            }
            @SuppressWarnings("unchecked")
            Map<BlockPos, String> ownedAfterE09 = (Map<BlockPos, String>) field(bridge, "owned");
            for (BlockPos p : e09)
                check(!ownedAfterE09.containsKey(p), "E09: owned claimed player cell at " + p);

            // --- E10 ---
            List<BlockPos> e10 = cells(origin.add(32, 0, 0), 4);
            cleanup.addAll(e10);
            preload(level, e10);
            drainBatch(bridge, server, e10, "minecraft:white_concrete", "eb-e10-seed", 1);
            BlockPos edited = e10.get(0);
            BlockPos clean = e10.get(1);
            level.setBlockState(edited, Blocks.STONE.getDefaultState(), 3);
            @SuppressWarnings("unchecked")
            Map<BlockPos, String> ownedE10 = (Map<BlockPos, String>) field(bridge, "owned");
            check("minecraft:white_concrete".equals(ownedE10.get(edited)),
                    "E10: owned map should still list white at edited cell");
            JsonObject e10Ack = drainBatch(bridge, server, e10, "minecraft:orange_concrete", "eb-e10-resync", 2);
            JsonArray e10Results = e10Ack.getAsJsonArray("results");
            check("skipped".equals(e10Results.get(0).getAsString())
                            || "conflict".equals(e10Results.get(0).getAsString()),
                    "E10: edited cell should skip/conflict, got=" + e10Results.get(0).getAsString());
            check(level.getBlockState(edited).isOf(Blocks.STONE), "E10: player stone was overwritten");
            check("ok".equals(e10Results.get(1).getAsString()), "E10: matching owned cell should recolor ok");
            check(level.getBlockState(clean).isOf(Blocks.ORANGE_CONCRETE),
                    "E10: matching owned recolor failed at " + clean);
            for (int i = 2; i < e10.size(); i++)
                check(level.getBlockState(e10.get(i)).isOf(Blocks.ORANGE_CONCRETE),
                        "E10: unedited managed cell not recolored at " + e10.get(i));

            // --- E11 ---
            List<BlockPos> e11 = cells(origin.add(64, 0, 0), 4);
            cleanup.addAll(e11);
            preload(level, e11);
            drainBatch(bridge, server, e11, "minecraft:white_concrete", "eb-e11-seed", 3);
            BlockPos e11Edited = e11.get(0);
            level.setBlockState(e11Edited, Blocks.STONE.getDefaultState(), 3);
            Set<BlockPos> e11ExpectedRemoved = new HashSet<>(e11.subList(1, e11.size()));
            drainUndo(bridge, server, playerId, "E11", e11ExpectedRemoved);
            confirmUndoFromCore(bridge, "E11");
            check(level.getBlockState(e11Edited).isOf(Blocks.STONE),
                    "E11: player edit not retained after undo");
            for (BlockPos p : e11ExpectedRemoved) {
                check(level.getBlockState(p).isAir() || !level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                        "E11: unedited managed cell not cleared at " + p);
            }

            // --- E12: multi-revision ---
            unpause(bridge);
            List<BlockPos> rev1A = cells(origin.add(96, 0, 0), 2);
            List<BlockPos> rev1A2 = cells(origin.add(96, 0, 4), 2);
            List<BlockPos> rev2B = cells(origin.add(96, 0, 8), 2);
            cleanup.addAll(rev1A);
            cleanup.addAll(rev1A2);
            cleanup.addAll(rev2B);
            preload(level, rev1A);
            drainBatch(bridge, server, rev1A, "minecraft:white_concrete", "eb-e12-a", 1);
            preload(level, rev1A2);
            drainBatch(bridge, server, rev1A2, "minecraft:white_concrete", "eb-e12-a2", 1);
            check("eb-session-1:1".equals(String.valueOf(field(bridge, "undoStamp"))),
                    "E12: expected undo stamp session:1");
            @SuppressWarnings("unchecked")
            Map<BlockPos, String> undoAtRev1 = (Map<BlockPos, String>) field(bridge, "undoBlocks");
            check(undoAtRev1.size() == rev1A.size() + rev1A2.size(),
                    "E12: same-revision A+A2 undo window size=" + undoAtRev1.size());
            preload(level, rev2B);
            drainBatch(bridge, server, rev2B, "minecraft:orange_concrete", "eb-e12-b", 2);
            check("eb-session-1:2".equals(String.valueOf(field(bridge, "undoStamp"))),
                    "E12: expected undo stamp session:2");
            @SuppressWarnings("unchecked")
            Map<BlockPos, String> undoBlocks = (Map<BlockPos, String>) field(bridge, "undoBlocks");
            for (BlockPos p : rev1A)
                check(!undoBlocks.containsKey(p), "E12: rev1 A still in undo window at " + p);
            for (BlockPos p : rev2B)
                check(undoBlocks.containsKey(p), "E12: rev2 B missing from undo window at " + p);
            drainUndo(bridge, server, playerId, "E12", new HashSet<>(rev2B));
            confirmUndoFromCore(bridge, "E12");
            for (BlockPos p : rev1A)
                check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                        "E12: rev1 A cleared by rev2 undo at " + p);
            for (BlockPos p : rev1A2)
                check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                        "E12: rev1 A2 cleared by rev2 undo at " + p);
            for (BlockPos p : rev2B)
                check(level.getBlockState(p).isAir(), "E12: rev2 B not cleared at " + p);

            // --- E13 ---
            check(bridge.userPaused(), "E13: undo should leave userPaused");
            check(!bridge.canGenerate(), "E13: canGenerate must be false while paused after undo");
            Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
            applyTick.setAccessible(true);
            bridge.enablePerfStats();
            bridge.resetPerfStats();
            bridge.perfStats().markWallStart();
            for (int i = 0; i < 16; i++) {
                applyTick.invoke(bridge);
                bridge.drainPersistenceForTest(server);
            }
            check(bridge.perfStats().worldMutations() == 0,
                    "E13: paused post-undo idle ticks mutated world");
            unpause(bridge);
            drainBatch(bridge, server, rev2B, "minecraft:orange_concrete", "eb-e13-regen", 3);
            for (BlockPos p : rev2B)
                check(level.getBlockState(p).isOf(Blocks.ORANGE_CONCRETE),
                        "E13: explicit regen failed at " + p);

            // --- E14 + EB-R04 notice coordinate set ---
            unpause(bridge);
            List<BlockPos> e14 = cells(origin.add(128, 0, 0), 4);
            cleanup.addAll(e14);
            preload(level, e14);
            drainBatch(bridge, server, e14, "minecraft:white_concrete", "eb-e14-seed", 4);
            BlockPos e14Edited = e14.get(0);
            level.setBlockState(e14Edited, Blocks.COBBLESTONE.getDefaultState(), 3);
            Set<BlockPos> e14Removed = new HashSet<>(e14.subList(1, e14.size()));
            drainUndo(bridge, server, playerId, "E14", e14Removed);
            check(level.getBlockState(e14Edited).isOf(Blocks.COBBLESTONE),
                    "E14: edited cell not skipped/retained");
            for (BlockPos p : e14Removed)
                check(level.getBlockState(p).isAir(), "E14: matching owned not removed at " + p);
            assertNoticeCoords(bridge, e14Removed, Set.of(e14Edited), "E14");
            check(((Number) field(bridge, "undoPreserved")).intValue() >= 1,
                    "E14: undoPreserved expected >=1");
            confirmUndoFromCore(bridge, "E14");

            // --- E15 post-ACK residual (EB-R03 full multi-batch undo runs in EcChecks on a fresh bridge) ---
            com.su2mc.ChunkImportScheduler sched =
                    (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
            check(sched.heldCount() == 0, "E15: residual tickets=" + sched.heldCount());
            check(field(bridge, "undoNotice") == null, "E15: notice not cleared after Core ACK");
            check("ACKED".equals(String.valueOf(field(bridge, "undoExecPhase"))),
                    "E15: expected ACKED after confirm got=" + field(bridge, "undoExecPhase"));
        } finally {
            bestEffortCleanup(bridge, server, level, dir, cleanup);
        }
    }

    /** EB-R01: production confirmUndoFromCore path (not field stomping). */
    static void confirmUndoFromCore(SyncBridge bridge, String label) throws Exception {
        Object noticeObj = field(bridge, "undoNotice");
        if (noticeObj == null) {
            // Already idle / ACKED — ensure phase allows next undo.
            Field execPhase = SmokeReflect.undoField("undoExecPhase");
            execPhase.setAccessible(true);
            String phase = String.valueOf(execPhase.get(SmokeReflect.undo(bridge)));
            if ("READY_TO_SEND".equals(phase))
                throw new AssertionError(label + " READY_TO_SEND but notice null");
            return;
        }
        JsonObject notice = (JsonObject) noticeObj;
        Method confirm = SmokeReflect.undoMethod("confirmUndoFromCore", JsonObject.class, JsonObject.class);
        confirm.setAccessible(true);
        JsonObject reply = new JsonObject();
        reply.addProperty("pending", 0);
        reply.addProperty("conflicts", 0);
        reply.addProperty("skipped", 0);
        reply.addProperty("revoke_epoch", 0);
        confirm.invoke(SmokeReflect.undo(bridge), reply, notice);
        check(field(bridge, "undoNotice") == null, label + " EB-R01: notice remained after confirm");
        check("ACKED".equals(String.valueOf(field(bridge, "undoExecPhase"))),
                label + " EB-R01: expected ACKED got=" + field(bridge, "undoExecPhase"));
        Object confirmed = field(bridge, "lastConfirmedUndoId");
        check(confirmed != null && !String.valueOf(confirmed).isBlank(),
                label + " EB-R01: lastConfirmedUndoId missing");
        com.su2mc.ChunkImportScheduler sched =
                (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
        check(sched.heldCount() == 0, label + " EB-R01: residual tickets after ACK");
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
        if (bridge.userPaused()) unpause(bridge);
        if (!(boolean) accept.invoke(bridge, syntheticBatch(batchId, positions, block, revision)))
            throw new AssertionError("acceptBatch failed for " + batchId + " status=" + bridge.status());
        ServerWorld level = server.getOverworld();
        for (int i = 0; i < 8_000; i++) {
            if (ack.get(bridge) != null) break;
            applyTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            level.getChunkManager().tick(() -> true, true);
        }
        JsonObject ackObj = (JsonObject) ack.get(bridge);
        if (ackObj == null)
            throw new AssertionError("timed out waiting for ack: " + batchId + " status=" + bridge.status());
        check(batchId.equals(ackObj.get("batch_id").getAsString()), "ACK batch_id mismatch");
        check(ackObj.getAsJsonArray("results").size() == positions.size(), "ACK results length");
        ack.set(bridge, null);
        batchField.set(bridge, null);
        Field results = SyncBridge.class.getDeclaredField("results");
        results.setAccessible(true);
        results.set(bridge, null);
        return ackObj;
    }

    /**
     * Drain undo to pre-ACK end-state (EB-R02): READY_TO_SEND + COMMIT DURABLE + notice.
     * Caller must {@link #confirmUndoFromCore} before the next undo (EB-R01).
     */
    private static void drainUndo(
            SyncBridge bridge, MinecraftServer server, UUID playerId, String label,
            Set<BlockPos> expectedRemoved) throws Exception {
        // Prior transaction must be Core-ACKed via production path.
        confirmUndoFromCore(bridge, label + "-prior");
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
        // Drain any leftover Worker force so undoTick is not stuck on forceInFlight.
        Method forceInFlight = SyncBridge.class.getDeclaredMethod("forceInFlight");
        forceInFlight.setAccessible(true);
        for (int i = 0; i < 2_000; i++) {
            bridge.drainPersistenceForTest(server);
            busy.set(bridge, false);
            if (!(boolean) forceInFlight.invoke(bridge)) break;
        }
        if ((boolean) forceInFlight.invoke(bridge))
            throw new AssertionError(label + " force still in flight before undo");

        bridge.enablePerfStats();
        bridge.resetPerfStats();
        bridge.perfStats().markWallStart();
        if (!bridge.canUndo())
            throw new AssertionError(label + " canUndo=false; status=" + bridge.status()
                    + " undoStatus=" + bridge.undoStatus()
                    + " phase=" + field(bridge, "undoExecPhase"));
        bridge.undoImport(server, playerId);
        Method undoTick = SmokeReflect.undoMethod("undoTick");
        undoTick.setAccessible(true);
        Field undoRunning = SmokeReflect.undoField("undoRunning");
        undoRunning.setAccessible(true);
        Field undoRequested = SmokeReflect.undoField("undoRequested");
        undoRequested.setAccessible(true);
        Field execPhase = SmokeReflect.undoField("undoExecPhase");
        execPhase.setAccessible(true);
        ServerWorld level = server.getOverworld();
        for (int i = 0; i < 80_000; i++) {
            busy.set(bridge, false);
            undoTick.invoke(SmokeReflect.undo(bridge));
            bridge.drainPersistenceForTest(server);
            Object ticket = field(bridge, "importChunk");
            if (ticket instanceof net.minecraft.util.math.ChunkPos chunk)
                level.getChunk(chunk.x, chunk.z);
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
        if ((boolean) undoRunning.get(SmokeReflect.undo(bridge)) || (boolean) undoRequested.get(SmokeReflect.undo(bridge)))
            throw new AssertionError(label + " undo timed out; status=" + bridge.status()
                    + " undoStatus=" + bridge.undoStatus()
                    + " phase=" + execPhase.get(SmokeReflect.undo(bridge))
                    + " force=" + forceInFlight.invoke(bridge)
                    + " busy=" + busy.get(bridge));

        // EB-R02 pre-ACK node
        String phase = String.valueOf(execPhase.get(SmokeReflect.undo(bridge)));
        String commit = String.valueOf(field(bridge, "undoCommitPhase"));
        check("READY_TO_SEND".equals(phase),
                label + " EB-R02 pre-ACK expected READY_TO_SEND got=" + phase);
        check("DURABLE".equals(commit),
                label + " EB-R02 pre-ACK expected COMMIT DURABLE got=" + commit);
        Object noticeObj = field(bridge, "undoNotice");
        check(noticeObj instanceof JsonObject, label + " EB-R02 pre-ACK notice missing");
        com.su2mc.ChunkImportScheduler sched =
                (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
        check(sched.heldCount() == 0, label + " residual tickets=" + sched.heldCount());
        if (expectedRemoved != null && !expectedRemoved.isEmpty())
            assertNoticeCoords(bridge, expectedRemoved, Set.of(), label);
    }

    /** EB-R04: notice coords == expected removals; preserved coords absent. */
    private static void assertNoticeCoords(
            SyncBridge bridge, Set<BlockPos> expectedRemoved, Set<BlockPos> preserved, String label)
            throws Exception {
        JsonObject notice = (JsonObject) field(bridge, "undoNotice");
        check(notice != null && notice.has("positions"), label + " notice missing positions");
        Set<BlockPos> noticeSet = new HashSet<>();
        for (var el : notice.getAsJsonArray("positions")) {
            JsonArray a = el.getAsJsonArray();
            noticeSet.add(new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt()));
        }
        check(noticeSet.equals(expectedRemoved),
                label + " EB-R04 notice set mismatch notice=" + noticeSet.size()
                        + " expected=" + expectedRemoved.size());
        for (BlockPos p : preserved)
            check(!noticeSet.contains(p), label + " EB-R04 preserved cell in notice at " + p);
    }

    private static void unpause(SyncBridge bridge) throws Exception {
        Field userPaused = SyncBridge.class.getDeclaredField("userPaused");
        userPaused.setAccessible(true);
        userPaused.set(bridge, false);
    }

    private static JsonObject syntheticBatch(
            String id, List<BlockPos> positions, String block, int revision) {
        JsonObject batch = new JsonObject();
        batch.addProperty("type", "batch");
        batch.addProperty("session_id", "eb-session-1");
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
            MinecraftServer server, ServerWorld level, BlockPos anchor, Path dir) throws Exception {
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
                case "session" -> "eb-session-1";
                case "worldId" -> "eb-world";
                case "anchor" -> anchor;
                case "stateFile" -> state;
                case "worldLoaded", "connected" -> true;
                default -> false;
            });
        }
        Field cp = SyncBridge.class.getDeclaredField("ownedCheckpoint");
        cp.setAccessible(true);
        cp.set(bridge, new com.su2mc.OwnedCheckpoint(state));
        // Leave persistenceWorker null so undo/batch use the sync WAL path in GameTest
        // (Worker lifecycle / gate reclaim is covered by Phase23eEcChecks EC-R01/R02).
        return bridge;
    }

    private static void bestEffortCleanup(
            SyncBridge bridge, MinecraftServer server, ServerWorld level,
            Path dir, Set<BlockPos> cleanup) {
        try {
            com.su2mc.ChunkImportScheduler sched =
                    (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
            sched.releaseAll();
        } catch (Exception ignored) {
        }
        for (BlockPos p : cleanup) {
            try {
                if (level.isChunkLoaded(p))
                    level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
            } catch (Exception ignored) {
            }
        }
        try {
            bridge.stop(server);
        } catch (Exception ignored) {
        }
        try {
            if (Files.isDirectory(dir)) {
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
