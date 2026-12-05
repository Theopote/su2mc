package com.su2mc.smoke;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.su2mc.SyncBridge;
import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 2.3a synthetic batch benchmarks. Default CI runs S1 (~1k). Larger scenes
 * require {@code SU2MC_MC_PERF=1} / {@code SU2MC_MC_PERF_LARGE=1}.
 */
final class McPerfBaseline {
    private McPerfBaseline() {}

    static void run(MinecraftServer server, BlockPos anchor) throws Exception {
        boolean perf = "1".equals(System.getenv("SU2MC_MC_PERF"))
                || "1".equals(System.getenv("SU2MC_MC_PERF_LARGE"));
        boolean large = "1".equals(System.getenv("SU2MC_MC_PERF_LARGE"));
        Map<String, JsonObject> rows = new LinkedHashMap<>();

        rows.put("S1_1k_loaded", drainScene(server, anchor, 1000, "S1", false, true, true));
        assertMetric(rows.get("S1_1k_loaded"));

        runPreparedChunkRecheck(server, anchor);

        if (perf) {
            // Keep large grids centered on the player so the harness can preload chunks.
            rows.put("S2_10k_loaded", drainScene(server, anchor.withY(anchor.getY() + 2), 10_000, "S2", false, true, true));
            rows.put("S5_material_replace", materialReplace(server, anchor.withY(anchor.getY() + 4), 1000));
            rows.put("S6_undo_subset", drainScene(server, anchor.withY(anchor.getY() + 6), 512, "S6", false, true, true));
            // T06: modest unloaded region (no preload) vs S1 preloaded — chunk_wait_ticks.
            rows.put("S4_nearby_unloaded", drainScene(server, anchor.add(128, 0, 128), 256, "S4n", true, true, false));
        }
        if (large) {
            rows.put("S3_100k_loaded", drainScene(server, anchor.withY(anchor.getY() + 8), 100_000, "S3", false, true, true));
            rows.put("S4_distant_chunks", drainScene(server, anchor.add(512, 0, 512), 2048, "S4", true, true, false));
        }

        Path repoRoot = Path.of("").toAbsolutePath();
        // GameTest cwd is typically .su2mc/panel-gametest — walk up to the repo root.
        while (repoRoot != null && !Files.isRegularFile(repoRoot.resolve("docs").resolve("validation.md"))) {
            repoRoot = repoRoot.getParent();
        }
        if (repoRoot == null) repoRoot = Path.of("").toAbsolutePath();
        Path outDir = repoRoot.resolve(".su2mc");
        Files.createDirectories(outDir);
        JsonObject report = new JsonObject();
        for (var e : rows.entrySet()) report.add(e.getKey(), e.getValue());
        Files.writeString(outDir.resolve("mc-baseline-latest.json"),
                new GsonBuilder().setPrettyPrinting().create().toJson(report), StandardCharsets.UTF_8);
        if ("1".equals(System.getenv("SU2MC_MC_PERF_WRITE_DOCS"))) {
            writeDocs(repoRoot.resolve("docs").resolve("phase23a-mc-baseline.md"), report);
        }
    }

    private static void assertMetric(JsonObject sample) {
        if (sample.get("state_write_calls").getAsLong() < 2)
            throw new AssertionError("expected >=2 state writes per scene (prepare+clear)");
        if (!sample.has("apply_tick_ms"))
            throw new AssertionError("missing apply_tick_ms");
    }

    private static JsonObject drainScene(MinecraftServer server, BlockPos origin, int count, String label,
                                        boolean distant, boolean cleanup, boolean preload) throws Exception {
        ServerWorld level = server.getOverworld();
        Path dir = Files.createTempDirectory("su2mc-mcperf-" + label + "-");
        SyncBridge bridge = newBridge(server, level, origin, dir);
        bridge.enablePerfStats();
        bridge.resetPerfStats();
        bridge.perfStats().markWallStart();

        List<BlockPos> positions = grid(origin, count);
        if (preload) preloadChunks(level, positions);
        int batchSize = 512;
        int batchId = 0;
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        for (int offset = 0; offset < positions.size(); ) {
            int end = Math.min(positions.size(), offset + batchSize);
            JsonObject batch = syntheticBatch("perf-" + label + "-" + batchId++, positions.subList(offset, end), "minecraft:white_concrete");
            if (!(boolean) accept.invoke(bridge, batch))
                throw new AssertionError("acceptBatch failed for " + label);
            driveUntilAck(bridge, server, distant ? 20_000 : 8_000);
            clearAck(bridge);
            offset = end;
        }
        JsonObject snap = bridge.perfSnapshot();
        snap.addProperty("scene", label);
        snap.addProperty("target_blocks", count);
        snap.addProperty("distant", distant);
        snap.addProperty("preloaded", preload);
        if (cleanup) {
            for (BlockPos p : positions) {
                if (level.isChunkLoaded(p)) level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
            }
        }
        return snap;
    }

    private static JsonObject materialReplace(MinecraftServer server, BlockPos origin, int count) throws Exception {
        ServerWorld level = server.getOverworld();
        Path dir = Files.createTempDirectory("su2mc-mcperf-S5-");
        SyncBridge bridge = newBridge(server, level, origin, dir);
        List<BlockPos> positions = grid(origin, count);
        preloadChunks(level, positions);
        bridge.enablePerfStats();
        bridge.resetPerfStats();
        bridge.perfStats().markWallStart();
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        // validateBatch caps at 512 ops — seed then recolor in the same sized chunks.
        int batchSize = 512;
        int batchId = 0;
        for (int offset = 0; offset < positions.size(); ) {
            int end = Math.min(positions.size(), offset + batchSize);
            List<BlockPos> slice = positions.subList(offset, end);
            if (!(boolean) accept.invoke(bridge, syntheticBatch("perf-S5-seed-" + batchId, slice, "minecraft:white_concrete")))
                throw new AssertionError("S5 seed acceptBatch failed at offset " + offset);
            driveUntilAck(bridge, server, 8_000);
            clearAck(bridge);
            if (!(boolean) accept.invoke(bridge, syntheticBatch("perf-S5-recolor-" + batchId, slice, "minecraft:orange_concrete")))
                throw new AssertionError("S5 recolor acceptBatch failed at offset " + offset);
            driveUntilAck(bridge, server, 8_000);
            clearAck(bridge);
            batchId++;
            offset = end;
        }
        JsonObject snap = bridge.perfSnapshot();
        snap.addProperty("scene", "S5");
        snap.addProperty("target_blocks", count);
        for (BlockPos p : positions) {
            if (level.isChunkLoaded(p)) level.setBlockState(p, Blocks.AIR.getDefaultState(), 3);
        }
        return snap;
    }

    private static void runPreparedChunkRecheck(MinecraftServer server, BlockPos anchor) throws Exception {
        ServerWorld level = server.getOverworld();
        Path dir = Files.createTempDirectory("su2mc-prepared-recheck-");
        BlockPos far = anchor.add(2048, 0, 2048);
        SyncBridge bridge = newBridge(server, level, far, dir);
        Method accept = SyncBridge.class.getDeclaredMethod("acceptBatch", JsonObject.class);
        accept.setAccessible(true);
        accept.invoke(bridge, syntheticBatch("prepared-recheck", List.of(far), "minecraft:white_concrete"));
        Field batchField = SyncBridge.class.getDeclaredField("batch");
        batchField.setAccessible(true);
        JsonObject pending = (JsonObject) batchField.get(bridge);
        pending.getAsJsonArray("op_states").set(0, new JsonPrimitive("PREPARED"));
        pending.getAsJsonArray("before_blocks").set(0, new JsonPrimitive("minecraft:air"));
        pending.getAsJsonArray("before_owned").set(0, new JsonPrimitive(false));
        pending.getAsJsonArray("before_air").set(0, new JsonPrimitive(true));
        Method release = SyncBridge.class.getDeclaredMethod("releaseImportChunk");
        release.setAccessible(true);
        release.invoke(bridge);
        Path wal = dir.resolve("su2mc-batch.jsonl");
        long walBefore = Files.exists(wal) ? Files.size(wal) : 0;
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        applyTick.invoke(bridge);
        String state = ((JsonObject) batchField.get(bridge)).getAsJsonArray("op_states").get(0).getAsString();
        if (!"PREPARED".equals(state))
            throw new AssertionError("PREPARED unloaded chunk should remain PREPARED, got " + state);
        long walAfter = Files.exists(wal) ? Files.size(wal) : 0;
        if (walAfter > walBefore + 8)
            throw new AssertionError("PREPARED wait should not rewrite prepare WAL");
    }

    private static SyncBridge newBridge(MinecraftServer server, ServerWorld level, BlockPos anchor, Path dir)
            throws Exception {
        SyncBridge bridge = new SyncBridge();
        for (String name : new String[]{"server", "level", "session", "worldId", "anchor", "stateFile", "worldLoaded", "connected", "paused"}) {
            Field f = SyncBridge.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(bridge, switch (name) {
                case "server" -> server;
                case "level" -> level;
                case "session" -> "mc-perf";
                case "worldId" -> "mc-perf-world";
                case "anchor" -> anchor;
                case "stateFile" -> dir.resolve("su2mc-state.json");
                case "worldLoaded", "connected" -> true;
                default -> false;
            });
        }
        return bridge;
    }

    private static List<BlockPos> grid(BlockPos origin, int count) {
        List<BlockPos> out = new ArrayList<>(count);
        int side = (int) Math.ceil(Math.sqrt(count));
        int y = origin.getY();
        int half = side / 2;
        for (int i = 0; i < count; i++) {
            out.add(new BlockPos(
                    origin.getX() - half + (i % side),
                    y,
                    origin.getZ() - half + (i / side)));
        }
        return out;
    }

    /** Test-only: force-load target chunks so optional 10k/100k baselines stay deterministic. */
    private static void preloadChunks(ServerWorld level, List<BlockPos> positions) {
        java.util.HashSet<Long> seen = new java.util.HashSet<>();
        for (BlockPos p : positions) {
            int cx = net.minecraft.util.math.ChunkSectionPos.getSectionCoord(p.getX());
            int cz = net.minecraft.util.math.ChunkSectionPos.getSectionCoord(p.getZ());
            long key = (((long) cx) << 32) ^ (cz & 0xffffffffL);
            if (!seen.add(key)) continue;
            level.getChunk(cx, cz);
        }
    }

    private static JsonObject syntheticBatch(String id, List<BlockPos> positions, String block) {
        JsonObject batch = new JsonObject();
        batch.addProperty("type", "batch");
        batch.addProperty("session_id", "mc-perf");
        batch.addProperty("batch_id", id);
        batch.addProperty("revision", 1);
        JsonArray ops = new JsonArray();
        for (BlockPos p : positions) {
            JsonObject op = new JsonObject();
            op.addProperty("op", "set");
            op.addProperty("block", block);
            JsonArray pos = new JsonArray();
            pos.add(p.getX()); pos.add(p.getY()); pos.add(p.getZ());
            op.add("pos", pos);
            ops.add(op);
        }
        batch.add("operations", ops);
        return batch;
    }

    private static void driveUntilAck(SyncBridge bridge, MinecraftServer server, int maxTicks) throws Exception {
        Method applyTick = SyncBridge.class.getDeclaredMethod("applyTick");
        applyTick.setAccessible(true);
        Field ackField = SyncBridge.class.getDeclaredField("ack");
        ackField.setAccessible(true);
        Field batchField = SyncBridge.class.getDeclaredField("batch");
        batchField.setAccessible(true);
        Field pausedField = SyncBridge.class.getDeclaredField("paused");
        pausedField.setAccessible(true);
        Field futureField = SyncBridge.class.getDeclaredField("importChunkFuture");
        futureField.setAccessible(true);
        Field importChunkField = SyncBridge.class.getDeclaredField("importChunk");
        importChunkField.setAccessible(true);
        ServerWorld level = server.getOverworld();
        for (int i = 0; i < maxTicks; i++) {
            if (ackField.get(bridge) != null) return;
            if ((boolean) pausedField.get(bridge))
                throw new AssertionError("bridge paused during perf drain: " + bridge.status());
            Object batchObj = batchField.get(bridge);
            if (batchObj == null)
                throw new AssertionError("batch cleared without ack; status=" + bridge.status());
            applyTick.invoke(bridge);
            Object future = futureField.get(bridge);
            if (future instanceof java.util.concurrent.CompletableFuture<?> cf && !cf.isDone()) {
                // GameTest runOnServer cannot waitTick the full server loop; nudge the manager,
                // then force-generate the ticketed chunk so ensureImportChunk can proceed.
                for (int spin = 0; spin < 20 && !cf.isDone(); spin++) {
                    level.getChunkManager().tick(() -> true, true);
                    try { cf.get(1, java.util.concurrent.TimeUnit.MILLISECONDS); }
                    catch (Exception ignored) { /* keep ticking */ }
                }
                if (!cf.isDone()) {
                    Object ticket = importChunkField.get(bridge);
                    if (ticket instanceof net.minecraft.util.math.ChunkPos chunk) {
                        level.getChunk(chunk.x, chunk.z);
                        level.getChunkManager().tick(() -> true, true);
                    }
                }
            } else {
                level.getChunkManager().tick(() -> true, true);
            }
        }
        throw new AssertionError("timed out waiting for batch ack");
    }

    private static void clearAck(SyncBridge bridge) throws Exception {
        Field ackField = SyncBridge.class.getDeclaredField("ack");
        ackField.setAccessible(true);
        ackField.set(bridge, null);
        Field batchField = SyncBridge.class.getDeclaredField("batch");
        batchField.setAccessible(true);
        batchField.set(bridge, null);
        Field results = SyncBridge.class.getDeclaredField("results");
        results.setAccessible(true);
        results.set(bridge, null);
    }

    private static void writeDocs(Path report, JsonObject rows) throws Exception {
        StringBuilder md = new StringBuilder();
        md.append("# Phase 2.3a Minecraft client performance baseline\n\n");
        md.append("Synthetic batches through production `SyncBridge.acceptBatch` / `applyTick`.\n\n");
        md.append("| scene | targets | wall_s | blocks/s | state_writes | state_bytes | tick_max_ms | tick_p95 | owned_encode_sum | prepare_wal_calls | chunk_waits |\n");
        md.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
        for (var e : rows.entrySet()) {
            JsonObject r = e.getValue().getAsJsonObject();
            JsonObject tick = r.has("apply_tick_ms") ? r.getAsJsonObject("apply_tick_ms") : new JsonObject();
            JsonObject encode = r.has("owned_encode_ms") ? r.getAsJsonObject("owned_encode_ms") : new JsonObject();
            md.append("| ").append(e.getKey())
                    .append(" | ").append(r.has("target_blocks") ? r.get("target_blocks").getAsInt() : 0)
                    .append(" | ").append(r.has("wall_seconds") ? r.get("wall_seconds").getAsDouble() : 0)
                    .append(" | ").append(r.has("blocks_per_second") ? r.get("blocks_per_second").getAsDouble() : 0)
                    .append(" | ").append(r.has("state_write_calls") ? r.get("state_write_calls").getAsLong() : 0)
                    .append(" | ").append(r.has("state_write_bytes") ? r.get("state_write_bytes").getAsLong() : 0)
                    .append(" | ").append(tick.has("max") ? tick.get("max").getAsDouble() : 0)
                    .append(" | ").append(tick.has("p95") ? tick.get("p95").getAsDouble() : 0)
                    .append(" | ").append(encode.has("sum") ? encode.get("sum").getAsDouble() : 0)
                    .append(" | ").append(r.has("prepare_wal_calls") ? r.get("prepare_wal_calls").getAsLong() : 0)
                    .append(" | ").append(r.has("chunk_wait_ticks") ? r.get("chunk_wait_ticks").getAsLong() : 0)
                    .append(" |\n");
        }
        md.append("\n## Decision (T12)\n\n");
        boolean tickOverBudget = false;
        for (var e : rows.entrySet()) {
            JsonObject r = e.getValue().getAsJsonObject();
            if (r.has("apply_tick_ms") && r.getAsJsonObject("apply_tick_ms").has("max")
                    && r.getAsJsonObject("apply_tick_ms").get("max").getAsDouble() > 2.0) {
                tickOverBudget = true;
                break;
            }
        }
        if (tickOverBudget) {
            md.append("Measured `apply_tick_ms` max exceeds the nominal 2 ms budget; ");
            md.append("WAL/undo/state disk work is not interruptible. ");
        }
        md.append("Phase **2.3b** should implement ownership incremental persistence ");
        md.append("(eliminate full `ownedJson` on every batch boundary). ");
        md.append("Ordered async disk I/O remains Phase **2.3c**.\n\n");
        md.append("Default CI runs S1 (~1k) + PREPARED chunk recheck. ");
        md.append("`SU2MC_MC_PERF=1` adds 10k / material replace / undo subset / nearby unloaded (`chunk_wait_ticks`); ");
        md.append("`SU2MC_MC_PERF_LARGE=1` adds 100k / far distant.\n");
        Files.createDirectories(report.getParent());
        Files.writeString(report, md.toString(), StandardCharsets.UTF_8);
    }
}
