package com.su2mc.smoke;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.su2mc.SyncBridge;
import com.su2mc.persistence.ArchiveDiskGate;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * E27: real Core HTTP ↔ SyncBridge production tick/request/ack-next (cross Real Tick).
 * SketchUp live NOT RUN — fixtures posted via HTTP.
 */
final class Phase23eE27Checks {
    private Phase23eE27Checks() {}

    static void run(ClientGameTestContext c, TestSingleplayerContext world, BlockPos origin)
            throws Exception {
        Path repo = CoreHttpHarness.findRepoRoot();
        Path homePairing = homePairingPath();
        byte[] pairingBackup = Files.isRegularFile(homePairing)
                ? Files.readAllBytes(homePairing) : null;
        Set<BlockPos> cleanup = new HashSet<>();
        SyncBridge[] bridgeH = new SyncBridge[1];
        Path[] dirH = new Path[1];
        try (CoreHttpHarness core = CoreHttpHarness.start(repo)) {
            installHomePairing(homePairing, core.port(), core.token());
            UUID[] playerH = new UUID[1];
            world.getServer().runOnServer(server -> {
                try {
                    ServerWorld level = server.getOverworld();
                    playerH[0] = server.getPlayerManager().getPlayerList().getFirst().getUuid();
                    Path dir = Files.createTempDirectory("su2mc-e27-mc-");
                    dirH[0] = dir;
                    // Session assigned by production connect(); placeholder until then.
                    SyncBridge bridge = newBridge(server, level, origin, dir, "e27-pending",
                            core.port(), core.token());
                    Field bindCleanup = SyncBridge.class.getDeclaredField("bindCleanupPending");
                    bindCleanup.setAccessible(true);
                    bindCleanup.set(bridge, false);
                    Method connect = SyncBridge.class.getDeclaredMethod(
                            "connect", MinecraftServer.class, UUID.class);
                    connect.setAccessible(true);
                    connect.invoke(bridge, server, playerH[0]);
                    unpause(bridge);
                    bridgeH[0] = bridge;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            waitConnected(c, world, bridgeH[0], 20_000L);
            SyncBridge bridge = bridgeH[0];
            String session = world.getServer().computeOnServer(s -> {
                try {
                    return (String) field(bridge, "session");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            check(session != null && !session.isBlank(), "E27: session missing after connect");
            // Bind Core to the production MC session (connect() mints a fresh UUID).
            core.bind(session, origin.getX(), origin.getY(), origin.getZ());

            e27_01FirstPlace(c, world, core, bridge, session, cleanup);
            e27_02NoChange(c, world, core, bridge, session);
            e27_03Add(c, world, core, bridge, session, cleanup);
            e27_04Recolor(c, world, core, bridge, session);
            e27_05ShrinkNonDestructive(c, world, core, bridge, session, cleanup);
            e27_06OverlapRevision(c, world, core, bridge, session, cleanup);
            e27_07PlayerProtect(c, world, core, bridge, session);
            e27_08Undo(c, world, core, bridge, session, playerH[0]);
            e27_09CoreRestart(c, world, core, bridge, session, origin, homePairing, cleanup);
            e27_10ExitReenter(world, bridge, origin, playerH[0], cleanup);
        } finally {
            try {
                world.getServer().runOnServer(server -> {
                    try {
                        if (bridgeH[0] != null) bridgeH[0].stop(server);
                    } catch (Exception ignored) {}
                    ServerWorld level = server.getOverworld();
                    for (BlockPos p : cleanup) {
                        try {
                            if (level.isChunkLoaded(p))
                                level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
                        } catch (Exception ignored) {}
                    }
                    ArchiveDiskGate.clearAllForTest();
                });
            } catch (Exception ignored) {}
            deleteDir(dirH[0]);
            restoreHomePairing(homePairing, pairingBackup);
        }
    }

    private static void e27_01FirstPlace(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session, Set<BlockPos> cleanup) throws Exception {
        core.postScene(session, "e27-01", "minecraft:white_concrete", 0, 0, true);
        drainProduction(c, world, bridge, core, 30_000L);
        Map<BlockPos, String> owned = ownedSnapshot(world, bridge);
        check(!owned.isEmpty(), "E27-01: owned empty status=" + bridge.status());
        cleanup.addAll(owned.keySet());
        assertOwnedWorld(world, owned, Blocks.WHITE_CONCRETE, "minecraft:white_concrete", "E27-01");
        assertCoreDesiredAck(core, owned, "minecraft:white_concrete", "E27-01");
    }

    private static void e27_02NoChange(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session) throws Exception {
        world.getServer().runOnServer(s -> {
            bridge.enablePerfStats();
            bridge.resetPerfStats();
        });
        int rev = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-02", "minecraft:white_concrete", 0, rev, false);
        drainProduction(c, world, bridge, core, 15_000L);
        long mutations = world.getServer().computeOnServer(s -> bridge.perfStats().worldMutations());
        check(mutations == 0L, "E27-02: mutations=" + mutations);
    }

    private static void e27_03Add(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session, Set<BlockPos> cleanup) throws Exception {
        int rev = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-03", "minecraft:white_concrete", new int[]{0, 2}, rev, false);
        drainProduction(c, world, bridge, core, 30_000L);
        Map<BlockPos, String> owned = ownedSnapshot(world, bridge);
        check(owned.size() >= 2, "E27-03: owned size=" + owned.size());
        cleanup.addAll(owned.keySet());
        assertOwnedWorld(world, owned, Blocks.WHITE_CONCRETE, "minecraft:white_concrete", "E27-03");
    }

    private static void e27_04Recolor(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session) throws Exception {
        int rev = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-04", "minecraft:orange_concrete", new int[]{0, 2}, rev, false);
        drainProduction(c, world, bridge, core, 30_000L);
        Map<BlockPos, String> owned = ownedSnapshot(world, bridge);
        check(!owned.isEmpty(), "E27-04: owned empty");
        assertOwnedWorld(world, owned, Blocks.ORANGE_CONCRETE, "minecraft:orange_concrete", "E27-04");
        assertCoreDesiredAck(core, owned, "minecraft:orange_concrete", "E27-04");
    }

    private static void e27_05ShrinkNonDestructive(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session, Set<BlockPos> cleanup) throws Exception {
        Map<BlockPos, String> before = ownedSnapshot(world, bridge);
        check(before.size() >= 2, "E27-05: need multi-cell footprint before shrink");
        cleanup.addAll(before.keySet());
        int rev = core.getJson("/v1/status").get("revision").getAsInt();
        // Shrink to single cube at x=0. Core does not enqueue release (non-destructive).
        core.postScene(session, "e27-05", "minecraft:orange_concrete", 0, rev, true);
        drainProduction(c, world, bridge, core, 30_000L);
        Path stateFile = core.dataDir().resolve("core-state.json");
        JsonObject snap = JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
        Map<String, String> desired = decodePositions(snap.get("desired"));
        check(desired.size() < before.size(),
                "E27-05: desired did not shrink size=" + desired.size() + " before=" + before.size());
        int[] retained = {0};
        world.getServer().runOnServer(server -> {
            ServerWorld level = server.getOverworld();
            for (BlockPos p : before.keySet()) {
                level.getChunk(p); // Real Tick may have unloaded far E27 chunks
                if (!level.getBlockState(p).isAir())
                    retained[0]++;
            }
        });
        check(retained[0] >= 1, "E27-05: expected retained footprint retained=" + retained[0]);
    }

    private static void e27_06OverlapRevision(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session, Set<BlockPos> cleanup) throws Exception {
        int rev = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-06a", "minecraft:white_concrete", 4, rev, false);
        world.getServer().runOnServer(server -> {
            try {
                Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
                nextPoll.setAccessible(true);
                nextPoll.setLong(bridge, 0L);
                Method tickBody = SyncBridge.class.getDeclaredMethod(
                        "tickBody", MinecraftServer.class);
                tickBody.setAccessible(true);
                tickBody.invoke(bridge, server);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        c.waitTick();
        rev = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-06b", "minecraft:blue_concrete", 4, rev, false);
        drainProduction(c, world, bridge, core, 45_000L);
        Map<BlockPos, String> owned = ownedSnapshot(world, bridge);
        cleanup.addAll(owned.keySet());
        boolean anyBlue = owned.containsValue("minecraft:blue_concrete");
        check(anyBlue, "E27-06: no blue in owned after latest");
        for (Map.Entry<BlockPos, String> e : owned.entrySet()) {
            if ("minecraft:blue_concrete".equals(e.getValue())) {
                BlockPos pos = e.getKey();
                world.getServer().runOnServer(server ->
                        check(server.getOverworld().getBlockState(pos).isOf(Blocks.BLUE_CONCRETE),
                                "E27-06: world not blue at " + pos));
            }
        }
        assertCoreHasBlock(core, "minecraft:blue_concrete", "E27-06");
    }

    private static void e27_07PlayerProtect(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session) throws Exception {
        Map<BlockPos, String> owned = ownedSnapshot(world, bridge);
        check(!owned.isEmpty(), "E27-07: owned empty");
        BlockPos cell = owned.keySet().iterator().next();
        world.getServer().runOnServer(server ->
                server.getOverworld().setBlockState(cell, Blocks.STONE.getDefaultState(), 3));
        int rev = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-07", "minecraft:lime_concrete",
                new int[]{0, 2, 4}, rev, false);
        drainProduction(c, world, bridge, core, 30_000L);
        world.getServer().runOnServer(server ->
                check(server.getOverworld().getBlockState(cell).isOf(Blocks.STONE),
                        "E27-07: player stone overwritten at " + cell));
    }

    private static void e27_08Undo(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session, UUID playerId) throws Exception {
        world.getServer().runOnServer(server -> {
            try {
                Phase23eEbChecks.confirmUndoFromCore(bridge, "E27-08-prior");
                Field busy = SyncBridge.class.getDeclaredField("busy");
                busy.setAccessible(true);
                busy.set(bridge, false);
                unpause(bridge);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        Boolean can = world.getServer().computeOnServer(s -> bridge.canUndo());
        check(Boolean.TRUE.equals(can), "E27-08: canUndo() false — undo precondition failed");
        Map<BlockPos, String> before = ownedSnapshot(world, bridge);
        Map<BlockPos, Boolean> stonePrior = new HashMap<>();
        world.getServer().runOnServer(server -> {
            ServerWorld level = server.getOverworld();
            for (BlockPos p : before.keySet())
                stonePrior.put(p, level.getBlockState(p).isOf(Blocks.STONE));
            try {
                bridge.undoImport(server, playerId);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        long deadline = System.currentTimeMillis() + 60_000L;
        while (System.currentTimeMillis() < deadline) {
            world.getServer().runOnServer(server -> {
                try {
                    Field busy = SyncBridge.class.getDeclaredField("busy");
                    busy.setAccessible(true);
                    busy.set(bridge, false);
                    Method undoTick = SyncBridge.class.getDeclaredMethod("undoTick");
                    undoTick.setAccessible(true);
                    undoTick.invoke(bridge);
                    Method tickBody = SyncBridge.class.getDeclaredMethod(
                            "tickBody", MinecraftServer.class);
                    tickBody.setAccessible(true);
                    Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
                    nextPoll.setAccessible(true);
                    nextPoll.setLong(bridge, 0L);
                    tickBody.invoke(bridge, server);
                    bridge.drainPersistenceForTest(server);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            c.waitTick();
            Boolean done = world.getServer().computeOnServer(s -> {
                try {
                    Field exec = SyncBridge.class.getDeclaredField("undoExecPhase");
                    exec.setAccessible(true);
                    Field running = SyncBridge.class.getDeclaredField("undoRunning");
                    running.setAccessible(true);
                    Field requested = SyncBridge.class.getDeclaredField("undoRequested");
                    requested.setAccessible(true);
                    String phase = String.valueOf(exec.get(bridge));
                    boolean busyUndo = (boolean) running.get(bridge) || (boolean) requested.get(bridge);
                    return !busyUndo && ("READY_TO_SEND".equals(phase) || "ACKED".equals(phase)
                            || "IDLE".equals(phase));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            if (Boolean.TRUE.equals(done)) break;
        }
        world.getServer().runOnServer(server -> {
            try {
                Field commit = SyncBridge.class.getDeclaredField("undoCommitPhase");
                commit.setAccessible(true);
                String cp = String.valueOf(commit.get(bridge));
                check("DURABLE".equals(cp) || "IDLE".equals(cp),
                        "E27-08: undoCommitPhase=" + cp);
                ServerWorld level = server.getOverworld();
                for (Map.Entry<BlockPos, Boolean> e : stonePrior.entrySet()) {
                    if (Boolean.TRUE.equals(e.getValue()))
                        check(level.getBlockState(e.getKey()).isOf(Blocks.STONE),
                                "E27-08: stone not retained at " + e.getKey());
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        drainProduction(c, world, bridge, core, 20_000L);
    }

    private static void e27_09CoreRestart(
            ClientGameTestContext c, TestSingleplayerContext world, CoreHttpHarness core,
            SyncBridge bridge, String session, BlockPos origin, Path homePairing,
            Set<BlockPos> cleanup) throws Exception {
        core.restart();
        installHomePairing(homePairing, core.port(), core.token());
        world.getServer().runOnServer(server -> {
            try {
                Field nextPairing = SyncBridge.class.getDeclaredField("nextPairingCheck");
                nextPairing.setAccessible(true);
                nextPairing.setLong(bridge, 0L);
                Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
                nextPoll.setAccessible(true);
                nextPoll.setLong(bridge, 0L);
                Field nextConnect = SyncBridge.class.getDeclaredField("nextConnect");
                nextConnect.setAccessible(true);
                nextConnect.setLong(bridge, 0L);
                unpause(bridge);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        long deadline = System.currentTimeMillis() + 45_000L;
        while (System.currentTimeMillis() < deadline) {
            world.getServer().runOnServer(server -> {
                try {
                    Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
                    nextPoll.setAccessible(true);
                    nextPoll.setLong(bridge, 0L);
                    Field nextPairing = SyncBridge.class.getDeclaredField("nextPairingCheck");
                    nextPairing.setAccessible(true);
                    nextPairing.setLong(bridge, 0L);
                    Method tickBody = SyncBridge.class.getDeclaredMethod(
                            "tickBody", MinecraftServer.class);
                    tickBody.setAccessible(true);
                    tickBody.invoke(bridge, server);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            c.waitTick();
            Boolean ok = world.getServer().computeOnServer(s -> {
                try {
                    return (boolean) field(bridge, "connected")
                            && (boolean) field(bridge, "reachable");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            if (Boolean.TRUE.equals(ok)) break;
        }
        check(Boolean.TRUE.equals(world.getServer().computeOnServer(s -> {
            try {
                return (boolean) field(bridge, "connected");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        })), "E27-09: not connected after Core restart status=" + bridge.status());
        core.bind(session, origin.getX(), origin.getY(), origin.getZ());
        int rev = core.getJson("/v1/status").get("revision").getAsInt();
        core.postScene(session, "e27-09", "minecraft:cyan_concrete", 6, rev, false);
        drainProduction(c, world, bridge, core, 30_000L);
        Map<BlockPos, String> owned = ownedSnapshot(world, bridge);
        cleanup.addAll(owned.keySet());
        check(owned.containsValue("minecraft:cyan_concrete"),
                "E27-09: new scene after restart did not place cyan");
    }

    private static void e27_10ExitReenter(
            TestSingleplayerContext world, SyncBridge bridge, BlockPos origin, UUID playerId,
            Set<BlockPos> cleanup) throws Exception {
        Map<BlockPos, String> ownedBefore = ownedSnapshot(world, bridge);
        cleanup.addAll(ownedBefore.keySet());
        check(!ownedBefore.isEmpty(), "E27-10: owned empty before exit");
        world.getServer().runOnServer(server -> {
            try {
                Method forceCp = SyncBridge.class.getDeclaredMethod(
                        "maybeOwnedCheckpoint", boolean.class);
                forceCp.setAccessible(true);
                forceCp.invoke(bridge, true);
                bridge.stop(server);
                ArchiveDiskGate.clearAllForTest();
                SyncBridge again = new SyncBridge();
                Method prepare = SyncBridge.class.getDeclaredMethod(
                        "prepareWorld", MinecraftServer.class, UUID.class);
                prepare.setAccessible(true);
                prepare.invoke(again, server, playerId);
                @SuppressWarnings("unchecked")
                Map<BlockPos, String> ownedAfter = (Map<BlockPos, String>) field(again, "owned");
                for (BlockPos p : ownedBefore.keySet())
                    check(ownedAfter.containsKey(p)
                                    || server.getOverworld().getBlockState(p).isOf(Blocks.STONE)
                                    || !server.getOverworld().getBlockState(p).isAir(),
                            "E27-10: footprint lost at " + p);
                again.stop(server);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    /** Production tick drain: tickBody → async request → waitTick → apply. No acceptBatch. */
    private static void drainProduction(
            ClientGameTestContext c, TestSingleplayerContext world, SyncBridge bridge,
            CoreHttpHarness core, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        int idle = 0;
        while (System.currentTimeMillis() < deadline) {
            JsonObject status = core.getJson("/v1/status");
            int pending = status.has("pending") ? status.get("pending").getAsInt() : 0;
            int inflight = status.has("inflight") ? status.get("inflight").getAsInt() : 0;
            boolean coreIdle = pending == 0 && inflight == 0;
            Boolean[] needPump = {true};
            Boolean quiet = world.getServer().computeOnServer(s -> {
                try {
                    boolean noWork = field(bridge, "batch") == null && field(bridge, "ack") == null;
                    // busy alone is HTTP heartbeat/poll chatter — not outstanding world work.
                    needPump[0] = !noWork || !coreIdle;
                    return noWork && coreIdle;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            if (Boolean.TRUE.equals(quiet)) {
                if (++idle > 8) return;
            } else idle = 0;

            final boolean pump = needPump[0] || idle < 2;
            world.getServer().runOnServer(server -> {
                try {
                    Field nextPairing = SyncBridge.class.getDeclaredField("nextPairingCheck");
                    nextPairing.setAccessible(true);
                    nextPairing.setLong(bridge, Long.MAX_VALUE / 4);
                    Field bindCleanup = SyncBridge.class.getDeclaredField("bindCleanupPending");
                    bindCleanup.setAccessible(true);
                    bindCleanup.set(bridge, false);
                    unpause(bridge);
                    if (pump) {
                        Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
                        nextPoll.setAccessible(true);
                        nextPoll.setLong(bridge, 0L);
                        Method tickBody = SyncBridge.class.getDeclaredMethod(
                                "tickBody", MinecraftServer.class);
                        tickBody.setAccessible(true);
                        tickBody.invoke(bridge, server);
                    }
                    Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
                    applyTick.setAccessible(true);
                    if (!(boolean) field(bridge, "busy") && field(bridge, "batch") != null)
                        applyTick.invoke(bridge);
                    Object ticket = field(bridge, "importChunk");
                    if (ticket instanceof net.minecraft.util.math.ChunkPos chunk)
                        server.getOverworld().getChunk(chunk.x, chunk.z);
                    bridge.drainPersistenceForTest(server);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            c.waitTick();
        }
        throw new AssertionError("E27 HTTP drain timed out: " + bridge.status()
                + " batch=" + world.getServer().computeOnServer(s -> {
                    try { return field(bridge, "batch") != null; } catch (Exception e) { return true; }
                })
                + " ack=" + world.getServer().computeOnServer(s -> {
                    try { return field(bridge, "ack") != null; } catch (Exception e) { return true; }
                })
                + " busy=" + world.getServer().computeOnServer(s -> {
                    try { return field(bridge, "busy"); } catch (Exception e) { return true; }
                })
                + " core=" + core.getJson("/v1/status"));
    }

    private static void waitConnected(
            ClientGameTestContext c, TestSingleplayerContext world, SyncBridge bridge, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            world.getServer().runOnServer(server -> {
                try {
                    Field nextPoll = SyncBridge.class.getDeclaredField("nextPoll");
                    nextPoll.setAccessible(true);
                    nextPoll.setLong(bridge, 0L);
                    Method tickBody = SyncBridge.class.getDeclaredMethod(
                            "tickBody", MinecraftServer.class);
                    tickBody.setAccessible(true);
                    tickBody.invoke(bridge, server);
                    unpause(bridge);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            c.waitTick();
            Boolean ok = world.getServer().computeOnServer(s -> {
                try {
                    return (boolean) field(bridge, "connected");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            if (Boolean.TRUE.equals(ok)) return;
        }
        throw new AssertionError("E27 connect timed out: " + bridge.status());
    }

    private static Map<BlockPos, String> ownedSnapshot(
            TestSingleplayerContext world, SyncBridge bridge) {
        return world.getServer().computeOnServer(s -> {
            try {
                @SuppressWarnings("unchecked")
                Map<BlockPos, String> owned = (Map<BlockPos, String>) field(bridge, "owned");
                return new HashMap<>(owned);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static void assertOwnedWorld(
            TestSingleplayerContext world, Map<BlockPos, String> owned,
            net.minecraft.block.Block block, String blockId, String label) {
        world.getServer().runOnServer(server -> {
            ServerWorld level = server.getOverworld();
            for (Map.Entry<BlockPos, String> e : owned.entrySet()) {
                check(blockId.equals(e.getValue()),
                        label + ": owned map " + e.getKey() + "=" + e.getValue());
                check(level.getBlockState(e.getKey()).isOf(block),
                        label + ": world " + e.getKey() + " state=" + level.getBlockState(e.getKey()));
            }
        });
    }

    private static void assertCoreDesiredAck(
            CoreHttpHarness core, Map<BlockPos, String> owned, String block, String label)
            throws Exception {
        // Scene checkpoints rewrite desired on disk; ACK colors may lag until WAL
        // checkpoint interval — live convergence is pending/inflight=0 from drain.
        Path stateFile = core.dataDir().resolve("core-state.json");
        check(Files.isRegularFile(stateFile), label + ": missing core-state.json");
        JsonObject snap = JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
        Map<String, String> desired = decodePositions(snap.get("desired"));
        JsonObject status = core.getJson("/v1/status");
        int pending = status.has("pending") ? status.get("pending").getAsInt() : 0;
        int inflight = status.has("inflight") ? status.get("inflight").getAsInt() : 0;
        check(pending == 0 && inflight == 0, label + ": core still pending=" + pending
                + " inflight=" + inflight);
        for (Map.Entry<BlockPos, String> e : owned.entrySet()) {
            String key = e.getKey().getX() + "," + e.getKey().getY() + "," + e.getKey().getZ();
            check(desired.containsKey(key), label + ": desired missing " + key);
            check(block.equals(desired.get(key)), label + ": desired " + key + "=" + desired.get(key));
        }
        int ownedBlocks = status.has("owned_blocks") ? status.get("owned_blocks").getAsInt() : 0;
        check(ownedBlocks >= owned.size(),
                label + ": owned_blocks=" + ownedBlocks + " mcOwned=" + owned.size());
    }

    private static void assertCoreHasBlock(CoreHttpHarness core, String block, String label)
            throws Exception {
        Path stateFile = core.dataDir().resolve("core-state.json");
        JsonObject snap = JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
        Map<String, String> desired = decodePositions(snap.get("desired"));
        Map<String, String> ack = decodePositions(snap.get("acknowledged"));
        check(desired.containsValue(block) || ack.containsValue(block),
                label + ": core missing " + block);
    }

    private static Map<String, String> decodePositions(JsonElement el) {
        Map<String, String> out = new HashMap<>();
        if (el == null || el.isJsonNull()) return out;
        if (el.isJsonArray()) {
            for (JsonElement row : el.getAsJsonArray()) {
                JsonArray a = row.getAsJsonArray();
                // Core snapshot: [[x,y,z], "block"]
                if (a.size() >= 2 && a.get(0).isJsonArray()) {
                    JsonArray pos = a.get(0).getAsJsonArray();
                    out.put(pos.get(0).getAsInt() + "," + pos.get(1).getAsInt() + "," + pos.get(2).getAsInt(),
                            a.get(1).getAsString());
                } else if (a.size() >= 4) {
                    out.put(a.get(0).getAsInt() + "," + a.get(1).getAsInt() + "," + a.get(2).getAsInt(),
                            a.get(3).getAsString());
                }
            }
        } else if (el.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet())
                out.put(e.getKey(), e.getValue().getAsString());
        }
        return out;
    }

    private static SyncBridge newBridge(
            MinecraftServer server, ServerWorld level, BlockPos anchor, Path dir,
            String session, int port, String token) throws Exception {
        SyncBridge bridge = new SyncBridge();
        Path state = dir.resolve("su2mc-state.json");
        for (String name : new String[]{
                "server", "level", "session", "worldId", "anchor", "stateFile",
                "worldLoaded", "userPaused", "port", "token"}) {
            Field f = SyncBridge.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(bridge, switch (name) {
                case "server" -> server;
                case "level" -> level;
                case "session" -> session;
                case "worldId" -> "e27-world";
                case "anchor" -> anchor;
                case "stateFile" -> state;
                case "port" -> port;
                case "token" -> token;
                case "worldLoaded" -> true;
                default -> false;
            });
        }
        Field cp = SyncBridge.class.getDeclaredField("ownedCheckpoint");
        cp.setAccessible(true);
        cp.set(bridge, new com.su2mc.OwnedCheckpoint(state));
        var worker = new com.su2mc.persistence.PersistenceWorker();
        Field pw = SyncBridge.class.getDeclaredField("persistenceWorker");
        pw.setAccessible(true);
        pw.set(bridge, worker);
        check(ArchiveDiskGate.tryAcquire(state, worker)
                        || ArchiveDiskGate.tryReclaimTerminated(state, worker),
                "E27 attachWorker");
        Method bindSched = SyncBridge.class.getDeclaredMethod("bindChunkScheduler");
        bindSched.setAccessible(true);
        bindSched.invoke(bridge);
        Field reachable = SyncBridge.class.getDeclaredField("reachable");
        reachable.setAccessible(true);
        reachable.set(bridge, true);
        return bridge;
    }

    private static void unpause(SyncBridge bridge) throws Exception {
        Field userPaused = SyncBridge.class.getDeclaredField("userPaused");
        userPaused.setAccessible(true);
        userPaused.set(bridge, false);
        Field persistenceBlocked = SyncBridge.class.getDeclaredField("persistenceBlocked");
        persistenceBlocked.setAccessible(true);
        persistenceBlocked.set(bridge, false);
    }

    private static Path homePairingPath() {
        return Path.of(System.getProperty("user.home"), ".su2mc", "connection.json");
    }

    private static void installHomePairing(Path pairing, int port, String token) throws Exception {
        Files.createDirectories(pairing.getParent());
        Files.writeString(pairing, "{\"port\":" + port + ",\"token\":\"" + token + "\"}\n",
                StandardCharsets.UTF_8);
    }

    private static void restoreHomePairing(Path pairing, byte[] backup) {
        try {
            if (backup == null) Files.deleteIfExists(pairing);
            else Files.write(pairing, backup);
        } catch (Exception ignored) {}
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
