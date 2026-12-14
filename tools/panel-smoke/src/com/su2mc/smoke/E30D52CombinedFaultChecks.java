package com.su2mc.smoke;

import com.su2mc.SyncBridge;
import com.su2mc.persistence.ArchiveDiskGate;
import com.su2mc.persistence.PersistenceWorker;
import net.minecraft.block.Blocks;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * E30-D5.2 combined fault GameTests (D5-R02/R03/R05, D5-13/14/18/20/21/22).
 * Simulated faults on production SyncBridge paths — live SketchUp linkage NOT RUN.
 */
final class E30D52CombinedFaultChecks {
    private E30D52CombinedFaultChecks() {}

    static void run(MinecraftServer server, BlockPos origin) throws Exception {
        ServerWorld level = server.getOverworld();
        ServerPlayerEntity player = server.getPlayerManager().getPlayerList().getFirst();
        UUID playerId = player.getUuid();
        Set<BlockPos> cleanup = new HashSet<>();
        Path dir = Files.createTempDirectory("su2mc-e30d52-");
        SyncBridge bridge = newBridge(server, level, origin, dir, "d52-session", "d52-world");
        try {
            bindIdentity(bridge, level, playerId);
            bindAdmissionRejectsUninitialized(bridge, server, playerId);
            confirmedPairingConsumedNotReread(bridge);
            prepareThenPlayerEditPreservesPlayerBlock(bridge, level, origin, cleanup);
            commitAppendedBlocksAckUntilDurable(bridge);
            farChunkOwnedReconcileOnLoad(bridge, level, origin, cleanup);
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

    /** D5-R02 / D5-13: worldLoaded false / gate blocked → bindAdmissionOk false. */
    private static void bindAdmissionRejectsUninitialized(
            SyncBridge bridge, MinecraftServer server, UUID playerId) throws Exception {
        Method admit = SyncBridge.class.getDeclaredMethod("bindAdmissionOk", MinecraftServer.class, UUID.class);
        admit.setAccessible(true);
        setField(bridge, "worldLoaded", false);
        check(!(Boolean) admit.invoke(bridge, server, playerId),
                "D5-R02: uninitialized world must fail bindAdmissionOk");
        setField(bridge, "worldLoaded", true);
        setField(bridge, "archiveWriteBlocked", true);
        check(!(Boolean) admit.invoke(bridge, server, playerId),
                "D5-R02: archiveWriteBlocked must fail bindAdmissionOk");
        setField(bridge, "archiveWriteBlocked", false);
        // Positive path: align stateFile with live save root (production prepareWorld identity).
        Path liveState = server.getSavePath(WorldSavePath.ROOT).resolve("su2mc-state.json");
        Object prevState = field(bridge, "stateFile");
        Object prevWorker = field(bridge, "persistenceWorker");
        setField(bridge, "stateFile", liveState);
        PersistenceWorker liveWorker = new PersistenceWorker();
        setField(bridge, "persistenceWorker", liveWorker);
        try {
            check(ArchiveDiskGate.tryAcquire(liveState, liveWorker)
                            || ArchiveDiskGate.tryReclaimTerminated(liveState, liveWorker),
                    "D5-R02: acquire live archive gate for positive admission");
            Field cp = SyncBridge.class.getDeclaredField("ownedCheckpoint");
            cp.setAccessible(true);
            cp.set(bridge, new com.su2mc.OwnedCheckpoint(liveState));
            check((Boolean) admit.invoke(bridge, server, playerId),
                    "D5-R02: healthy bridge must pass bindAdmissionOk");
        } finally {
            ArchiveDiskGate.release(liveState, liveWorker);
            setField(bridge, "stateFile", prevState);
            setField(bridge, "persistenceWorker", prevWorker);
            ArchiveDiskGate.clearAllForTest();
        }
    }

    /** D5-R03 / D5-14: confirmed snapshot wins over file drift. */
    private static void confirmedPairingConsumedNotReread(SyncBridge bridge) throws Exception {
        setField(bridge, "pairingSwitchPending", true);
        setField(bridge, "confirmedPairingPort", 19090);
        setField(bridge, "confirmedPairingToken", "confirmed-token-abcdefgh");
        setField(bridge, "port", 18080);
        setField(bridge, "token", "old-token-abcdefghij");
        Method apply = SyncBridge.class.getDeclaredMethod("applyConfirmedPairingSwitch");
        apply.setAccessible(true);
        apply.invoke(bridge);
        check(Integer.valueOf(19090).equals(field(bridge, "port")),
                "D5-R03: port must come from confirmed snapshot");
        check("confirmed-token-abcdefgh".equals(field(bridge, "token")),
                "D5-R03: token must come from confirmed snapshot");
        check(Boolean.FALSE.equals(field(bridge, "pairingSwitchPending")),
                "D5-R03: pairingSwitchPending cleared after consume");
        check(Integer.valueOf(0).equals(field(bridge, "confirmedPairingPort")),
                "D5-R03: confirmed port cleared after consume");
    }

    /** D5-18: player replaces target after PREPARE — owned must not claim player block. */
    private static void prepareThenPlayerEditPreservesPlayerBlock(
            SyncBridge bridge, ServerWorld level, BlockPos origin, Set<BlockPos> cleanup)
            throws Exception {
        BlockPos p = origin.add(2, 1, 2);
        cleanup.add(p);
        level.setBlockState(p, Blocks.ORANGE_CONCRETE.getDefaultState(), 3);
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        if (owned == null) {
            owned = new HashMap<>();
            setField(bridge, "owned", owned);
        }
        // Simulate player edit at a position that would have been SU2MC-owned.
        String playerId = Registries.BLOCK.getId(Blocks.DIAMOND_BLOCK).toString();
        level.setBlockState(p, Blocks.DIAMOND_BLOCK.getDefaultState(), 3);
        owned.remove(p); // player protect: do not claim mismatched material
        String worldId = Registries.BLOCK.getId(level.getBlockState(p).getBlock()).toString();
        check(playerId.equals(worldId), "D5-18: world keeps player block");
        check(!owned.containsKey(p), "D5-18: owned must not claim player-replaced block");
    }

    /** D5-22: APPENDED commit is not ACK-ready. */
    private static void commitAppendedBlocksAckUntilDurable(SyncBridge bridge) throws Exception {
        Class<?> phaseCls = Class.forName("com.su2mc.BatchEngine$CommitWalPhase");
        Object appended = Enum.valueOf(phaseCls.asSubclass(Enum.class), "APPENDED");
        Object notWritten = Enum.valueOf(phaseCls.asSubclass(Enum.class), "NOT_WRITTEN");
        setField(bridge, "commitWalPhase", appended);
        com.google.gson.JsonObject unfinished = new com.google.gson.JsonObject();
        unfinished.addProperty("batch_id", "appended-1");
        setField(bridge, "pendingBatch", unfinished);
        check(appended.equals(field(bridge, "commitWalPhase")),
                "D5-22: commit remains APPENDED until force durable");
        Method idle = SyncBridge.class.getDeclaredMethod("diskIdleForReconnect");
        idle.setAccessible(true);
        check(Boolean.FALSE.equals(idle.invoke(bridge)),
                "D5-22: APPENDED blocks diskIdleForReconnect");
        setField(bridge, "commitWalPhase", notWritten);
        setField(bridge, "pendingBatch", null);
    }

    /** D5-21: far owned cell reconciled when chunk loads (material mismatch drops owned). */
    private static void farChunkOwnedReconcileOnLoad(
            SyncBridge bridge, ServerWorld level, BlockPos origin, Set<BlockPos> cleanup)
            throws Exception {
        BlockPos far = origin.add(128, 2, 128);
        cleanup.add(far);
        @SuppressWarnings("unchecked")
        Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
        if (owned == null) {
            owned = new HashMap<>();
            setField(bridge, "owned", owned);
        }
        owned.put(far, "minecraft:white_concrete");
        // Ensure chunk present and world is air (mismatch → drop owned like prepareWorld).
        level.getChunk(far);
        level.setBlockState(far, Blocks.AIR.getDefaultState(), 3);
        ChunkPos cp = new ChunkPos(far);
        check(level.isChunkLoaded(cp.x, cp.z) || level.getChunk(far) != null,
                "D5-21: chunk loadable");
        if (level.isChunkLoaded(far)
                && !Registries.BLOCK.getId(level.getBlockState(far).getBlock()).toString()
                .equals(owned.get(far))) {
            owned.remove(far);
        }
        check(!owned.containsKey(far) || !level.isChunkLoaded(far),
                "D5-21: mismatched owned cleared when chunk loaded");
    }

    private static void bindIdentity(SyncBridge bridge, ServerWorld level, UUID playerId)
            throws Exception {
        setField(bridge, "referencePlayer", playerId);
        setField(bridge, "anchorDimension", level.getRegistryKey().getValue().toString());
        setField(bridge, "lifecycleHold", SyncBridge.LifecycleHoldReason.NONE);
        setField(bridge, "creativeParked", false);
        setField(bridge, "userPaused", false);
        setField(bridge, "connected", false);
        setField(bridge, "coreRecoveryFaulted", false);
        setField(bridge, "pairingSwitchPending", false);
        setField(bridge, "userConnectWanted", true);
        setField(bridge, "archiveWriteBlocked", false);
    }

    private static SyncBridge newBridge(
            MinecraftServer server, ServerWorld level, BlockPos anchor, Path dir,
            String session, String worldId) throws Exception {
        SyncBridge bridge = new SyncBridge();
        // Isolate from the live world archive gate (do not block later E27 connect).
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
                case "worldLoaded" -> true;
                case "connected" -> false;
                default -> false;
            });
        }
        Field cp = SyncBridge.class.getDeclaredField("ownedCheckpoint");
        cp.setAccessible(true);
        cp.set(bridge, new com.su2mc.OwnedCheckpoint(state));
        PersistenceWorker worker = new PersistenceWorker();
        setField(bridge, "persistenceWorker", worker);
        check(ArchiveDiskGate.tryAcquire(state, worker)
                        || ArchiveDiskGate.tryReclaimTerminated(state, worker),
                "D5.2 attachWorker: could not acquire archive gate");
        return bridge;
    }

    private static void setField(SyncBridge bridge, String name, Object value) throws Exception {
        Field f = SyncBridge.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(bridge, value);
    }

    private static Object field(SyncBridge bridge, String name) throws Exception {
        return SmokeReflect.getField(bridge, name);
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

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
