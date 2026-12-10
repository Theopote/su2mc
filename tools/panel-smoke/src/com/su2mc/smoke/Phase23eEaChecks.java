package com.su2mc.smoke;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
 * Phase 2.3e Wave E-A (E01–E08) Minecraft acceptance gates + EA-R01/R02/R05 harden.
 * Synthetic SyncBridge scenes — not SketchUp→Core→MC full network (E27 / E-C).
 * IDs are 2.3e acceptance, not 2.3c.3 WAL E01–E09.
 */
final class Phase23eEaChecks {
    private Phase23eEaChecks() {}

    static void run(MinecraftServer server, BlockPos origin) throws Exception {
        ServerWorld level = server.getOverworld();
        UUID playerId = server.getPlayerManager().getPlayerList().getFirst().getUuid();
        Path dir = Files.createTempDirectory("su2mc-23e-ea-");
        SyncBridge bridge = newBridge(server, level, origin, dir);
        Set<BlockPos> cleanup = new HashSet<>();
        try {
            e01BindIdentity(bridge, server, playerId);
            e02ReferenceLock(bridge, server, playerId, origin.add(8, 0, 0));
            List<BlockPos> first = cells(origin.add(32, 0, 0), 16);
            cleanup.addAll(first);
            e03FirstGeneration(bridge, server, first);
            e04NoChangeIdle(bridge, server);
            List<BlockPos> added = cells(origin.add(32, 0, 16), 8);
            cleanup.addAll(added);
            e05LocalAdd(bridge, server, first, added);
            e06MaterialAndPlayerProtect(bridge, server, level, first.get(0));
            List<BlockPos> shrinkFoot = cells(origin.add(80, 0, 0), 8);
            cleanup.addAll(shrinkFoot);
            e07ShrinkRetainsWorld(bridge, server, level, shrinkFoot);
            List<BlockPos> moveOld = cells(origin.add(120, 0, 0), 4);
            List<BlockPos> moveNew = cells(origin.add(120, 0, 16), 4);
            cleanup.addAll(moveOld);
            cleanup.addAll(moveNew);
            e08MoveRetainsOldAndPlacesNew(bridge, server, level, moveOld, moveNew);
        } finally {
            // EA-R05: tickets / temp blocks; stop() reclaim caveat deferred to E-C formal connect.
            bestEffortCleanup(bridge, server, level, dir, cleanup);
        }
    }

    /** E01: after bind success, world / session / dimension identity is coherent. */
    private static void e01BindIdentity(SyncBridge bridge, MinecraftServer server, UUID playerId)
            throws Exception {
        Field worldId = SyncBridge.class.getDeclaredField("worldId");
        worldId.setAccessible(true);
        Field session = SyncBridge.class.getDeclaredField("session");
        session.setAccessible(true);
        Field connected = SyncBridge.class.getDeclaredField("connected");
        connected.setAccessible(true);
        worldId.set(bridge, "ea-world");
        session.set(bridge, "ea-session-1");
        Method onBind = SyncBridge.class.getDeclaredMethod("onBindSuccess", JsonObject.class);
        onBind.setAccessible(true);
        JsonObject reply = new JsonObject();
        reply.addProperty("revoke_epoch", 1);
        onBind.invoke(bridge, reply);
        check((boolean) connected.get(bridge), "E01: connected after bind success");
        check("ea-world".equals(worldId.get(bridge)), "E01: world_id retained");
        check("ea-session-1".equals(session.get(bridge)), "E01: session retained");
        Method dimension = SyncBridge.class.getDeclaredMethod("dimension");
        dimension.setAccessible(true);
        String dim = String.valueOf(dimension.invoke(bridge));
        check(dim != null && !dim.isBlank() && !"null".equals(dim),
                "E01: dimension identity present");
        check(server.getOverworld() != null, "E01: overworld available for bind world");
    }

    /** E02: reference lock persists and blocks manual move while locked. */
    private static void e02ReferenceLock(
            SyncBridge bridge, MinecraftServer server, UUID playerId, BlockPos anchor)
            throws Exception {
        // Clear undo gates that would block reference moves.
        Field notice = SyncBridge.class.getDeclaredField("undoNotice");
        notice.setAccessible(true);
        notice.set(bridge, null);
        Field busy = SyncBridge.class.getDeclaredField("busy");
        busy.setAccessible(true);
        busy.set(bridge, false);
        bridge.setReferenceCoordinates(server, playerId,
                Integer.toString(anchor.getX()), Integer.toString(anchor.getY()),
                Integer.toString(anchor.getZ()));
        check(anchor.equals(bridge.referenceAnchor()), "E02: reference coordinates applied");
        if (!bridge.referenceLocked())
            bridge.toggleReferenceLock(server, playerId);
        check(bridge.referenceLocked(), "E02: reference locked");
        Path meta = (Path) field(bridge, "stateFile");
        check(Files.isRegularFile(meta)
                        && JsonParser.parseString(Files.readString(meta)).getAsJsonObject()
                        .get("anchor_locked").getAsBoolean(),
                "E02: anchor_locked persisted");
        BlockPos other = anchor.add(1, 0, 0);
        bridge.setReferenceCoordinates(server, playerId,
                Integer.toString(other.getX()), Integer.toString(other.getY()),
                Integer.toString(other.getZ()));
        check(anchor.equals(bridge.referenceAnchor()), "E02: locked reference rejected move");
        bridge.toggleReferenceLock(server, playerId);
        check(!bridge.referenceLocked(), "E02: unlock works");
    }

    /** E03: target count matches world placements and owned map. */
    private static void e03FirstGeneration(
            SyncBridge bridge, MinecraftServer server, List<BlockPos> positions) throws Exception {
        preload(server.getOverworld(), positions);
        drainBatch(bridge, server, positions, "minecraft:white_concrete", "ea-e03", 1);
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        int placed = 0;
        ServerWorld level = server.getOverworld();
        for (BlockPos p : positions) {
            if (level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE)) placed++;
            check(owned.containsKey(p) && "minecraft:white_concrete".equals(owned.get(p)),
                    "E03: owned missing at " + p);
        }
        check(placed == positions.size(),
                "E03: placed=" + placed + " target=" + positions.size());
        check(owned.size() >= positions.size(), "E03: owned size below target");
    }

    /** E04: with no new batch, idle apply ticks do not mutate the world. */
    private static void e04NoChangeIdle(SyncBridge bridge, MinecraftServer server) throws Exception {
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
                "E04: idle ticks mutated world; mutations=" + bridge.perfStats().worldMutations());
    }

    /** E05: adding cells only mutates the new footprint. EA-R01: revision ≥ 2. */
    private static void e05LocalAdd(
            SyncBridge bridge, MinecraftServer server, List<BlockPos> oldCells, List<BlockPos> newCells)
            throws Exception {
        ServerWorld level = server.getOverworld();
        for (BlockPos p : oldCells)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                    "E05: old footprint missing before add at " + p);
        bridge.enablePerfStats();
        bridge.resetPerfStats();
        bridge.perfStats().markWallStart();
        preload(level, newCells);
        drainBatch(bridge, server, newCells, "minecraft:white_concrete", "ea-e05", 2);
        long mut = bridge.perfStats().worldMutations();
        check(mut == newCells.size(),
                "E05: expected mutations=" + newCells.size() + " got=" + mut);
        for (BlockPos p : oldCells)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                    "E05: old footprint changed at " + p);
        for (BlockPos p : newCells)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                    "E05: new cell not placed at " + p);
    }

    /** E06: owned recolor works; player dirt is not overwritten. EA-R01: revision ≥ 2. */
    private static void e06MaterialAndPlayerProtect(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, BlockPos ownedPos)
            throws Exception {
        check(level.getBlockState(ownedPos).isOf(Blocks.WHITE_CONCRETE),
                "E06: need owned white concrete seed");
        drainBatch(bridge, server, List.of(ownedPos), "minecraft:orange_concrete", "ea-e06-recolor", 3);
        check(level.getBlockState(ownedPos).isOf(Blocks.ORANGE_CONCRETE),
                "E06: owned recolor failed");
        BlockPos playerPos = ownedPos.add(0, 1, 0);
        level.setBlockState(playerPos, Blocks.DIRT.getDefaultState(), 3);
        Method applyPrepared = SyncBridge.class.getDeclaredMethod(
                "applyPrepared", JsonObject.class, boolean.class, boolean.class);
        applyPrepared.setAccessible(true);
        JsonObject op = setOp(playerPos, "minecraft:orange_concrete");
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        boolean ok = (boolean) applyPrepared.invoke(bridge, op, false, owned.containsKey(playerPos));
        check(!ok, "E06: player dirt was overwritten");
        check(level.getBlockState(playerPos).isOf(Blocks.DIRT), "E06: player block changed");
        level.setBlockState(playerPos, Blocks.AIR.getDefaultState(), 3);
    }

    /**
     * E07: after a “shrink” (no release ops — only leave vacated cells alone),
     * previously generated blocks remain in the world.
     */
    private static void e07ShrinkRetainsWorld(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, List<BlockPos> foot)
            throws Exception {
        preload(level, foot);
        drainBatch(bridge, server, foot, "minecraft:white_concrete", "ea-e07-build", 2);
        // Simulate Core non-destructive shrink: do not send release; optionally re-apply subset.
        List<BlockPos> keep = foot.subList(0, Math.max(1, foot.size() / 2));
        // No batch for vacated cells — world must still hold all original blocks.
        for (BlockPos p : foot)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                    "E07: shrink cleared world at " + p + " (must retain without release)");
        // Re-sync remaining desired cells with same material — still retain vacated.
        drainBatch(bridge, server, keep, "minecraft:white_concrete", "ea-e07-keep", 3);
        for (BlockPos p : foot)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                    "E07: vacated footprint lost after keep-only re-sync at " + p);
    }

    /** E08: place at new footprint without releasing old; both remain. EA-R01: revision ≥ 2. */
    private static void e08MoveRetainsOldAndPlacesNew(
            SyncBridge bridge, MinecraftServer server, ServerWorld level,
            List<BlockPos> oldFoot, List<BlockPos> newFoot) throws Exception {
        preload(level, oldFoot);
        drainBatch(bridge, server, oldFoot, "minecraft:white_concrete", "ea-e08-old", 2);
        preload(level, newFoot);
        drainBatch(bridge, server, newFoot, "minecraft:white_concrete", "ea-e08-new", 3);
        for (BlockPos p : oldFoot)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                    "E08: old footprint missing at " + p);
        for (BlockPos p : newFoot)
            check(level.getBlockState(p).isOf(Blocks.WHITE_CONCRETE),
                    "E08: new footprint missing at " + p);
    }

    /**
     * Full PREPARE/APPLY drain. EA-R02: inspect ACK session_id / batch_id / results length
     * and map ok vs skip/conflict against live world before clearing.
     */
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
        if (!(boolean) accept.invoke(bridge, syntheticBatch(batchId, positions, block, revision)))
            throw new AssertionError("acceptBatch failed for " + batchId);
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
        inspectAck(ackObj, bridge, level, positions, block, batchId);
        ack.set(bridge, null);
        batchField.set(bridge, null);
        Field results = SyncBridge.class.getDeclaredField("results");
        results.setAccessible(true);
        results.set(bridge, null);
    }

    /** EA-R02 ACK contract. */
    private static void inspectAck(
            JsonObject ackObj, SyncBridge bridge, ServerWorld level,
            List<BlockPos> positions, String expectedBlock, String batchId) throws Exception {
        String session = String.valueOf(field(bridge, "session"));
        check(session.equals(ackObj.get("session_id").getAsString()),
                "EA-R02: ack session_id mismatch for " + batchId);
        check(batchId.equals(ackObj.get("batch_id").getAsString()),
                "EA-R02: ack batch_id mismatch for " + batchId);
        check(ackObj.has("results") && ackObj.get("results").isJsonArray(),
                "EA-R02: ack missing results for " + batchId);
        JsonArray results = ackObj.getAsJsonArray("results");
        check(results.size() == positions.size(),
                "EA-R02: results.length=" + results.size() + " ops=" + positions.size()
                        + " batch=" + batchId);
        for (int i = 0; i < positions.size(); i++) {
            String result = results.get(i).getAsString();
            BlockPos p = positions.get(i);
            boolean matches = level.getBlockState(p).equals(stateOf(expectedBlock));
            if ("ok".equals(result))
                check(matches, "EA-R02: ok result but world mismatch at " + p + " batch=" + batchId);
            else if ("skipped".equals(result) || "conflict".equals(result)) {
                // skip/conflict: world may retain prior block; must not crash.
                check(result != null && !result.isBlank(),
                        "EA-R02: blank skip/conflict at " + p);
            } else {
                throw new AssertionError("EA-R02: unexpected result=" + result + " at " + p);
            }
        }
    }

    private static net.minecraft.block.BlockState stateOf(String id) {
        return net.minecraft.registry.Registries.BLOCK.get(
                net.minecraft.util.Identifier.of(id)).getDefaultState();
    }

    /** EA-R01: revision-aware synthetic batch. */
    private static JsonObject syntheticBatch(
            String id, List<BlockPos> positions, String block, int revision) {
        JsonObject batch = new JsonObject();
        batch.addProperty("type", "batch");
        batch.addProperty("session_id", "ea-session-1");
        batch.addProperty("batch_id", id);
        batch.addProperty("revision", revision);
        JsonArray ops = new JsonArray();
        for (BlockPos p : positions) ops.add(setOp(p, block));
        batch.add("operations", ops);
        return batch;
    }

    private static JsonObject setOp(BlockPos p, String block) {
        JsonObject op = new JsonObject();
        op.addProperty("op", "set");
        op.addProperty("block", block);
        JsonArray pos = new JsonArray();
        pos.add(p.getX());
        pos.add(p.getY());
        pos.add(p.getZ());
        op.add("pos", pos);
        return op;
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
                case "session" -> "ea-session-1";
                case "worldId" -> "ea-world";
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
            check(sched.heldCount() == 0, "EA-R05: heldCount != 0 after releaseAll");
        } catch (Exception ignored) {
            // best-effort
        }
        for (BlockPos p : cleanup) {
            try {
                if (level.isChunkLoaded(p))
                    level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
            } catch (Exception ignored) {
            }
        }
        try {
            // stop() may leave archive gate held if worker timeout — formal reclaim is E-C.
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
