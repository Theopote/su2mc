package com.su2mc.client;

import com.su2mc.SU2MC;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import java.util.function.BiConsumer;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.NonNull;

public final class SyncScreen extends Screen {
    private int left, top, panelWidth;
    private Button positionMode;
    private int exportRadius=8;
    public SyncScreen() {
        super(Component.literal("SU2MC · 模型同步"));
    }
    @Override protected void init() {
        panelWidth = Math.min(360, width-24); left=(width-panelWidth)/2; top=Math.max(8,(height-242)/2);
        int half=(panelWidth-8)/2;
        addRenderableWidget(Button.builder(Component.literal("重新连接"), b -> onServer(SU2MC.BRIDGE::connect)).bounds(left,top+92,half,20).build());
        addRenderableWidget(Button.builder(Component.literal("返回游戏设置参考点"), b -> SU2MCClient.beginPick()).bounds(left+half+8,top+92,half,20).build());
        addRenderableWidget(Button.builder(Component.literal("暂停 / 继续生成"), b -> onServer((s,p)->SU2MC.BRIDGE.togglePause())).bounds(left,top+118,half,20).build());
        addRenderableWidget(Button.builder(Component.literal("返回游戏"), b -> onClose()).bounds(left+half+8,top+118,half,20).build());
        positionMode=addRenderableWidget(Button.builder(Component.literal("拾取位置："+(SU2MC.BRIDGE.referenceAbove()?"上方一格":"方块本身")), b -> onServer((s, p)->SU2MC.BRIDGE.toggleReferenceAbove())).bounds(left,top+144,panelWidth,20).build());
        addRenderableWidget(new AbstractSliderButton(left,top+170,half,20,Component.empty(),(exportRadius-1)/15.0) {
            { updateMessage(); }
            @Override protected void updateMessage() { setMessage(Component.literal("导出半径："+(1+(int)Math.round(value*15))+" 格")); }
            @Override protected void applyValue() { exportRadius=1+(int)Math.round(value*15); }
        });
        addRenderableWidget(Button.builder(Component.literal("导入到 SketchUp"),b->{
            int radius=exportRadius; onServer((s,p)->SU2MC.BRIDGE.exportArea(s,p,radius));
        }).bounds(left+half+8,top+170,half,20).build());
    }
    private void onServer(BiConsumer<MinecraftServer,UUID> action) {
        var server = minecraft.getSingleplayerServer();
        if(server!=null && minecraft.player!=null) { UUID id=minecraft.player.getUUID(); server.execute(()->action.accept(server,id)); }
    }
    @Override public void extractRenderState(@NonNull GuiGraphicsExtractor g, int mx, int my, float delta) {
        super.extractRenderState(g,mx,my,delta);
        positionMode.setMessage(Component.literal("下次拾取："+(SU2MC.BRIDGE.referenceAbove()?"上方一格":"方块本身")));
        g.centeredText(font,title,width/2,top,0xFFFFFFFF);
        String message=minecraft.getSingleplayerServer()==null?"仅支持本机单人世界":SU2MC.BRIDGE.status();
        String first=font.plainSubstrByWidth(message,panelWidth);
        int connectionColor=SU2MC.BRIDGE.connected()?0xFF8DE2C5:0xFFFF8A8A;
        g.text(font,first,left,top+19,connectionColor);
        g.text(font,font.plainSubstrByWidth(message.substring(first.length()),panelWidth),left,top+31,connectionColor);
        g.text(font,font.plainSubstrByWidth(SU2MC.BRIDGE.anchorDescription(),panelWidth),left,top+48,0xFFFFFFFF);
        g.text(font,"对应 SketchUp 模型全局原点 (0, 0, 0)",left,top+62,0xFFB5BFCD);
        g.text(font,font.plainSubstrByWidth(SU2MC.BRIDGE.counts(),panelWidth),left,top+76,0xFFB5BFCD);
        g.text(font,"半径 1–16 格 · 当前边长 "+(2*exportRadius+1)+" 格",left,top+195,0xFFB5BFCD);
        g.text(font,font.plainSubstrByWidth(SU2MC.BRIDGE.reverseStatus(),panelWidth),left,top+210,0xFFB5BFCD);
        g.text(font,"右键方块设点；特殊形状按完整体素近似。",left,top+225,0xFFB5BFCD);
    }
    @Override public boolean isPauseScreen() { return false; }
}
