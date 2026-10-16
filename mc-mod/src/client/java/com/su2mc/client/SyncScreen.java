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
    private static final int VIEW_TOP=30, BOTTOM_SPACE=8, CONTENT_HEIGHT=278;
    private int panelWidth, scroll;
    private Button positionMode, undoButton, collapseButton;
    private int exportRadius=8;
    private String lastUndoHint;
    private final java.util.Map<AbstractWidget,Component> hoverHelp=new java.util.IdentityHashMap<>();
    private AbstractWidget hoveredWidget;
    private long hoverStarted;
    public SyncScreen() { super(Component.literal("SU2MC · 模型同步")); }
    public boolean contains(double x,double y) { return x>=0 && x<panelWidth && y>=0 && y<height; }
    @Override protected void init() {
        lastUndoHint=null; hoveredWidget=null; hoverHelp.clear();
        panelWidth=Math.max(1,width/4);
        scroll=Math.min(scroll,maxScroll());
        int w=Math.max(1,panelWidth-12);
        collapseButton=addRenderableWidget(Button.builder(Component.literal("<"), b->SyncPanelOverlay.collapse()).bounds(Math.max(0,panelWidth-20),5,18,20).tooltip(Tooltip.create(Component.literal("收起到左侧边缘；点击左侧窄条展开"))).build());
        explain(collapseButton,"收起到左侧边缘；点击左侧窄条展开");
        button("重新连接",72,b->onServer(SU2MC.BRIDGE::connect));
        explain(button("设置参考点",94,b->SU2MCClient.beginPick()),"返回游戏，手持同步工具右键方块设点；该点对应 SketchUp 全局原点。");
        explain(button("暂停 / 继续",116,b->onServer((s,p)->SU2MC.BRIDGE.togglePause())),"暂停或继续模型生成；撤销后默认保持暂停。");
        positionMode=button("拾取：方块本身",138,b->onServer((s,p)->SU2MC.BRIDGE.toggleReferenceAbove()));
        explain(positionMode,"切换下次设点的坐标：方块本身或上方一格。");
        addRenderableWidget(new AbstractSliderButton(6,VIEW_TOP+160-scroll,w,20,Component.empty(),(exportRadius-1)/63.0) {
            { updateMessage(); explain(this,"半径 1–64 格，以参考点为中心，区域边长为 2 × 半径 + 1。"); }
            @Override protected void updateMessage() { setMessage(fit("半径："+(1+(int)Math.round(value*63))+" 格")); }
            @Override protected void applyValue() { exportRadius=1+(int)Math.round(value*63); }
        });
        explain(button("导入到 SketchUp",182,b->{ int radius=exportRadius; onServer((s,p)->SU2MC.BRIDGE.exportArea(s,p,radius)); }),"导出参考点周围区域，SketchUp 自动接收为独立组。特殊形状按体素近似。");
        undoButton=button("撤销上次导入",204,b->onServer(SU2MC.BRIDGE::undoImport));
        explain(button("关闭面板",228,b->SyncPanelOverlay.close(true)),"K / Esc 关闭；面板内滚轮翻页；面板外按住中键转视角。");
    }
    private Component fit(String text) { return Component.literal(font.plainSubstrByWidth(text,Math.max(1,panelWidth-20))); }
    private Button button(String text,int y,Button.OnPress action) {
        Button button=addRenderableWidget(Button.builder(fit(text),action).bounds(6,VIEW_TOP+y-scroll,Math.max(1,panelWidth-12),20).build());
        explain(button,text);
        return button;
    }
    private <T extends AbstractWidget> T explain(T widget,String text) {
        Component message=Component.literal(text); hoverHelp.put(widget,message);
        widget.setTooltip(Tooltip.create(message)); widget.setTooltipDelay(java.time.Duration.ofMillis(400));
        return widget;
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
        String undoHint="仅撤销最近一次实际放置的方块；已变更或带容器的位置保留。";
        if(!SU2MC.BRIDGE.undoStatus().isEmpty()) undoHint+="\n"+SU2MC.BRIDGE.undoStatus();
        if(!undoHint.equals(lastUndoHint)) { explain(undoButton,undoHint); lastUndoHint=undoHint; }
        positionMode.setMessage(fit("拾取："+(SU2MC.BRIDGE.referenceAbove()?"上方一格":"方块本身")));
        g.enableScissor(0,VIEW_TOP,panelWidth,Math.max(VIEW_TOP,height-BOTTOM_SPACE));
        super.extractRenderState(g,mx,my,delta);
        String message=minecraft.getSingleplayerServer()==null?"仅支持本机单人世界":SU2MC.BRIDGE.status();
        text(g,message,0,2,SU2MC.BRIDGE.connected()?0xFF8DE2C5:0xFFFF8A8A);
        text(g,SU2MC.BRIDGE.anchorDescription(),30,2,0xFFFFFFFF);
        text(g,SU2MC.BRIDGE.counts(),54,1,0xFFB5BFCD);
        text(g,SU2MC.BRIDGE.reverseStatus(),252,2,0xFFB5BFCD);
        g.disableScissor();
        collapseButton.extractRenderState(g,mx,my,delta);
        // HUD containers are not vanilla Screens; render hover help explicitly,
        // including disabled buttons, and ignore clipped/scrolled-out widgets.
        AbstractWidget hovered=null;
        for(var child:children()) if(child instanceof AbstractWidget widget && widget.visible
                && (widget==collapseButton || (my>=VIEW_TOP && my<height-BOTTOM_SPACE))
                && mx>=widget.getX() && mx<widget.getX()+widget.getWidth()
                && my>=widget.getY() && my<widget.getY()+widget.getHeight()) { hovered=widget; break; }
        if(hovered!=hoveredWidget) { hoveredWidget=hovered; hoverStarted=System.nanoTime(); }
        if(maxScroll()>0) {
            int track=Math.max(1,height-VIEW_TOP-BOTTOM_SPACE), thumb=Math.max(12,track*track/CONTENT_HEIGHT);
            int y=VIEW_TOP+(track-thumb)*scroll/maxScroll();
            g.fill(panelWidth-3,y,panelWidth-1,y+thumb,0xFF63B79E);
        }
        if(hovered!=null && hoverHelp.containsKey(hovered) && System.nanoTime()-hoverStarted>=400_000_000L)
            g.tooltip(font,Tooltip.splitTooltip(minecraft,hoverHelp.get(hovered)).stream()
                .map(net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent::create).toList(),mx,my,
                net.minecraft.client.gui.screens.inventory.tooltip.DefaultTooltipPositioner.INSTANCE,null,false);


    }
    @Override public void onClose() { SyncPanelOverlay.close(true); }
    @Override public boolean isPauseScreen() { return false; }
}
