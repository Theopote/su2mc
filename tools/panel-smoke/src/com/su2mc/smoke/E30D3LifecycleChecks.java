package com.su2mc.smoke;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.su2mc.SyncBridge;
import com.su2mc.persistence.ActivePersistenceTask;
import com.su2mc.persistence.ArchiveDiskGate;
import com.su2mc.persistence.PersistenceContext;
import com.su2mc.persistence.PersistenceWorker;
import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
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
 * E30-D3.1 lifecycle admission (simulated GameTest — not a live multiplayer dimension switch).
 * Covers D3-R01 / R02 / R03 soft holds vs persistence drain.
 */
final class E30D3LifecycleChecks {
    private E30D3LifecycleChecks() {}

    static void run(MinecraftServer server, BlockPos origin) throws Exception {
        ServerWorld level = server.getOverworld();
        ServerPlayerEntity player = server.getPlayerManager().getPlayerList().getFirst();
        UUID playerId = player.getUuid();
        Set<BlockPos> cleanup = new HashSet<>();
        Path dir = Files.createTempDirectory("su2mc-e30d3-");
        SyncBridge bridge = newBridge(server, level, origin, dir, "d31-session", "d31-world", true);
        try {
            bindIdentity(bridge, level, playerId);
            aDimensionGate(bridge, server, level, origin, cleanup, playerId);
            bPlayerLifecycle(bridge, server, level, playerId);
            cSoftParkKeepsPersistence(bridge, server, level, origin, cleanup, playerId);
            dUserPausedStickyAcrossDimension(bridge, server, level, playerId);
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
            deleteDir(dir);
            ArchiveDiskGate.clearAllForTest();
        }
    }

    /** A: leave bound dimension → no mutation; return → resume intent. */
    private static void aDimensionGate(
            SyncBridge bridge, MinecraftServer server, ServerWorld level,
            BlockPos origin, Set<BlockPos> cleanup, UUID playerId) throws Exception {
        List<BlockPos> cells = cells(origin.add(80, 0, 0), 4);
        cleanup.addAll(cells);
        preload(level, cells);
        for (BlockPos p : cells)
            level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        Field ack = SyncBridge.class.getDeclaredField("ack");
        ack.setAccessible(true);
        ack.set(bridge, null);
        // One op per apply group so Soft Hold can interrupt mid-batch.
        SyncBridge.setWalGroupForTest(1);
        int placed;
        try {
            check((boolean) accept.invoke(bridge,
                            syntheticBatch(bridge, "d31-a-mid", cells, "minecraft:white_concrete", 2)),
                    "A: mid-batch accept failed");
            placed = 0;
            for (int i = 0; i < 64 && ack.get(bridge) == null && placed < 1; i++) {
                applyTick.invoke(bridge);
                bridge.drainPersistenceForTest(server);
                placed = countBlock(level, cells, Blocks.WHITE_CONCRETE);
            }
            check(ack.get(bridge) == null, "A: mid-batch already ACK before hold");
            check(placed >= 1, "A: mid-batch never placed a block before hold");
            check(countAir(level, cells) >= 1, "A: mid-batch fully applied before hold");
        } finally {
            SyncBridge.setWalGroupForTest(0);
        }
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        int ownedBefore = owned.size();

        setField(bridge, "anchorDimension", "minecraft:the_nether");
        setField(bridge, "connected", true);
        tickBody(bridge, server);
        check(bridge.lifecycleHoldReason() == SyncBridge.LifecycleHoldReason.OFF_DIMENSION,
                "A: expected OFF_DIMENSION hold");
        check(!bridge.allowsWorldMutation(), "A: mutation still allowed off-dimension");
        check(bridge.allowsPersistenceDrain(), "A: drain blocked off-dimension");
        check(bridge.status().contains("绑定维度"), "A: status missing dimension CTA");

        applyTick.invoke(bridge);
        tickBody(bridge, server);
        check(countBlock(level, cells, Blocks.WHITE_CONCRETE) == placed,
                "A: placed more blocks while off-dimension");
        check(owned.size() == ownedBefore, "A: owned changed while off-dimension");

        setField(bridge, "anchorDimension", level.getRegistryKey().getValue().toString());
        tickBody(bridge, server);
        check(bridge.lifecycleHoldReason() == SyncBridge.LifecycleHoldReason.NONE,
                "A: hold not cleared on return");
        check(owned.size() == ownedBefore, "A: owned wiped on dimension return");
        ack.set(bridge, null);
    }

    /** B: absent / non-creative; absent must not resume. */
    private static void bPlayerLifecycle(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, UUID playerId)
            throws Exception {
        setField(bridge, "anchorDimension", level.getRegistryKey().getValue().toString());
        setField(bridge, "referencePlayer", playerId);
        setField(bridge, "lifecycleHold", SyncBridge.LifecycleHoldReason.NONE);
        setField(bridge, "creativeParked", false);

        // Absent player.
        setField(bridge, "referencePlayer", UUID.randomUUID());
        setField(bridge, "creativeParked", true);
        setField(bridge, "lifecycleHold", SyncBridge.LifecycleHoldReason.NON_CREATIVE);
        tickBody(bridge, server);
        check(bridge.lifecycleHoldReason() == SyncBridge.LifecycleHoldReason.PLAYER_ABSENT,
                "B: absent did not set PLAYER_ABSENT");
        check(!bridge.allowsWorldMutation(), "B: mutation allowed while absent");
        check(!(boolean) field(bridge, "automaticConnect")
                        || bridge.lifecycleHoldReason() == SyncBridge.LifecycleHoldReason.PLAYER_ABSENT,
                "B: absent must not clear hold via resume");

        // Restore identity for later checks.
        setField(bridge, "referencePlayer", playerId);
        Method resume = SyncBridge.class.getDeclaredMethod("resumeFromCreativePark");
        resume.setAccessible(true);
        resume.invoke(bridge);
        check(bridge.lifecycleHoldReason() == SyncBridge.LifecycleHoldReason.NONE, "B: resume clear");
    }

    /**
     * C: soft creative park must not invalidate persistence context or bump generation
     * while a real BEGIN append is in flight.
     */
    private static void cSoftParkKeepsPersistence(
            SyncBridge bridge, MinecraftServer server, ServerWorld level,
            BlockPos origin, Set<BlockPos> cleanup, UUID playerId) throws Exception {
        setField(bridge, "referencePlayer", playerId);
        setField(bridge, "anchorDimension", level.getRegistryKey().getValue().toString());
        Field gen = SyncBridge.class.getDeclaredField("generation");
        gen.setAccessible(true);
        int genBefore = gen.getInt(bridge);
        BlockPos cell = origin.add(90, 0, 0);
        cleanup.add(cell);
        level.getChunk(cell);
        level.setBlockState(cell, Blocks.AIR.getDefaultState(), 3);
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        com.su2mc.persistence.PersistenceIoFault.failNextWrites(64);
        try {
            check((boolean) accept.invoke(bridge,
                            syntheticBatch(bridge, "d31-c-begin", List.of(cell),
                                    "minecraft:light_blue_concrete", 3)),
                    "C: BEGIN-fail accept");
            Object handleBefore = field(bridge, "activePersistence");
            Object futureBefore = field(bridge, "activePersistenceFuture");
            Method park = SyncBridge.class.getDeclaredMethod("parkForNonCreative");
            park.setAccessible(true);
            park.invoke(bridge);

            check(bridge.lifecycleHoldReason() == SyncBridge.LifecycleHoldReason.NON_CREATIVE,
                    "C: park reason");
            check(field(bridge, "activePersistence") == handleBefore,
                    "C: soft park cleared activePersistence");
            check(field(bridge, "activePersistenceFuture") == futureBefore,
                    "C: soft park cleared activePersistenceFuture");
            check(gen.getInt(bridge) == genBefore, "C: soft park bumped generation");
            check(bridge.allowsPersistenceDrain(), "C: drain false after soft park");
            check(!bridge.allowsWorldMutation(), "C: mutation still allowed after soft park");
            check(!(boolean) field(bridge, "batchBeginDurable"), "C: BEGIN became durable under fault");
        } finally {
            com.su2mc.persistence.PersistenceIoFault.clear();
        }
        com.su2mc.ChunkImportScheduler sched =
                (com.su2mc.ChunkImportScheduler) field(bridge, "chunkImports");
        if (sched != null)
            check(sched.heldCount() == 0, "C: tickets held while soft parked");
        Method resume = SyncBridge.class.getDeclaredMethod("resumeFromCreativePark");
        resume.setAccessible(true);
        resume.invoke(bridge);
    }

    /** D: userPaused survives OFF_DIMENSION soft hold/resume. */
    private static void dUserPausedStickyAcrossDimension(
            SyncBridge bridge, MinecraftServer server, ServerWorld level, UUID playerId)
            throws Exception {
        setField(bridge, "referencePlayer", playerId);
        setField(bridge, "userPaused", true);
        setField(bridge, "anchorDimension", "minecraft:the_nether");
        tickBody(bridge, server);
        check(bridge.lifecycleHoldReason() == SyncBridge.LifecycleHoldReason.OFF_DIMENSION,
                "D: off-dimension hold");
        check((boolean) field(bridge, "userPaused"), "D: userPaused cleared on dimension leave");

        setField(bridge, "anchorDimension", level.getRegistryKey().getValue().toString());
        tickBody(bridge, server);
        check((boolean) field(bridge, "userPaused"), "D: userPaused cleared on dimension return");
        check(!bridge.allowsWorldMutation(), "D: mutation allowed while userPaused after return");
        setField(bridge, "userPaused", false);
    }

    private static void bindIdentity(SyncBridge bridge, ServerWorld level, UUID playerId)
            throws Exception {
        setField(bridge, "referencePlayer", playerId);
        setField(bridge, "anchorDimension", level.getRegistryKey().getValue().toString());
        setField(bridge, "lifecycleHold", SyncBridge.LifecycleHoldReason.NONE);
        setField(bridge, "creativeParked", false);
        setField(bridge, "userPaused", false);
        setField(bridge, "connected", true);
    }

    private static void tickBody(SyncBridge bridge, MinecraftServer server) throws Exception {
        Method tickBody = SyncBridge.class.getDeclaredMethod("tickBody", MinecraftServer.class);
        tickBody.setAccessible(true);
        tickBody.invoke(bridge, server);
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
        setField(bridge, "userPaused", false);
        setField(bridge, "lifecycleHold", SyncBridge.LifecycleHoldReason.NONE);
        setField(bridge, "creativeParked", false);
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
        if (withWorker) {
            PersistenceWorker worker = new PersistenceWorker();
            setField(bridge, "persistenceWorker", worker);
            check(ArchiveDiskGate.tryAcquire(state, worker)
                            || ArchiveDiskGate.tryReclaimTerminated(state, worker),
                    "attachWorker: could not acquire archive gate");
        }
        return bridge;
    }

    private static void setField(SyncBridge bridge, String name, Object value) throws Exception {
        Field f = SyncBridge.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(bridge, value);
    }

    private static Object field(SyncBridge bridge, String name) throws Exception {
        Field f = SyncBridge.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(bridge);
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

    private static int countBlock(ServerWorld level, List<BlockPos> cells, net.minecraft.block.Block block) {
        int n = 0;
        for (BlockPos p : cells)
            if (level.getBlockState(p).isOf(block)) n++;
        return n;
    }

    private static int countAir(ServerWorld level, List<BlockPos> cells) {
        int n = 0;
        for (BlockPos p : cells)
            if (level.getBlockState(p).isAir()) n++;
        return n;
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
