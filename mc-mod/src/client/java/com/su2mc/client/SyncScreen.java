package com.su2mc.client;

import com.su2mc.SU2MC;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import java.util.function.BiConsumer;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;

public final class SyncScreen extends Screen {
    private int left, top, panelWidth;
    public SyncScreen() { super(Component.literal("SU2MC · 模型同步")); }
    @Override protected void init() {
        panelWidth = Math.min(360, width-24); left=(width-panelWidth)/2; top=Math.max(10,(height-220)/2);
        addRenderableWidget(Button.builder(Component.literal("连接本机服务"), b -> onServer(SU2MC.BRIDGE::connect)).bounds(left,top+80,panelWidth,20).build());
        addRenderableWidget(Button.builder(Component.literal("锚点设为当前位置北侧 5 格"), b -> onServer(SU2MC.BRIDGE::setAnchor)).bounds(left,top+104,panelWidth,20).build());
        addRenderableWidget(Button.builder(Component.literal("暂停 / 继续生成"), b -> onServer((s,p)->SU2MC.BRIDGE.togglePause())).bounds(left,top+128,panelWidth,20).build());
        addRenderableWidget(Button.builder(Component.literal("返回游戏"), b -> onClose()).bounds(left,top+176,panelWidth,20).build());
    }
    private void onServer(BiConsumer<MinecraftServer,UUID> action) {
        var server = minecraft.getSingleplayerServer();
        if(server!=null && minecraft.player!=null) { UUID id=minecraft.player.getUUID(); server.execute(()->action.accept(server,id)); }
    }
    @Override public void extractRenderState(GuiGraphicsExtractor g,int mx,int my,float delta) {
        super.extractRenderState(g,mx,my,delta);
        g.centeredText(font,title,width/2,top,0xFFFFFFFF);
        String message=minecraft.getSingleplayerServer()==null?"仅支持本机单人世界":SU2MC.BRIDGE.status();
        g.text(font,font.plainSubstrByWidth(message,panelWidth),left,top+24,0xFF8DE2C5);
        g.text(font,font.plainSubstrByWidth(SU2MC.BRIDGE.counts(),panelWidth),left,top+40,0xFFFFFFFF);
        g.text(font,"先启动核心服务，再从 SketchUp 同步所选组。",left,top+58,0xFFB5BFCD);
        g.text(font,"仅写空气或自己生成的方块；未加载区域会跳过。",left,top+156,0xFFB5BFCD);
    }
    @Override public boolean isPauseScreen() { return false; }
}
