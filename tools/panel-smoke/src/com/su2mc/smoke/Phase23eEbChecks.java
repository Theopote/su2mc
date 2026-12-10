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
 * Phase 2.3e Wave E-B (E09–E15) Minecraft acceptance — player protection & undo.
 * Synthetic SyncBridge; P1-01 formal connect stays E-C. IDs ≠ 2.3c.3 WAL.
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
            // --- E09: player building at target is not overwritten ---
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

            // --- E10: resync after player edits managed cell ---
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
            check(level.getBlockState(edited).isOf(Blocks.STONE),
                    "E10: player stone was overwritten");
            // Matching owned white → orange recolor path.
            check("ok".equals(e10Results.get(1).getAsString()),
                    "E10: matching owned cell should recolor ok");
            check(level.getBlockState(clean).isOf(Blocks.ORANGE_CONCRETE),
                    "E10: matching owned recolor failed at " + clean);
            for (int i = 2; i < e10.size(); i++)
                check(level.getBlockState(e10.get(i)).isOf(Blocks.ORANGE_CONCRETE),
                        "E10: unedited managed cell not recolored at " + e10.get(i));

            // --- E11: undo after player edit (preserve edited; clear matching) ---
            // Seed fresh cluster under current stamp (rev 3).
            List<BlockPos> e11 = cells(origin.add(64, 0, 0), 4);
            cleanup.addAll(e11);
            preload(level, e11);
            drainBatch(bridge, server, e11, "minecraft:white_concrete", "eb-e11-seed", 3);
            BlockPos e11Edited = e11.get(0);
            level.setBlockState(e11Edited, Blocks.STONE.getDefaultState(), 3);
            drainUndo(bridge, server, playerId, "E11");
            check(level.getBlockState(e11Edited).isOf(Blocks.STONE),
                    "E11: player edit not retained after undo");
            for (int i = 1; i < e11.size(); i++) {
                BlockPos p = e11.get(i);
                check(level.getBlockState(p).isAir() || !level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                        "E11: unedited managed cell not cleared at " + p);
            }
            @SuppressWarnings("unchecked")
            Map<BlockPos, String> ownedE11 = (Map<BlockPos, String>) field(bridge, "owned");
            for (int i = 1; i < e11.size(); i++)
                check(!ownedE11.containsKey(e11.get(i)),
                        "E11: owned not cleared for unedited at " + e11.get(i));

            // --- E12: multi-batch / multi-revision undo scope ---
            // Clear pause from E11 undo so we can accept more batches.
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
            String stampAfterRev1 = String.valueOf(field(bridge, "undoStamp"));
            check("eb-session-1:1".equals(stampAfterRev1),
                    "E12: expected undo stamp session:1 got=" + stampAfterRev1);
            preload(level, rev2B);
            drainBatch(bridge, server, rev2B, "minecraft:orange_concrete", "eb-e12-b", 2);
            String stampAfterRev2 = String.valueOf(field(bridge, "undoStamp"));
            check("eb-session-1:2".equals(stampAfterRev2),
                    "E12: expected undo stamp session:2 got=" + stampAfterRev2);
            @SuppressWarnings("unchecked")
            Map<BlockPos, String> undoBlocks = (Map<BlockPos, String>) field(bridge, "undoBlocks");
            for (BlockPos p : rev1A)
                check(!undoBlocks.containsKey(p), "E12: rev1 A still in undo window at " + p);
            for (BlockPos p : rev1A2)
                check(!undoBlocks.containsKey(p), "E12: rev1 A2 still in undo window at " + p);
            for (BlockPos p : rev2B)
                check(undoBlocks.containsKey(p), "E12: rev2 B missing from undo window at " + p);
            drainUndo(bridge, server, playerId, "E12");
            for (BlockPos p : rev1A)
                check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                        "E12: rev1 A cleared by rev2 undo at " + p);
            for (BlockPos p : rev1A2)
                check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                        "E12: rev1 A2 cleared by rev2 undo at " + p);
            for (BlockPos p : rev2B)
                check(level.getBlockState(p).isAir(),
                        "E12: rev2 B not cleared at " + p);

            // --- E13: post-undo pause — no auto refill without clear ---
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
            for (BlockPos p : rev2B)
                check(level.getBlockState(p).isAir(),
                        "E13: auto-refill without clear_revoked at " + p);
            // Explicit regen after unpause is allowed (manual path).
            // Simulate Core ACK so acceptBatch is not blocked by READY_TO_SEND edge cases /
            // residual undoExecBusy after pause checks.
            Field noticeField = SyncBridge.class.getDeclaredField("undoNotice");
            noticeField.setAccessible(true);
            noticeField.set(bridge, null);
            Field execPhaseField = SyncBridge.class.getDeclaredField("undoExecPhase");
            execPhaseField.setAccessible(true);
            for (Object constant : execPhaseField.getType().getEnumConstants()) {
                if ("ACKED".equals(String.valueOf(constant))) {
                    execPhaseField.set(bridge, constant);
                    break;
                }
            }
            unpause(bridge);
            drainBatch(bridge, server, rev2B, "minecraft:orange_concrete", "eb-e13-regen", 3);
            for (BlockPos p : rev2B)
                check(level.getBlockState(p).isOf(Blocks.ORANGE_CONCRETE),
                        "E13: explicit regen failed at " + p);

            // --- E14: partial undo conflicts (edited + matching) ---
            unpause(bridge);
            List<BlockPos> e14 = cells(origin.add(128, 0, 0), 4);
            cleanup.addAll(e14);
            preload(level, e14);
            drainBatch(bridge, server, e14, "minecraft:white_concrete", "eb-e14-seed", 4);
            BlockPos e14Edited = e14.get(0);
            level.setBlockState(e14Edited, Blocks.COBBLESTONE.getDefaultState(), 3);
            drainUndo(bridge, server, playerId, "E14");
            check(level.getBlockState(e14Edited).isOf(Blocks.COBBLESTONE),
                    "E14: edited cell not skipped/retained");
            for (int i = 1; i < e14.size(); i++)
                check(level.getBlockState(e14.get(i)).isAir(),
                        "E14: matching owned not removed at " + e14.get(i));
            Object notice = field(bridge, "undoNotice");
            check(notice instanceof JsonObject, "E14: undo notice missing after partial undo");
            JsonArray noticePos = ((JsonObject) notice).getAsJsonArray("positions");
            check(noticePos.size() == e14.size() - 1,
                    "E14: notice positions=" + noticePos.size() + " expected=" + (e14.size() - 1));
            int preserved = ((Number) field(bridge, "undoPreserved")).intValue();
            check(preserved >= 1, "E14: undoPreserved expected >=1 got=" + preserved);

            // --- E15 (MC side): residual tickets 0 after undo path ---
            com.su2mc.ChunkImportScheduler sched =
                    (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
            check(sched.heldCount() == 0, "E15: residual tickets=" + sched.heldCount());
            String commit = String.valueOf(field(bridge, "undoCommitPhase"));
            check("DURABLE".equals(commit) || "NOT_WRITTEN".equals(commit)
                            || String.valueOf(field(bridge, "undoExecPhase")).contains("ACKED")
                            || String.valueOf(field(bridge, "undoExecPhase")).contains("READY"),
                    "E15: unexpected undo commit/exec after drain commit=" + commit
                            + " exec=" + field(bridge, "undoExecPhase"));
        } finally {
            bestEffortCleanup(bridge, server, level, dir, cleanup);
        }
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
        // Clear prior batch/ack so acceptBatch is not refused.
        ack.set(bridge, null);
        batchField.set(bridge, null);
        // Undo may leave userPaused; clear pause before accept+apply.
        if (bridge.userPaused()) unpause(bridge);
        if (!(boolean) accept.invoke(bridge, syntheticBatch(batchId, positions, block, revision)))
            throw new AssertionError("acceptBatch failed for " + batchId
                    + " status=" + bridge.status());
        ServerWorld level = server.getOverworld();
        for (int i = 0; i < 8_000; i++) {
            if (ack.get(bridge) != null) break;
            applyTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            level.getChunkManager().tick(() -> true, true);
        }
        JsonObject ackObj = (JsonObject) ack.get(bridge);
        if (ackObj == null)
            throw new AssertionError("timed out waiting for ack: " + batchId
                    + " status=" + bridge.status());
        inspectAck(ackObj, bridge, positions, batchId);
        ack.set(bridge, null);
        batchField.set(bridge, null);
        Field results = SyncBridge.class.getDeclaredField("results");
        results.setAccessible(true);
        results.set(bridge, null);
        return ackObj;
    }

    private static void inspectAck(
            JsonObject ackObj, SyncBridge bridge, List<BlockPos> positions, String batchId)
            throws Exception {
        String session = String.valueOf(field(bridge, "session"));
        check(session.equals(ackObj.get("session_id").getAsString()),
                "ACK session_id mismatch for " + batchId);
        check(batchId.equals(ackObj.get("batch_id").getAsString()),
                "ACK batch_id mismatch for " + batchId);
        JsonArray results = ackObj.getAsJsonArray("results");
        check(results.size() == positions.size(),
                "ACK results.length=" + results.size() + " ops=" + positions.size());
    }

    private static void drainUndo(
            SyncBridge bridge, MinecraftServer server, UUID playerId, String label)
            throws Exception {
        // Simulate Core ACK of any prior undo notice so canStartUndo accepts a new transaction.
        Field notice = SyncBridge.class.getDeclaredField("undoNotice");
        notice.setAccessible(true);
        notice.set(bridge, null);
        Path state = (Path) field(bridge, "stateFile");
        if (state != null)
            Files.deleteIfExists(state.resolveSibling("su2mc-undo-notice.jsonl"));
        Field execPhase = SyncBridge.class.getDeclaredField("undoExecPhase");
        execPhase.setAccessible(true);
        Object acked = null;
        for (Object constant : execPhase.getType().getEnumConstants()) {
            if ("ACKED".equals(String.valueOf(constant)) || "IDLE".equals(String.valueOf(constant))) {
                acked = constant;
                if ("ACKED".equals(String.valueOf(constant))) break;
            }
        }
        if (acked != null) execPhase.set(bridge, acked);
        Field commitPhase = SyncBridge.class.getDeclaredField("undoCommitPhase");
        commitPhase.setAccessible(true);
        for (Object constant : commitPhase.getType().getEnumConstants()) {
            if ("NOT_WRITTEN".equals(String.valueOf(constant))) {
                commitPhase.set(bridge, constant);
                break;
            }
        }
        Field busy = SyncBridge.class.getDeclaredField("busy");
        busy.setAccessible(true);
        busy.set(bridge, false);
        // Clear batch/ack gates.
        Field ack = SyncBridge.class.getDeclaredField("ack");
        ack.setAccessible(true);
        ack.set(bridge, null);
        Field batchField = SyncBridge.class.getDeclaredField("batch");
        batchField.setAccessible(true);
        batchField.set(bridge, null);
        Field pendingCount = SyncBridge.class.getDeclaredField("pendingCount");
        pendingCount.setAccessible(true);
        pendingCount.set(bridge, 0);

        bridge.enablePerfStats();
        bridge.resetPerfStats();
        bridge.perfStats().markWallStart();
        if (!bridge.canUndo())
            throw new AssertionError(label + " canUndo=false before undoImport; status="
                    + bridge.status() + " undoStatus=" + bridge.undoStatus()
                    + " phase=" + execPhase.get(bridge));
        bridge.undoImport(server, playerId);
        Method undoTick = SyncBridge.class.getDeclaredMethod("undoTick");
        undoTick.setAccessible(true);
        Field undoRunning = SyncBridge.class.getDeclaredField("undoRunning");
        undoRunning.setAccessible(true);
        Field undoRequested = SyncBridge.class.getDeclaredField("undoRequested");
        undoRequested.setAccessible(true);
        ServerWorld level = server.getOverworld();
        for (int i = 0; i < 80_000; i++) {
            undoTick.invoke(bridge);
            bridge.drainPersistenceForTest(server);
            boolean running = (boolean) undoRunning.get(bridge) || (boolean) undoRequested.get(bridge);
            String phase = String.valueOf(execPhase.get(bridge));
            if (!running && !"PREPARE_PENDING".equals(phase) && !"WORLD_REMOVE_READY".equals(phase)
                    && !"RESULT_PENDING".equals(phase) && !"BEGIN_PENDING".equals(phase)
                    && !"COMMIT_PENDING".equals(phase))
                break;
            level.getChunkManager().tick(() -> true, true);
        }
        if ((boolean) undoRunning.get(bridge) || (boolean) undoRequested.get(bridge))
            throw new AssertionError(label + " undo timed out; status=" + bridge.status()
                    + " undoStatus=" + bridge.undoStatus());
        String phase = String.valueOf(execPhase.get(bridge));
        String commit = String.valueOf(field(bridge, "undoCommitPhase"));
        if ("READY_TO_SEND".equals(phase) && !"DURABLE".equals(commit))
            throw new AssertionError(label + " READY_TO_SEND without DURABLE commit=" + commit);
        com.su2mc.ChunkImportScheduler sched =
                (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
        check(sched.heldCount() == 0, label + " residual tickets=" + sched.heldCount());
        Object noticeObj = notice.get(bridge);
        long mutations = bridge.perfStats().worldMutations();
        if (mutations > 0) {
            check(noticeObj instanceof JsonObject, label + " mutations>0 but notice null");
            int noticePositions = ((JsonObject) noticeObj).getAsJsonArray("positions").size();
            check(noticePositions == mutations,
                    label + " notice positions=" + noticePositions + " != mutations=" + mutations);
        }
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
            out.add(origin.add(i % 4, 0, i / 4));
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
        return bridge;
    }

    private static void bestEffortCleanup(
            SyncBridge bridge, MinecraftServer server, ServerWorld level,
            Path dir, Set<BlockPos> cleanup) {
        try {
            com.su2mc.ChunkImportScheduler sched =
                    (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
            sched.releaseAll();
            check(sched.heldCount() == 0, "EA-R05/EB: heldCount != 0 after releaseAll");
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
        Field f = SyncBridge.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(bridge);
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
