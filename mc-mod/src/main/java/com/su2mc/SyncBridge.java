package com.su2mc;

import com.google.gson.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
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
        // Validate against the actual registry, never silently substitute unknown IDs with air.
        for (var block : BuiltInRegistries.BLOCK) {
            String id = BuiltInRegistries.BLOCK.getKey(block).toString();
            if (id.startsWith("minecraft:") && !block.defaultBlockState().isAir()) ALLOWED.add(id);
        }
    }
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "su2mc-http"); t.setDaemon(true); return t;
    });
    private final Map<BlockPos,String> undoBlocks = new LinkedHashMap<>();
    private String undoStamp;
    private final List<JsonObject> undoLogPending = new ArrayList<>();
    private boolean resetUndoLog;
    private volatile int undoCount;
    private volatile boolean undoRunning, undoRequested;
    private Iterator<Map.Entry<BlockPos,String>> undoIterator;
    private Map.Entry<BlockPos,String> undoCurrent;
    private int undoRemoved, undoPreserved;
    private volatile String undoStatus="仅撤销最近一次实际新增的模型方块";
    public String undoStatus() { return undoStatus; }
    public boolean canUndo() { return undoCount>0 && !undoRunning && !undoRequested; }

    public void undoImport(MinecraftServer target, UUID playerId) {
        if(target!=server || !worldLoaded) { undoStatus=status="请先连接当前世界"; return; }
        var player=target.getPlayerList().getPlayer(playerId);
        if(player==null || player.level()!=level || player.isSpectator()) { undoStatus=status="请回到绑定维度"; return; }
        if(undoRunning || undoRequested) return;
        if(batch!=null || ack!=null || pendingCount>0 || reverseScanning || reverseUpload!=null) { undoStatus=status="请等待当前生成或导出完成后撤销"; return; }
        if(undoBlocks.isEmpty()) { undoStatus=status="没有可撤销的导入"; return; }
        undoRequested=true; paused=true; undoStatus=status="正在准备撤销，生成已暂停";
    }

    private void undoTick() {
        if(undoRequested) {
            if(busy) return;
            undoRequested=false;
            if(batch!=null || ack!=null || pendingCount>0) { undoStatus=status="有新的生成任务，请完成后再撤销"; return; }
            undoIterator=undoBlocks.entrySet().iterator(); undoCurrent=null; undoRunning=true; undoRemoved=undoPreserved=0;
        }
        if(!undoRunning) return;
        long deadline=System.nanoTime()+2_000_000L; int processed=0;
        while((undoCurrent!=null || undoIterator.hasNext()) && processed++<256 && System.nanoTime()<deadline) {
            if(undoCurrent==null) undoCurrent=undoIterator.next();
            var entry=undoCurrent; var p=entry.getKey();
            if(!ensureImportChunk(p)) {
                if(chunkLoadFailed) { undoRunning=false; undoIterator=null; undoCurrent=null; undoStatus=status="撤销区块加载失败，可重试"; }
                break;
            }
            if(level.getBlockEntity(p)==null && level.getBlockState(p).equals(state(entry.getValue()))) {
                if(!level.setBlock(p,Blocks.AIR.defaultBlockState(),3)) { undoRunning=false; undoIterator=null; undoStatus=status="方块移除失败，请重试撤销"; break; }
                owned.remove(p); undoRemoved++;
            } else undoPreserved++;
            JsonObject removed=new JsonObject(); removed.add("remove",xyz(p)); undoLogPending.add(removed);
            undoIterator.remove(); undoCurrent=null;
        }
        undoCount=undoBlocks.size(); ownedCount=owned.size();
        if(undoRunning && undoCurrent==null && !undoIterator.hasNext()) { undoRunning=false; undoIterator=null; undoStatus=status="撤销完成：移除 "+undoRemoved+"，保留已变更 "+undoPreserved+"；生成保持暂停"; }
        if(!undoRunning) releaseImportChunk();
        try { flushUndoLog(); if(!undoRunning) save(null); } catch(IOException e) { undoRunning=false; undoIterator=null; undoStatus=status="撤销记录保存失败："+concise(e); }
    }

    private void recordUndo(BlockPos p,String id,JsonObject source) {
        String stamp=source==null?"manual":source.get("session_id").getAsString()+":"+source.get("revision").getAsInt();
        if(!stamp.equals(undoStamp)) {
            undoBlocks.clear(); undoStamp=stamp; undoLogPending.clear(); resetUndoLog=true;
            JsonObject header=new JsonObject(); header.addProperty("stamp",stamp); undoLogPending.add(header);
        }
        undoBlocks.put(p.immutable(),id); undoCount=undoBlocks.size();
        JsonObject row=new JsonObject(); row.add("pos",xyz(p)); row.addProperty("block",id); undoLogPending.add(row);
    }

    private final Map<BlockPos, String> owned = new HashMap<>();
    private volatile String status = "用同步工具右键方块即可设置模型参考点";
    private volatile boolean connected, reachable, paused;
    private volatile int ownedCount, conflictCount, pendingCount, skippedCount;
    private MinecraftServer server;
    private ServerLevel level;
    private BlockPos anchor;
    private Path stateFile;
    private String worldId, session, token;
    private int port, generation, cursor;
    private boolean busy;
    private long nextPoll, nextHeartbeat;
    private JsonObject batch, ack;
    private JsonArray results;
    private boolean worldLoaded;
    private boolean automaticConnect;
    private long nextConnect;
    private long nextPairingCheck;
    private UUID referencePlayer;
    private volatile boolean referenceAbove;
    private volatile String anchorDescription = "模型参考点：尚未设置";
    private JsonObject reverseUpload;
    private JsonArray reverseBlocks, reversePalette;
    private final Map<String,Integer> reversePaletteIds = new HashMap<>();
    private JsonArray reverseRun;
    private int reverseLastIndex;
    private int reverseRadius, reverseCursor;
    private volatile String reverseStatus = "导出后 SketchUp 自动接收；特殊形状按体素近似";
    private volatile boolean reverseScanning;
    private String reverseSentId;
    public String reverseStatus() { return reverseStatus; }

    public void exportArea(MinecraftServer target, UUID playerId, int radius) {
        if (target != server || !connected() || anchor == null) { reverseStatus="请先设置参考点并连接服务"; return; }
        var player=target.getPlayerList().getPlayer(playerId);
        if (player==null || player.level()!=level) { reverseStatus="请回到已绑定维度"; return; }
        if (undoRunning || undoRequested || reverseScanning || reverseUpload!=null || busy || batch!=null || ack!=null || pendingCount>0) { reverseStatus="正在处理，请等待生成或上次导出完成"; return; }
        if (radius<1 || radius>64) { reverseStatus="导出半径必须为 1–64 格"; return; }
        reverseRadius=radius; reverseCursor=0; reverseBlocks=new JsonArray(); reversePalette=new JsonArray(); reversePaletteIds.clear(); reverseRun=null; reverseScanning=true;
        reverseStatus="正在分帧扫描方块…";
    }

    // Keep just the currently requested distant chunk alive; never load the
    // entire model area at once or wait synchronously for terrain generation.
    private static final TicketType IMPORT_TICKET = new TicketType(6000,TicketType.FLAG_LOADING);
    private ChunkPos importChunk;
    private CompletableFuture<?> importChunkFuture;
    private boolean chunkLoadFailed;
    private void releaseImportChunk() {
        if(importChunk!=null && level!=null) level.getChunkSource().removeTicketWithRadius(IMPORT_TICKET,importChunk,0);
        importChunk=null; importChunkFuture=null;
    }
    private boolean ensureImportChunk(BlockPos p) {
        if(hasLoadedChunk(p)) return true;
        ChunkPos chunk=new ChunkPos(SectionPos.blockToSectionCoord(p.getX()),SectionPos.blockToSectionCoord(p.getZ()));
        if(!chunk.equals(importChunk)) {
            releaseImportChunk(); importChunk=chunk; chunkLoadFailed=false;
            importChunkFuture=level.getChunkSource().addTicketAndLoadWithRadius(IMPORT_TICKET,chunk,0);
        }
        if(importChunkFuture.isCompletedExceptionally()) { chunkLoadFailed=true; paused=true; status="区块加载失败，已暂停；可继续重试"; releaseImportChunk(); }
        else status="正在加载模型区块 "+chunk.x()+", "+chunk.z()+"…";
        return false;
    }

    /** Query the server chunk cache without requesting chunk loading/generation. */
    private boolean hasLoadedChunk(BlockPos pos) {
        return level.getChunkSource().hasChunk(
            SectionPos.blockToSectionCoord(pos.getX()),
            SectionPos.blockToSectionCoord(pos.getZ()));
    }

    private void scanReverseTick() {
        int side=2*reverseRadius+1, total=side*side*side;
        long deadline=System.nanoTime()+2_000_000;
        int processed=0;
        while(reverseCursor<total && processed++<1024 && System.nanoTime()<deadline) {
            int index=reverseCursor++;
            int x=index%side-reverseRadius, y=(index/side)%side-reverseRadius, z=index/(side*side)-reverseRadius;
            BlockPos p=anchor.offset(x,y,z);
            if (!level.isInWorldBounds(p)) continue;
            if (!hasLoadedChunk(p)) { reverseScanning=false; reverseBlocks=null; reverseStatus="范围包含未加载区块，请缩小范围或靠近参考点"; return; }
            BlockState state=level.getBlockState(p);
            if (state.isAir()) continue;
            String block=BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
            boolean opaque=state.canOcclude() && state.isCollisionShapeFullBlock(level,p);
            String key=block+":"+opaque;
            Integer paletteId=reversePaletteIds.get(key);
            if(paletteId==null) {
                paletteId=reversePalette.size(); reversePaletteIds.put(key,paletteId);
                JsonObject entry=new JsonObject(); entry.addProperty("block",block); entry.addProperty("opaque",opaque); reversePalette.add(entry);
            }
            if(reverseRun!=null && index==reverseLastIndex+1 && reverseRun.get(2).getAsInt()==paletteId) {
                reverseRun.set(1,new com.google.gson.JsonPrimitive(reverseRun.get(1).getAsInt()+1));
            } else {
                reverseRun=new JsonArray(); reverseRun.add(index); reverseRun.add(1); reverseRun.add(paletteId); reverseBlocks.add(reverseRun);
                // Bound worst-case fragmented data, independently of radius.
                if(reverseBlocks.size()>100000) { reverseScanning=false; reverseBlocks=null; reverseStatus="模型过于碎片化，请缩小导出半径"; return; }
            }
            reverseLastIndex=index;
        }
        reverseStatus="扫描方块 "+reverseCursor+" / "+total;
        if (reverseCursor==total) {
            reverseScanning=false; reverseUpload=new JsonObject();
            reverseUpload.addProperty("session_id",session); reverseUpload.addProperty("job_id",UUID.randomUUID().toString());
            reverseUpload.addProperty("radius",reverseRadius); reverseUpload.add("runs",reverseBlocks); reverseUpload.add("palette",reversePalette); reverseBlocks=null;
            reverseStatus="正在合并表面并发送到 SketchUp…";
        }
    }

    public String status() { return status; }
    static boolean supportsBlock(String id) { return ALLOWED.contains(id); }
    public boolean connected() { return connected && reachable; }
    public boolean paused() { return paused; }
    public String counts() { return "已管理 " + ownedCount + "  待处理 " + pendingCount + "  跳过 " + skippedCount + "  失败 " + conflictCount; }
    public String anchorDescription() { return anchorDescription; }
    public boolean referenceAbove() { return referenceAbove; }
    public void toggleReferenceAbove() { referenceAbove = !referenceAbove; }

    public void connect(MinecraftServer target, UUID playerId) {
        if (connected && !reachable && !busy) { nextPoll=0; nextHeartbeat=0; status="正在重试连接，保留当前批次…"; return; }
        if (undoRunning || undoRequested) { status="请等待撤销完成"; return; }
        if (connected || busy) { status = "已有连接，请使用暂停/继续"; return; }
        if (target.isDedicatedServer()) { status = "预览版只支持本机单人世界"; return; }
        try {
            prepareWorld(target, playerId);
            referencePlayer=playerId;
            if (anchor == null) { status = "请先用同步工具右键方块设置模型参考点"; return; }
            String profile = System.getenv("USERPROFILE");
            Path pairingFile = Path.of(profile == null || profile.isBlank() ? System.getProperty("user.home") : profile, ".su2mc", "connection.json");
            if (!Files.isRegularFile(pairingFile)) throw new IOException("请在 SketchUp 点击启动并连接；参考点已保留");
            JsonObject pairing = JsonParser.parseString(Files.readString(pairingFile)).getAsJsonObject();
            token = pairing.get("token").getAsString();
            port = pairing.get("port").getAsInt();
            if (port < 1 || port > 65535 || token.length() < 16) throw new IOException("配对配置无效");
            session = UUID.randomUUID().toString();
            generation++;
            reverseScanning=false; reverseBlocks=null; reverseUpload=null; reverseSentId=null;
            batch = null; ack = null; cursor = 0;
            ownedCount = owned.size(); conflictCount = 0; pendingCount = 0;
            save(null);
            JsonObject hello = new JsonObject();
            hello.addProperty("world_id", worldId); hello.addProperty("dimension", dimension());
            hello.addProperty("session_id", session); hello.add("anchor", xyz(anchor)); hello.add("owned", new JsonArray());
            status = "正在连接本机服务…";
            request("/v1/bind", hello, reply -> { connected = true; automaticConnect = false; paused = false; status = "已连接 · 请在 SketchUp 同步所选模型"; });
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
        owned.clear(); undoBlocks.clear(); undoLogPending.clear(); resetUndoLog=false; undoStamp=null; undoCount=0; anchor=null;
        if (Files.exists(stateFile)) {
            JsonObject saved=JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
            if (!saved.get("dimension").getAsString().equals(dimension())) throw new IOException("请回到首次绑定的维度");
            worldId=saved.get("world_id").getAsString(); anchor=pos(saved.getAsJsonArray("anchor"));
            for (JsonElement element:saved.getAsJsonArray("owned")) {
                JsonObject entry=element.getAsJsonObject(); String id=entry.get("block").getAsString();
                if (!ALLOWED.contains(id)) throw new IOException("存档包含不支持的方块");
                owned.put(pos(entry.getAsJsonArray("pos")),id);
            }
            if(saved.has("undo")) {
                JsonObject undo=saved.getAsJsonObject("undo"); undoStamp=undo.get("stamp").getAsString();
                if(undo.has("log")) {
                    Path log=stateFile.resolveSibling("su2mc-undo.jsonl");
                    if(!Files.isRegularFile(log)) throw new IOException("撤销记录文件缺失");
                    try(var lines=Files.lines(log,StandardCharsets.UTF_8)) {
                        var iterator=lines.iterator();
                        while(iterator.hasNext()) {
                            String line=iterator.next(); if(line.isBlank()) continue;
                            JsonObject row=JsonParser.parseString(line).getAsJsonObject();
                            if(row.has("stamp")) { undoStamp=row.get("stamp").getAsString(); undoBlocks.clear(); }
                            else if(row.has("remove")) undoBlocks.remove(pos(row.getAsJsonArray("remove")));
                            else { String id=row.get("block").getAsString(); if(!ALLOWED.contains(id)) throw new IOException("撤销记录方块无效"); undoBlocks.put(pos(row.getAsJsonArray("pos")),id); }
                        }
                    }
                } else {
                    resetUndoLog=true; JsonObject header=new JsonObject(); header.addProperty("stamp",undoStamp); undoLogPending.add(header);
                    for(var element:undo.getAsJsonArray("blocks")) {
                        var row=element.getAsJsonObject(); String id=row.get("block").getAsString();
                        if(!ALLOWED.contains(id)) throw new IOException("撤销记录方块无效");
                        undoBlocks.put(pos(row.getAsJsonArray("pos")),id); undoLogPending.add(row.deepCopy());
                    }
                }
                undoCount=undoBlocks.size();
            }
            if (saved.has("pending")) recover(saved.getAsJsonObject("pending"));
            owned.entrySet().removeIf(e->hasLoadedChunk(e.getKey()) && level.getBlockState(e.getKey()).isAir());
        } else worldId=UUID.randomUUID().toString();
        worldLoaded=true; ownedCount=owned.size(); updateAnchorDescription();
        return player;
    }

    public void pickReference(MinecraftServer target, UUID playerId, BlockPos candidate) {
        try {
            ServerPlayer player=prepareWorld(target,playerId);
            if (!player.getMainHandItem().is(SyncTool.ITEM) && !player.getOffhandItem().is(SyncTool.ITEM)) throw new IOException("请手持 SU2MC 同步工具");
            HitResult hit=player.pick(player.blockInteractionRange(),1.0f,false);
            if (!(hit instanceof BlockHitResult blockHit) || hit.getType() != HitResult.Type.BLOCK || !blockHit.getBlockPos().equals(candidate))
                throw new IOException("目标已变化或超出拾取距离，请重新拾取");
            BlockPos selected=referenceAbove?candidate.above():candidate;
            if (!level.isInWorldBounds(selected) || !level.getWorldBorder().isWithinBounds(selected)) throw new IOException("坐标超出世界边界");
            if (selected.equals(anchor)) {
                notifyReference(player,"模型参考点已确定："+format(selected));
                if (!connected) { automaticConnect=true; referencePlayer=playerId; nextConnect=0; }
                return;
            }
            if (undoRunning || undoRequested || busy || batch!=null || ack!=null) throw new IOException("当前批次尚未完成，请稍后重试");
            BlockPos previous=anchor; anchor=selected.immutable();
            try { save(null); } catch(IOException e) { anchor=previous; throw e; }
            connected=false; generation++; busy=false; updateAnchorDescription();
            referencePlayer=playerId; automaticConnect=true; nextConnect=0;
            status="模型参考点已确定："+format(selected);
            notifyReference(player,status);
        } catch(Exception e) {
            status="参考点设置失败: "+concise(e);
            ServerPlayer player=target.getPlayerList().getPlayer(playerId);
            if (player!=null) notifyReference(player,status);
        }
    }

    private static String format(BlockPos pos) { return "("+pos.getX()+", "+pos.getY()+", "+pos.getZ()+")"; }
    private static void notifyReference(ServerPlayer player,String message) {
        player.connection.send(new ClientboundSetActionBarTextPacket(Component.literal(message)));
    }

    private void updateAnchorDescription() {
        anchorDescription=anchor==null?"模型参考点：尚未设置": "模型参考点已确定："+format(anchor);
    }

    public void togglePause() { if(undoRunning || undoRequested) { status="正在撤销，请等待完成"; return; } paused = !paused; status = paused ? "生成已暂停" : "生成已继续"; }

    public void stop(MinecraftServer target) {
        if (target != server) return;
        releaseImportChunk();
        reverseScanning=false; reverseBlocks=null; reverseUpload=null; reverseSentId=null;
        generation++; connected = false; reachable = false; busy = false; paused = false;
        // The write-ahead journal already describes an unfinished batch.
        server = null; level = null; batch = null; ack = null;
        worldLoaded=false; anchor=null; updateAnchorDescription();
        automaticConnect=false; referencePlayer=null;
        owned.clear(); ownedCount = 0; undoLogPending.clear(); resetUndoLog=false;
        undoBlocks.clear(); undoCount=0; undoRunning=false; undoRequested=false; undoIterator=null;
        status = "世界已关闭 · 重新进入后连接";
    }

    public void tick(MinecraftServer target) {
        if (target != server) return;
        if(undoRunning || undoRequested) { undoTick(); return; }
        if (reverseScanning) scanReverseTick();
        if (connected && !busy && batch==null && ack==null && System.currentTimeMillis()>=nextPairingCheck) {
            nextPairingCheck=System.currentTimeMillis()+3000;
            try {
                String profile=System.getenv("USERPROFILE");
                Path file=Path.of(profile==null || profile.isBlank()?System.getProperty("user.home"):profile,".su2mc","connection.json");
                JsonObject pairing=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                if (pairing.get("port").getAsInt()!=port || !pairing.get("token").getAsString().equals(token)) {
                    connected=false; automaticConnect=true; generation++; nextConnect=0;
                    status="核心服务已更新，正在自动重新连接…";
                }
            } catch(Exception ignored) { /* Retry after atomic pairing publication finishes. */ }
        }
        if (!connected) {
            if (automaticConnect && !busy && System.currentTimeMillis()>=nextConnect) {
                nextConnect=System.currentTimeMillis()+5000;
                connect(target,referencePlayer);
            }
            return;
        }
        if (batch != null && ack == null && !paused) applyTick();
        if (busy || System.currentTimeMillis() < nextPoll) return;
        if (reverseScanning) return;
        if (reverseUpload!=null) {
            request("/v1/reverse",reverseUpload,reply->{
                reverseSentId=reply.get("job_id").getAsString();
                reverseUpload=null;
                reverseStatus="已发送："+reply.getAsJsonObject("stats").get("merged_faces").getAsInt()+" 个合并面，等待 SketchUp 接收";
            });
            return;
        }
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
                        reply.addProperty("undo_tracking",true);
                        save(reply);
                        batch = reply; results = new JsonArray(); cursor = 0;
                        status = "正在生成…";
                    } catch (Exception e) { connected = false; status = "批次拒绝: " + concise(e); }
                } else {
                    status = paused ? "生成已暂停" : (reply.get("pending").getAsInt() == 0 ? "已连接 · 等待模型变化" : "正在同步…");
                    readCounts(reply);
                }
            });
        } else if (System.currentTimeMillis() >= nextHeartbeat) {
            nextHeartbeat=System.currentTimeMillis()+5000;
            JsonObject heartbeat=new JsonObject(); heartbeat.addProperty("session_id", session);
            request("/v1/heartbeat", heartbeat, reply -> { readCounts(reply); if (conflictCount==0) status=paused?"已连接 · 生成已暂停":"已连接 · 批次待继续"; });
        }
    }

    private void readCounts(JsonObject reply) {
        if (reverseSentId!=null && reply.has("reverse_pending") && reply.get("reverse_pending").isJsonNull()) {
            reverseSentId=null; reverseStatus="SketchUp 已接收，可在 SketchUp 撤销本次导入";
        }
        pendingCount = reply.get("pending").getAsInt();
        conflictCount = reply.get("conflicts").getAsInt();
        skippedCount = reply.has("skipped") ? reply.get("skipped").getAsInt() : 0;
        ownedCount = owned.size();
        if (conflictCount > 0) status = "部分位置未加载或无法放置；靠近后可重新提交。已有方块已跳过";
    }

    private void applyTick() {
        JsonArray operations = batch.getAsJsonArray("operations");
        long deadline = System.nanoTime() + 2_000_000L;
        int count = 0;
        while (cursor < operations.size() && count++ < 256 && System.nanoTime() < deadline) {
            JsonObject operation = operations.get(cursor).getAsJsonObject();
            BlockPos workPos=pos(operation.getAsJsonArray("pos"));
            if(level.isInWorldBounds(workPos) && level.getWorldBorder().isWithinBounds(workPos) && !ensureImportChunk(workPos)) break;
            boolean allowed = true; // Recheck live air after asynchronous chunk loading.
            boolean ok = false;
            try { ok = allowed && apply(operation); }
            catch (RuntimeException e) { SU2MC.LOGGER.warn("SU2MC block rejected", e); }
            BlockPos resultPos=pos(operation.getAsJsonArray("pos"));
            boolean occupied=level.isInWorldBounds(resultPos) && hasLoadedChunk(resultPos) && !level.getBlockState(resultPos).isAir();
            results.add(ok ? "ok" : occupied ? "skipped" : "conflict"); cursor++;
        }
        ownedCount = owned.size();
        if (cursor == operations.size()) {
            releaseImportChunk();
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
            if (!seen.add(p))
                throw new IOException("批次包含重复坐标");
            String action = op.get("op").getAsString();
            if (!action.equals("set")) throw new IOException("未知操作");
            if (action.equals("set") && !ALLOWED.contains(op.get("block").getAsString())) throw new IOException("方块不在许可列表");
        }
    }

    private boolean eligible(JsonObject op) {
        BlockPos p = pos(op.getAsJsonArray("pos"));
        if (!level.isInWorldBounds(p) || !level.getWorldBorder().isWithinBounds(p) || !hasLoadedChunk(p)) return false;
        BlockState actual = level.getBlockState(p);
        return actual.isAir();
    }

    private boolean apply(JsonObject op) {
        if (!op.get("op").getAsString().equals("set") || !eligible(op)) return false;
        BlockPos p = pos(op.getAsJsonArray("pos"));
        boolean release = op.get("op").getAsString().equals("release");
        BlockState target = release ? Blocks.AIR.defaultBlockState() : state(op.get("block").getAsString());
        if (!release && !target.canSurvive(level, p)) return false;
        if (!level.getBlockState(p).equals(target) && !level.setBlock(p, target, 3)) return false;
        // Neighbor updates can remove unsupported plants or alter connected shapes.
        // Never claim ownership of a state we did not actually place.
        if (!level.getBlockState(p).equals(target)) return false;
        if (release) owned.remove(p); else owned.put(p, op.get("block").getAsString());
        recordUndo(p,op.get("block").getAsString(),batch);
        return true;
    }

    private void recover(JsonObject pending) throws IOException {
        JsonArray ops = pending.getAsJsonArray("operations"), checks = pending.getAsJsonArray("eligible");
        for (int i = 0; i < ops.size(); i++) {
            if (!checks.get(i).getAsBoolean()) continue;
            JsonObject op = ops.get(i).getAsJsonObject(); BlockPos p = pos(op.getAsJsonArray("pos"));
            if (!hasLoadedChunk(p)) continue; // Never claim uncertain blocks in unloaded chunks after a crash.
            BlockState current = level.getBlockState(p);
            if (op.get("op").getAsString().equals("release")) {
                if (current.isAir()) owned.remove(p);
            } else if (current.equals(state(op.get("block").getAsString()))) {
                owned.put(p, op.get("block").getAsString());
                if(pending.has("undo_tracking")) recordUndo(p,op.get("block").getAsString(),pending);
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
    private void flushUndoLog() throws IOException {
        if(undoLogPending.isEmpty()) return;
        StringBuilder text=new StringBuilder(); for(var row:undoLogPending) text.append(row.toString()).append('\n');
        Path log=stateFile.resolveSibling("su2mc-undo.jsonl");
        if(resetUndoLog) Files.writeString(log,text,StandardCharsets.UTF_8,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING);
        else Files.writeString(log,text,StandardCharsets.UTF_8,StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        undoLogPending.clear(); resetUndoLog=false;
    }

    private void save(JsonObject pending) throws IOException {
        JsonObject value = new JsonObject(); value.addProperty("world_id", worldId); value.addProperty("dimension", dimension());
        value.add("anchor", xyz(anchor)); value.add("owned", new JsonArray()); if(pending!=null) value.add("pending",pending);
        flushUndoLog();
        if(undoStamp!=null) {
            JsonObject undo=new JsonObject(); undo.addProperty("stamp",undoStamp); undo.addProperty("log","su2mc-undo.jsonl"); value.add("undo",undo);
        }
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
                HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(path.equals("/v1/reverse")?60:10)).header("Authorization", "Bearer "+requestToken);
                if(body!=null) b.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString())); else b.GET();
                HttpResponse<String> response = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
                if(response.statusCode()!=200) throw new IOException("HTTP "+response.statusCode()+": "+response.body().substring(0,Math.min(response.body().length(),180)));
                return JsonParser.parseString(response.body()).getAsJsonObject();
            } catch(Exception e) { throw new CompletionException(e); }
        }, io).whenComplete((reply,error) -> executor.execute(() -> {
            if(requestGeneration!=generation || executor!=server) return;
            busy=false; nextPoll=System.currentTimeMillis()+(error==null?250:2000);
            if(error!=null) {
                reachable=false;
                String detail=concise(error);
                if (path.equals("/v1/reverse") && (detail.startsWith("HTTP 400") || detail.startsWith("HTTP 413") || detail.startsWith("HTTP 409"))) {
                    reverseUpload=null; reverseStatus="导出被拒绝："+detail; reachable=true; return;
                }
                if(detail.startsWith("HTTP 409") || detail.startsWith("HTTP 401")) {
                    connected=false;
                    automaticConnect=batch==null && ack==null;
                    status="服务会话已变化，请重新连接，然后在 SU 同步所选。";
                } else status="服务未连接，保留批次并自动重试: "+detail;
                return;
            }
            reachable=true;
            try { success.accept(reply); } catch(Exception e) { connected=false; status="响应无效: "+concise(e); }
        }));
    }
    private static String concise(Throwable e) {
        while(e.getCause()!=null) e=e.getCause();
        String s=e.getMessage(); return s==null?e.getClass().getSimpleName():s.substring(0,Math.min(s.length(),160));
    }
}
