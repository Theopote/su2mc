package com.su2mc.client;

import com.su2mc.SU2MC;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import java.util.function.BiConsumer;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.NonNull;

/** Widget container rendered as a HUD sidebar; never installed as the game's Screen. */
public final class SyncScreen extends Screen {
    private static final int VIEW_TOP=30, BOTTOM_SPACE=28, CONTENT_HEIGHT=386;
    private int panelWidth, scroll;
    private Button positionMode, undoButton, collapseButton;
    private int exportRadius=8;
    public SyncScreen() { super(Component.literal("SU2MC · 模型同步")); }
    public boolean contains(double x,double y) { return x>=0 && x<panelWidth && y>=0 && y<height; }
    @Override protected void init() {
        panelWidth=Math.max(1,width/4);
        scroll=Math.min(scroll,maxScroll());
        int w=Math.max(1,panelWidth-12);
        collapseButton=addRenderableWidget(Button.builder(Component.literal(">"), b->SyncPanelOverlay.collapse()).bounds(Math.max(0,panelWidth-20),5,18,20).tooltip(Tooltip.create(Component.literal("收起到右侧边缘"))).build());
        button("重新连接",92,b->onServer(SU2MC.BRIDGE::connect));
        button("设置参考点",116,b->SU2MCClient.beginPick());
        button("暂停 / 继续生成",140,b->onServer((s,p)->SU2MC.BRIDGE.togglePause()));
        positionMode=button("拾取位置：方块本身",164,b->onServer((s,p)->SU2MC.BRIDGE.toggleReferenceAbove()));
        addRenderableWidget(new AbstractSliderButton(6,VIEW_TOP+188-scroll,w,20,Component.empty(),(exportRadius-1)/63.0) {
            { updateMessage(); }
            @Override protected void updateMessage() { setMessage(fit("导出半径："+(1+(int)Math.round(value*63))+" 格")); }
            @Override protected void applyValue() { exportRadius=1+(int)Math.round(value*63); }
        });
        button("导入到 SketchUp",212,b->{ int radius=exportRadius; onServer((s,p)->SU2MC.BRIDGE.exportArea(s,p,radius)); });
        undoButton=button("撤销上次导入",310,b->onServer(SU2MC.BRIDGE::undoImport));
        button("关闭面板",362,b->SyncPanelOverlay.close(true));
    }
    private Component fit(String text) { return Component.literal(font.plainSubstrByWidth(text,Math.max(1,panelWidth-20))); }
    private Button button(String text,int y,Button.OnPress action) {
        Button button=addRenderableWidget(Button.builder(fit(text),action).bounds(6,VIEW_TOP+y-scroll,Math.max(1,panelWidth-12),20).build());
        button.setTooltip(Tooltip.create(Component.literal(text)));
        return button;
    }
    private int maxScroll() { return Math.max(0,CONTENT_HEIGHT-Math.max(1,height-VIEW_TOP-BOTTOM_SPACE)); }
    private void scrollTo(int value) {
        int previous=scroll;
        scroll=Math.max(0,Math.min(maxScroll(),value));
        for(var child:children()) if(child instanceof AbstractWidget widget) { if(widget!=collapseButton) widget.setY(widget.getY()+previous-scroll); }
    }
    @Override public boolean mouseScrolled(double x,double y,double horizontal,double vertical) {
        scrollTo(scroll-(int)Math.round(vertical*24)); return true;
    }
    @Override public boolean keyPressed(KeyEvent event) {
        boolean handled=super.keyPressed(event);
        if(getFocused() instanceof AbstractWidget widget && widget!=collapseButton) {
            if(widget.getY()<VIEW_TOP) scrollTo(scroll+widget.getY()-VIEW_TOP);
            else if(widget.getY()+widget.getHeight()>height-BOTTOM_SPACE)
                scrollTo(scroll+widget.getY()+widget.getHeight()-(height-BOTTOM_SPACE));
        }
        return handled;
    }
    @Override public boolean mouseClicked(MouseButtonEvent event,boolean doubleClick) {
        if(event.y()<VIEW_TOP) return super.mouseClicked(event,doubleClick);
        if (event.y()<VIEW_TOP || event.y()>=height-BOTTOM_SPACE) return false;
        return super.mouseClicked(event,doubleClick);
    }
    private void onServer(BiConsumer<MinecraftServer,UUID> action) {
        var server=minecraft.getSingleplayerServer();
        if(server!=null && minecraft.player!=null) { UUID id=minecraft.player.getUUID(); server.execute(()->action.accept(server,id)); }
    }
    private void text(GuiGraphicsExtractor g,String text,int y,int lines,int color) {
        String remaining=text;
        for(int i=0;i<lines && !remaining.isEmpty();i++) {
            String part=font.plainSubstrByWidth(remaining,Math.max(1,panelWidth-12));
            if(part.isEmpty()) break;
            g.text(font,part,6,VIEW_TOP+y-scroll+i*12,color);
            remaining=remaining.substring(part.length());
        }
    }
    @Override public void extractRenderState(@NonNull GuiGraphicsExtractor g,int mx,int my,float delta) {
        g.fill(0,0,panelWidth,height,0xED151D27);
        g.fill(panelWidth-1,0,panelWidth,height,0xFF2E856E);
        g.text(font,font.plainSubstrByWidth(title.getString(),Math.max(1,panelWidth-28)),6,10,0xFFFFFFFF);
        undoButton.active=SU2MC.BRIDGE.canUndo();
        positionMode.setMessage(fit("拾取位置："+(SU2MC.BRIDGE.referenceAbove()?"上方一格":"方块本身")));
        g.enableScissor(0,VIEW_TOP,panelWidth,Math.max(VIEW_TOP,height-BOTTOM_SPACE));
        super.extractRenderState(g,mx,my,delta);
        String message=minecraft.getSingleplayerServer()==null?"仅支持本机单人世界":SU2MC.BRIDGE.status();
        text(g,message,0,2,SU2MC.BRIDGE.connected()?0xFF8DE2C5:0xFFFF8A8A);
        text(g,SU2MC.BRIDGE.anchorDescription(),30,2,0xFFFFFFFF);
        text(g,"SU 原点 (0,0,0)",56,1,0xFFB5BFCD);
        text(g,SU2MC.BRIDGE.counts(),72,1,0xFFB5BFCD);
        text(g,"范围 1–64 · 边长 "+(2*exportRadius+1)+" 格",238,1,0xFFB5BFCD);
        text(g,SU2MC.BRIDGE.reverseStatus(),254,2,0xFFB5BFCD);
        text(g,"右键方块设点；特殊形状按体素近似。",282,2,0xFFB5BFCD);
        text(g,SU2MC.BRIDGE.undoStatus(),334,2,0xFFB5BFCD);
        g.disableScissor();
        collapseButton.extractRenderState(g,mx,my,delta);
        if(maxScroll()>0) {
            int track=Math.max(1,height-VIEW_TOP-BOTTOM_SPACE), thumb=Math.max(12,track*track/CONTENT_HEIGHT);
            int y=VIEW_TOP+(track-thumb)*scroll/maxScroll();
            g.fill(panelWidth-3,y,panelWidth-1,y+thumb,0xFF63B79E);
        }
        g.text(font,font.plainSubstrByWidth("面板外：中键转视角",Math.max(1,panelWidth-12)),6,height-22,0xFF8DE2C5);
        g.text(font,font.plainSubstrByWidth("K / Esc 关闭 · 滚轮翻页",Math.max(1,panelWidth-12)),6,height-11,0xFFB5BFCD);
    }
    @Override public void onClose() { SyncPanelOverlay.close(true); }
    @Override public boolean isPauseScreen() { return false; }
}
