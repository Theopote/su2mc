package com.su2mc.client;

import com.su2mc.SU2MC;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.core.BlockPos;
import java.util.function.BiConsumer;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;

public final class SyncScreen extends Screen {
    private final BlockPos candidate;
    private boolean above;
    private int left, top, panelWidth;
    public SyncScreen(BlockPos candidate) {
        super(Component.literal("SU2MC · 模型同步"));
        this.candidate=candidate;
    }
    @Override protected void init() {
        panelWidth = Math.min(390, width-24); left=(width-panelWidth)/2; top=Math.max(8,(height-210)/2);
        int half=(panelWidth-8)/2;
        addRenderableWidget(Button.builder(Component.literal("连接本机服务"), b -> onServer(SU2MC.BRIDGE::connect)).bounds(left,top+92,half,20).build());
        addRenderableWidget(Button.builder(Component.literal("拾取方块作为原点"), b -> SU2MCClient.beginPick()).bounds(left+half+8,top+92,half,20).build());
        addRenderableWidget(Button.builder(Component.literal(above?"上方一格":"方块本身"), b -> {
            above=!above; b.setMessage(Component.literal(above?"上方一格":"方块本身"));
        }).bounds(left,top+132,100,20).build());
        Button accept=addRenderableWidget(Button.builder(Component.literal("确认使用此原点"), b -> {
            boolean chosenAbove=above;
            onServer((s,p)->SU2MC.BRIDGE.selectAnchor(s,p,candidate,chosenAbove));
        }).bounds(left+108,top+132,panelWidth-108,20).build());
        accept.active=candidate!=null && minecraft.getSingleplayerServer()!=null;
        addRenderableWidget(Button.builder(Component.literal("暂停 / 继续生成"), b -> onServer((s,p)->SU2MC.BRIDGE.togglePause())).bounds(left,top+158,half,20).build());
        addRenderableWidget(Button.builder(Component.literal("返回游戏"), b -> onClose()).bounds(left+half+8,top+158,half,20).build());
    }
    private void onServer(BiConsumer<MinecraftServer,UUID> action) {
        var server = minecraft.getSingleplayerServer();
        if(server!=null && minecraft.player!=null) { UUID id=minecraft.player.getUUID(); server.execute(()->action.accept(server,id)); }
    }
    @Override public void extractRenderState(GuiGraphicsExtractor g,int mx,int my,float delta) {
        super.extractRenderState(g,mx,my,delta);
        g.centeredText(font,title,width/2,top,0xFFFFFFFF);
        String message=minecraft.getSingleplayerServer()==null?"仅支持本机单人世界":SU2MC.BRIDGE.status();
        String first=font.plainSubstrByWidth(message,panelWidth);
        g.text(font,first,left,top+19,0xFF8DE2C5);
        g.text(font,font.plainSubstrByWidth(message.substring(first.length()),panelWidth),left,top+31,0xFF8DE2C5);
        g.text(font,font.plainSubstrByWidth(SU2MC.BRIDGE.anchorDescription(),panelWidth),left,top+48,0xFFFFFFFF);
        g.text(font,"对应 SketchUp 模型全局原点 (0, 0, 0)",left,top+62,0xFFB5BFCD);
        g.text(font,font.plainSubstrByWidth(SU2MC.BRIDGE.counts(),panelWidth),left,top+76,0xFFB5BFCD);
        String selected=candidate==null?"候选：用同步工具右键一个方块":"候选坐标："+format(above?candidate.above():candidate);
        g.text(font,font.plainSubstrByWidth(selected,panelWidth),left,top+118,0xFFFFD68A);
        g.text(font,font.plainSubstrByWidth("参考方块不会被自动删除；选上方一格可避开地面。",panelWidth),left,top+189,0xFFB5BFCD);
    }
    @Override public boolean isPauseScreen() { return false; }
    private static String format(BlockPos pos) { return pos.getX()+", "+pos.getY()+", "+pos.getZ(); }
}
