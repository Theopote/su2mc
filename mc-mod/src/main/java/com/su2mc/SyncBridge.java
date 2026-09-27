package com.su2mc;

import com.google.gson.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** World access is confined to the integrated server thread. HTTP never touches a world. */
public final class SyncBridge {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Set<String> ALLOWED = new HashSet<>();
    static {
        for (String color : "white orange magenta light_blue yellow lime pink gray light_gray cyan purple blue brown green red black".split(" "))
            for (String kind : List.of("concrete", "wool")) ALLOWED.add("minecraft:" + color + "_" + kind);
        ALLOWED.addAll(List.of("minecraft:stone", "minecraft:smooth_stone", "minecraft:bricks", "minecraft:quartz_block"));
    }
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "su2mc-http"); t.setDaemon(true); return t;
    });
    private final Map<BlockPos, String> owned = new HashMap<>();
    private volatile String status = "先用同步工具右键方块、确认原点，再连接";
    private volatile boolean connected, paused;
    private volatile int ownedCount, conflictCount, pendingCount;
    private MinecraftServer server;
    private ServerLevel level;
    private BlockPos anchor;
    private Path stateFile;
    private String worldId, session, token;
    private int port, generation, cursor;
    private boolean busy;
    private long nextPoll;
    private JsonObject batch, ack;
    private JsonArray results;
    private boolean worldLoaded;
    private volatile String anchorDescription = "Minecraft 原点：尚未拾取";

    public String status() { return status; }
    public boolean connected() { return connected; }
    public boolean paused() { return paused; }
    public String counts() { return "已管理 " + ownedCount + "  待处理 " + pendingCount + "  冲突 " + conflictCount; }
    public String anchorDescription() { return anchorDescription; }

    public void connect(MinecraftServer target, UUID playerId) {
        if (connected || busy) { status = "已有连接，请使用暂停/继续"; return; }
        if (target.isDedicatedServer()) { status = "预览版只支持本机单人世界"; return; }
        try {
            prepareWorld(target, playerId);
            if (anchor == null) { status = "请先用同步工具拾取方块，并在面板确认原点"; return; }
            JsonObject pairing = JsonParser.parseString(Files.readString(Path.of(System.getProperty("user.home"), ".su2mc", "connection.json"))).getAsJsonObject();
            token = pairing.get("token").getAsString();
            port = pairing.get("port").getAsInt();
            if (port < 1 || port > 65535 || token.length() < 16) throw new IOException("配对配置无效");
            session = UUID.randomUUID().toString();
            generation++;
            batch = null; ack = null; cursor = 0;
            ownedCount = owned.size(); conflictCount = 0; pendingCount = 0;
            save(null);
            JsonObject hello = new JsonObject();
            hello.addProperty("world_id", worldId); hello.addProperty("dimension", dimension());
            hello.addProperty("session_id", session); hello.add("anchor", xyz(anchor)); hello.add("owned", ownedJson());
            status = "正在连接本机服务…";
            request("/v1/bind", hello, reply -> { connected = true; paused = false; status = "已连接 · 请在 SketchUp 同步所选模型"; });
        } catch (Exception e) { status = "连接失败: " + concise(e); }
    }

    private ServerPlayer prepareWorld(MinecraftServer target, UUID playerId) throws IOException {
        if (target.isDedicatedServer()) throw new IOException("仅支持本机单人世界");
        ServerPlayer player = target.getPlayerList().getPlayer(playerId);
        if (player == null || player.isSpectator()) throw new IOException("请以非旁观者模式进入世界");
        if (worldLoaded && server == target) {
            if (player.level() != level) throw new IOException("请回到已绑定维度");
            return player;
        }
        server=target; level=player.level();
        stateFile=target.getWorldPath(LevelResource.ROOT).resolve("su2mc-state.json");
        owned.clear(); anchor=null;
        if (Files.exists(stateFile)) {
            JsonObject saved=JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
            if (!saved.get("dimension").getAsString().equals(dimension())) throw new IOException("请回到首次绑定的维度");
            worldId=saved.get("world_id").getAsString(); anchor=pos(saved.getAsJsonArray("anchor"));
            for (JsonElement element:saved.getAsJsonArray("owned")) {
                JsonObject entry=element.getAsJsonObject(); String id=entry.get("block").getAsString();
                if (!ALLOWED.contains(id)) throw new IOException("存档包含不支持的方块");
                owned.put(pos(entry.getAsJsonArray("pos")),id);
            }
            if (saved.has("pending")) recover(saved.getAsJsonObject("pending"));
            owned.entrySet().removeIf(e->level.hasChunkAt(e.getKey()) && level.getBlockState(e.getKey()).isAir());
        } else worldId=UUID.randomUUID().toString();
        worldLoaded=true; ownedCount=owned.size(); updateAnchorDescription();
        return player;
    }

    public void selectAnchor(MinecraftServer target, UUID playerId, BlockPos candidate, boolean above) {
        if (busy || batch!=null || ack!=null) { status="请先完成当前批次及确认；若已暂停，请继续生成后重试"; return; }
        try {
            ServerPlayer player=prepareWorld(target,playerId);
            if (!owned.isEmpty()) { status="已有生成内容，原点已锁定；先删除 SU 同步模型并完成同步，或使用新世界"; return; }
            if (!player.getMainHandItem().is(SyncTool.ITEM) && !player.getOffhandItem().is(SyncTool.ITEM)) throw new IOException("请手持 SU2MC 同步工具");
            HitResult hit=player.pick(player.blockInteractionRange(),1.0f,false);
            if (candidate==null || !(hit instanceof BlockHitResult blockHit) || hit.getType()!=HitResult.Type.BLOCK || !blockHit.getBlockPos().equals(candidate))
                throw new IOException("目标已变化或超出拾取距离，请重新拾取");
            BlockPos selected=above?candidate.above():candidate;
            if (!level.isInWorldBounds(selected) || !level.getWorldBorder().isWithinBounds(selected)) throw new IOException("坐标超出世界边界");
            BlockPos previous=anchor; anchor=selected.immutable();
            try { save(null); } catch(IOException e) { anchor=previous; throw e; }
            connected=false; generation++; busy=false; updateAnchorDescription();
            status="原点已保存。点击连接，然后在 SketchUp 同步模型";
        } catch(Exception e) { status="原点设置失败: "+concise(e); }
    }

    private void updateAnchorDescription() {
        anchorDescription=anchor==null?"Minecraft 原点：尚未拾取": "Minecraft 原点："+anchor.getX()+", "+anchor.getY()+", "+anchor.getZ();
    }

    public void togglePause() { paused = !paused; status = paused ? "生成已暂停" : "生成已继续"; }

    public void stop(MinecraftServer target) {
        if (target != server) return;
        generation++; connected = false; busy = false; paused = false;
        // The write-ahead journal already describes an unfinished batch.
        server = null; level = null; batch = null; ack = null;
        worldLoaded=false; anchor=null; updateAnchorDescription();
        owned.clear(); ownedCount = 0;
        status = "世界已关闭 · 重新进入后连接";
    }

    public void tick(MinecraftServer target) {
        if (target != server || !connected) return;
        if (batch != null && ack == null && !paused) applyTick();
        if (busy || System.currentTimeMillis() < nextPoll) return;
        if (ack != null) {
            request("/v1/ack", ack, reply -> { ack = null; batch = null; readCounts(reply); });
        } else if (batch == null && !paused) {
            request("/v1/batch?session=" + session, null, reply -> {
                if (reply.get("type").getAsString().equals("batch")) {
                    try {
                        validateBatch(reply);
                        // Validate eligibility on the server thread before journaling; no world edits yet.
                        JsonArray checks = new JsonArray();
                        for (JsonElement e : reply.getAsJsonArray("operations")) checks.add(eligible(e.getAsJsonObject()));
                        reply.add("eligible", checks);
                        save(reply);
                        batch = reply; results = new JsonArray(); cursor = 0;
                        status = "正在生成…";
                    } catch (Exception e) { connected = false; status = "批次拒绝: " + concise(e); }
                } else {
                    status = paused ? "生成已暂停" : (reply.get("pending").getAsInt() == 0 ? "已连接 · 等待模型变化" : "正在同步…");
                    readCounts(reply);
                }
            });
        }
    }

    private void readCounts(JsonObject reply) {
        pendingCount = reply.get("pending").getAsInt();
        conflictCount = reply.get("conflicts").getAsInt();
        ownedCount = owned.size();
        if (conflictCount > 0) status = "存在冲突：保留已有方块。移动到附近后在 SU 点击立即同步可重试";
    }

    private void applyTick() {
        JsonArray operations = batch.getAsJsonArray("operations");
        long deadline = System.nanoTime() + 2_000_000L;
        int count = 0;
        while (cursor < operations.size() && count++ < 256 && System.nanoTime() < deadline) {
            JsonObject operation = operations.get(cursor).getAsJsonObject();
            boolean allowed = batch.getAsJsonArray("eligible").get(cursor).getAsBoolean();
            boolean ok = false;
            try { ok = allowed && apply(operation); }
            catch (RuntimeException e) { SU2MC.LOGGER.warn("SU2MC block rejected", e); }
            results.add(ok ? "ok" : "conflict"); cursor++;
        }
        ownedCount = owned.size();
        if (cursor == operations.size()) {
            try {
                save(null);
                ack = new JsonObject(); ack.addProperty("session_id", session);
                ack.addProperty("batch_id", batch.get("batch_id").getAsString()); ack.add("results", results);
                status = "批次已执行 · 等待确认";
            } catch (IOException e) { paused = true; status = "保存所有权失败，已暂停：" + concise(e); }
        }
    }

    private void validateBatch(JsonObject value) throws IOException {
        if (!session.equals(value.get("session_id").getAsString())) throw new IOException("过期会话");
        JsonArray operations = value.getAsJsonArray("operations");
        if (operations.isEmpty() || operations.size() > 512) throw new IOException("批次过大");
        Set<BlockPos> seen = new HashSet<>();
        for (JsonElement element : operations) {
            JsonObject op = element.getAsJsonObject(); BlockPos p = pos(op.getAsJsonArray("pos"));
            if (!seen.add(p) || Math.abs((long)p.getX()-anchor.getX()) > 256 || Math.abs((long)p.getY()-anchor.getY()) > 256 || Math.abs((long)p.getZ()-anchor.getZ()) > 256)
                throw new IOException("重复坐标或超出锚点范围");
            String action = op.get("op").getAsString();
            if (!action.equals("release") && !action.equals("set")) throw new IOException("未知操作");
            if (action.equals("set") && !ALLOWED.contains(op.get("block").getAsString())) throw new IOException("方块不在许可列表");
        }
    }

    private boolean eligible(JsonObject op) {
        BlockPos p = pos(op.getAsJsonArray("pos"));
        if (!level.isInWorldBounds(p) || !level.getWorldBorder().isWithinBounds(p) || !level.hasChunkAt(p)) return false;
        BlockState actual = level.getBlockState(p);
        String previous = owned.get(p);
        if (previous != null) return actual.equals(state(previous));
        return actual.isAir();
    }

    private boolean apply(JsonObject op) {
        if (!eligible(op)) return false;
        BlockPos p = pos(op.getAsJsonArray("pos"));
        boolean release = op.get("op").getAsString().equals("release");
        BlockState target = release ? Blocks.AIR.defaultBlockState() : state(op.get("block").getAsString());
        if (!level.getBlockState(p).equals(target) && !level.setBlock(p, target, 3)) return false;
        if (release) owned.remove(p); else owned.put(p, op.get("block").getAsString());
        return true;
    }

    private void recover(JsonObject pending) throws IOException {
        JsonArray ops = pending.getAsJsonArray("operations"), checks = pending.getAsJsonArray("eligible");
        for (int i = 0; i < ops.size(); i++) {
            if (!checks.get(i).getAsBoolean()) continue;
            JsonObject op = ops.get(i).getAsJsonObject(); BlockPos p = pos(op.getAsJsonArray("pos"));
            if (!level.hasChunkAt(p)) throw new IOException("存在中断批次，请靠近上次生成位置后连接");
            BlockState current = level.getBlockState(p);
            if (op.get("op").getAsString().equals("release")) {
                if (current.isAir()) owned.remove(p);
            } else if (current.equals(state(op.get("block").getAsString()))) {
                owned.put(p, op.get("block").getAsString());
            }
        }
    }

    private BlockState state(String id) { return BuiltInRegistries.BLOCK.getValue(Identifier.parse(id)).defaultBlockState(); }
    private String dimension() { return level.dimension().identifier().toString(); }
    private static BlockPos pos(JsonArray a) {
        if (a.size() != 3) throw new IllegalArgumentException("Invalid position");
        int[] v = new int[3];
        for (int i=0; i<3; i++) { double n=a.get(i).getAsDouble(); if (!Double.isFinite(n) || n!=Math.rint(n) || Math.abs(n)>30_000_000) throw new IllegalArgumentException("Invalid coordinate"); v[i]=(int)n; }
        return new BlockPos(v[0],v[1],v[2]);
    }
    private static JsonArray xyz(BlockPos p) { JsonArray a=new JsonArray(); a.add(p.getX()); a.add(p.getY()); a.add(p.getZ()); return a; }
    private JsonArray ownedJson() {
        JsonArray array = new JsonArray();
        owned.forEach((p,id)->{ JsonObject o=new JsonObject(); o.add("pos",xyz(p)); o.addProperty("block",id); array.add(o); });
        return array;
    }
    private void save(JsonObject pending) throws IOException {
        JsonObject value = new JsonObject(); value.addProperty("world_id", worldId); value.addProperty("dimension", dimension());
        value.add("anchor", xyz(anchor)); value.add("owned", ownedJson()); if(pending!=null) value.add("pending",pending);
        Path temp = stateFile.resolveSibling("su2mc-state.json.tmp");
        Files.writeString(temp, JSON.toJson(value), StandardCharsets.UTF_8);
        try { Files.move(temp,stateFile,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException e) { Files.move(temp,stateFile,StandardCopyOption.REPLACE_EXISTING); }
    }
    private void request(String path, JsonObject body, Consumer<JsonObject> success) {
        busy = true;
        int requestGeneration = generation;
        MinecraftServer executor = server;
        String requestToken = token;
        URI uri = URI.create("http://127.0.0.1:"+port+path);
        CompletableFuture.supplyAsync(() -> {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer "+requestToken);
                if(body!=null) b.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(body))); else b.GET();
                HttpResponse<String> response = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
                if(response.statusCode()!=200) throw new IOException("HTTP "+response.statusCode()+": "+response.body().substring(0,Math.min(response.body().length(),180)));
                return JsonParser.parseString(response.body()).getAsJsonObject();
            } catch(Exception e) { throw new CompletionException(e); }
        }, io).whenComplete((reply,error) -> executor.execute(() -> {
            if(requestGeneration!=generation || executor!=server) return;
            busy=false; nextPoll=System.currentTimeMillis()+(error==null?250:2000);
            if(error!=null) {
                String detail=concise(error);
                if(detail.startsWith("HTTP 409") || detail.startsWith("HTTP 401")) {
                    connected=false;
                    status="服务会话已变化，请重新连接，然后在 SU 同步所选。";
                } else status="服务未就绪，稍后重试: "+detail;
                return;
            }
            try { success.accept(reply); } catch(Exception e) { connected=false; status="响应无效: "+concise(e); }
        }));
    }
    private static String concise(Throwable e) {
        while(e.getCause()!=null) e=e.getCause();
        String s=e.getMessage(); return s==null?e.getClass().getSimpleName():s.substring(0,Math.min(s.length(),160));
    }
}
