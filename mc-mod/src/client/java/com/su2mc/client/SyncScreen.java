package com.su2mc.client;

import com.su2mc.SU2MC;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.Click;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.input.KeyInput;
import net.minecraft.client.util.InputUtil;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.text.Text;
import java.util.function.BiConsumer;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;

/**
 * Left-docked sync sidebar. Runs either inside {@link SyncPanelOverlay} (HUD mode,
 * keeping WASD + middle-drag look outside the panel) or as a native Minecraft
 * {@link Screen} ({@code nativeScreen = true}, Shift+K / {@code /su2mc ui}) to
 * bypass ImGui / raw-GLFW input hijacking from other mods.
 */
public final class SyncScreen extends Screen {
    private static final int VIEW_TOP=30, BOTTOM_SPACE=8, CONTENT_HEIGHT=344;
    private final boolean nativeScreen;
    private int panelWidth, scroll;
    private ButtonWidget pickReference, applyReference, lockReference, clearReference, positionMode, undoButton, collapseButton;
    private TextFieldWidget referenceX, referenceY, referenceZ;
    private net.minecraft.util.math.BlockPos displayedAnchor;
    private int exportRadius=8;
    private String lastUndoHint;
    private PanelConfirm localConfirm;
    private final java.util.Map<ClickableWidget,Text> hoverHelp=new java.util.IdentityHashMap<>();
    private ClickableWidget hoveredWidget;
    private long hoverStarted;
    public SyncScreen() { this(false); }
    public SyncScreen(boolean nativeScreen) {
        super(Text.literal(nativeScreen ? "SU2MC · 兼容窗口" : "SU2MC · 模型同步"));
        this.nativeScreen = nativeScreen;
    }
    public boolean isNativeScreen() { return nativeScreen; }
    public boolean contains(double x,double y) { return x>=0 && x<panelWidth && y>=0 && y<height; }

    public void showLocalConfirm(String title, String body, String yesLabel, String noLabel,
                                 Runnable onYes, Runnable onNo) {
        localConfirm = new PanelConfirm(title, body, yesLabel, noLabel, () -> {
            localConfirm = null;
            if (onYes != null) onYes.run();
        }, () -> {
            localConfirm = null;
            if (onNo != null) onNo.run();
        });
    }

    public void forceCloseNative() {
        localConfirm = null;
        if (nativeScreen && client != null && client.currentScreen == this) {
            client.setScreen(null);
        }
    }

    private PanelConfirm activeConfirm() {
        return nativeScreen ? localConfirm : SyncPanelOverlay.pendingConfirm();
    }

    @Override protected void init() {
        lastUndoHint=null; hoveredWidget=null; hoverHelp.clear();
        panelWidth=Math.max(1,width/4);
        scroll=Math.min(scroll,maxScroll());
        int w=Math.max(1,panelWidth-12);
        if (nativeScreen) {
            collapseButton=addDrawableChild(ButtonWidget.builder(Text.literal("×"), b->close()).dimensions(Math.max(0,panelWidth-20),5,18,20).build());
            explain(collapseButton,"关闭兼容窗口（K / Esc）");
        } else {
            collapseButton=addDrawableChild(ButtonWidget.builder(Text.literal("<"), b->SyncPanelOverlay.collapse()).dimensions(Math.max(0,panelWidth-20),5,18,20).tooltip(Tooltip.of(Text.literal("收起到左侧边缘；点击左侧窄条展开"))).build());
            explain(collapseButton,"收起到左侧边缘；点击左侧窄条展开");
        }
        button("重新连接",72,b->{ onServer(SU2MC.BRIDGE::connect); SU2MCClient.flashBridgeStatusSoon(); });
        pickReference=button("工具拾取参考点",94,b->SU2MCClient.beginPick());
        explain(pickReference,"返回游戏，手持同步工具右键方块设点；该点对应 SketchUp 全局原点。锁定后不可拾取。");
        int fieldGap=3, fieldWidth=Math.max(1,(w-fieldGap*2)/3);
        referenceX=addDrawableChild(new TextFieldWidget(textRenderer,6,VIEW_TOP+116-scroll,fieldWidth,20,Text.literal("X")));
        referenceY=addDrawableChild(new TextFieldWidget(textRenderer,6+fieldWidth+fieldGap,VIEW_TOP+116-scroll,fieldWidth,20,Text.literal("Y")));
        referenceZ=addDrawableChild(new TextFieldWidget(textRenderer,6+(fieldWidth+fieldGap)*2,VIEW_TOP+116-scroll,fieldWidth,20,Text.literal("Z")));
        for(var field:new TextFieldWidget[]{referenceX,referenceY,referenceZ}) {
            field.setMaxLength(12);
            field.setTextPredicate(text->text.matches("-?\\d*"));
            field.setPlaceholder(Text.literal(field==referenceX?"X":field==referenceY?"Y":"Z"));
            explain(field,"输入 Minecraft 方块整数坐标；点击“应用坐标”后生效。");
        }
        int half=Math.max(1,(w-4)/2);
        applyReference=addDrawableChild(ButtonWidget.builder(fit("应用坐标"),b->{
            onServer((s,p)->SU2MC.BRIDGE.setReferenceCoordinates(s,p,referenceX.getText(),referenceY.getText(),referenceZ.getText()));
            SU2MCClient.flashBridgeStatusSoon();
        }).dimensions(6,VIEW_TOP+138-scroll,half,20).build());
        explain(applyReference,"将三个输入框设为 SketchUp 原点；锁定后需先解锁。");
        lockReference=addDrawableChild(ButtonWidget.builder(fit("锁定参考点"),b->{
            onServer(SU2MC.BRIDGE::toggleReferenceLock);
            SU2MCClient.flashBridgeStatusSoon();
        }).dimensions(10+half,VIEW_TOP+138-scroll,w-half-4,20).build());
        explain(lockReference,"锁定后，工具拾取和手动输入都不能改变参考点；标记仍保持显示。");
        clearReference=button("清除参考点",160,b->SU2MCClient.requestClearReference());
        explain(clearReference,"清除当前参考点坐标；点击后会在面板内确认。锁定时需先解锁。");
        explain(button("暂停 / 继续",182,b->onServer((s,p)->SU2MC.BRIDGE.togglePause())),"暂停或继续模型生成；撤销后默认保持暂停。");
        positionMode=button("拾取：方块本身",204,b->onServer((s,p)->SU2MC.BRIDGE.toggleReferenceAbove()));
        explain(positionMode,"切换下次设点的坐标：方块本身或上方一格。");
        addDrawableChild(new SliderWidget(6,VIEW_TOP+226-scroll,w,20,Text.empty(),(exportRadius-1)/63.0) {
            { updateMessage(); explain(this,"半径 1–64 格，以参考点为中心，区域边长为 2 × 半径 + 1。"); }
            @Override protected void updateMessage() { setMessage(fit("半径："+(1+(int)Math.round(value*63))+" 格")); }
            @Override protected void applyValue() { exportRadius=1+(int)Math.round(value*63); }
        });
        explain(button("导入到 SketchUp",248,b->{ int radius=exportRadius; onServer((s,p)->SU2MC.BRIDGE.exportArea(s,p,radius)); }),"导出参考点周围区域，SketchUp 自动接收为独立组。特殊形状按体素近似。");
        undoButton=button("撤销上次导入",270,b->onServer(SU2MC.BRIDGE::undoImport));
        explain(button("关闭面板",292,b->close()), nativeScreen
                ? "K / Esc 关闭；兼容窗口模式不与其他模组抢输入。"
                : "K / Esc 关闭；面板外可移动与按住中键转视角。若与其他模组抢输入，按 Shift+K 或 /su2mc ui 打开兼容窗口。");
        displayedAnchor=null;
        syncReferenceFields();
    }
    private Text fit(String text) { return Text.literal(textRenderer.trimToWidth(text,Math.max(1,panelWidth-20))); }
    private ButtonWidget button(String text,int y,ButtonWidget.PressAction action) {
        ButtonWidget button=addDrawableChild(ButtonWidget.builder(fit(text),action).dimensions(6,VIEW_TOP+y-scroll,Math.max(1,panelWidth-12),20).build());
        explain(button,text);
        return button;
    }
    private <T extends ClickableWidget> T explain(T widget,String text) {
        Text message=Text.literal(text); hoverHelp.put(widget,message);
        if (!nativeScreen) {
            widget.setTooltip(Tooltip.of(message)); widget.setTooltipDelay(java.time.Duration.ofMillis(400));
        }
        return widget;
    }
    private int maxScroll() { return Math.max(0,CONTENT_HEIGHT-Math.max(1,height-VIEW_TOP-BOTTOM_SPACE)); }
    private void scrollTo(int value) {
        int previous=scroll;
        scroll=Math.max(0,Math.min(maxScroll(),value));
        for(var child:children()) if(child instanceof ClickableWidget widget) { if(widget!=collapseButton) widget.setY(widget.getY()+previous-scroll); }
    }
    @Override public boolean mouseScrolled(double x,double y,double horizontal,double vertical) {
        if (activeConfirm() != null || (nativeScreen && !contains(x, y))) return false;
        scrollTo(scroll-(int)Math.round(vertical*24)); return true;
    }
    @Override public boolean mouseDragged(Click event, double deltaX, double deltaY) {
        if (nativeScreen && event.button() == 2 && !contains(event.x(), event.y()) && client != null && client.player != null) {
            double sens = client.options.getMouseSensitivity().getValue() * 0.6 + 0.2;
            sens = sens * sens * sens * 8.0;
            client.player.changeLookDirection(deltaX * sens * 2.0, deltaY * sens * 2.0);
            return true;
        }
        return super.mouseDragged(event, deltaX, deltaY);
    }
    @Override public boolean keyPressed(KeyInput event) {
        if (nativeScreen) {
            if (localConfirm != null) {
                if (event.key() == InputUtil.GLFW_KEY_ESCAPE) localConfirm = null;
                return true;
            }
            if (SU2MCClient.isPanelKey(event)) {
                close();
                return true;
            }
        }
        boolean handled=super.keyPressed(event);
        if(getFocused() instanceof ClickableWidget widget && widget!=collapseButton) {
            if(widget.getY()<VIEW_TOP) scrollTo(scroll+widget.getY()-VIEW_TOP);
            else if(widget.getY()+widget.getHeight()>height-BOTTOM_SPACE)
                scrollTo(scroll+widget.getY()+widget.getHeight()-(height-BOTTOM_SPACE));
        }
        return handled;
    }
    @Override public boolean mouseClicked(Click event,boolean doubleClick) {
        PanelConfirm confirm = activeConfirm();
        if (confirm != null) return confirm.mouseClicked(event);
        if (nativeScreen && !contains(event.x(), event.y())) return false;
        if (event.y() < VIEW_TOP) return collapseButton != null && collapseButton.mouseClicked(event, doubleClick);
        if (event.y() >= height - BOTTOM_SPACE) return false;
        return super.mouseClicked(event,doubleClick);
    }
    @Override public void tick() {
        super.tick();
        if (nativeScreen && (client == null || client.player == null || client.world == null || !client.player.isInCreativeMode())) {
            forceCloseNative();
        }
    }
    @Override public void renderBackground(DrawContext g, int mx, int my, float delta) {
        // Keep the right 3/4 of the screen transparent when opened as a native Screen.
    }
    private void onServer(BiConsumer<MinecraftServer,UUID> action) {
        if (client == null || client.player == null) return;
        IntegratedServer server = client.getServer();
        if (server == null) return;
        UUID id = client.player.getUuid();
        server.execute(() -> action.accept(server, id));
    }
    private void text(DrawContext g,String text,int y,int lines,int color) {
        String remaining=text;
        for(int i=0;i<lines && !remaining.isEmpty();i++) {
            String part=textRenderer.trimToWidth(remaining,Math.max(1,panelWidth-12));
            if(part.isEmpty()) break;
            g.drawText(textRenderer,part,6,VIEW_TOP+y-scroll+i*12,color,false);
            remaining=remaining.substring(part.length());
        }
    }
    @Override public void render(DrawContext g,int mx,int my,float delta) {
        g.fill(0,0,panelWidth,height,0xED151D27);
        g.fill(panelWidth-1,0,panelWidth,height,0xFF2E856E);
        g.drawText(textRenderer,textRenderer.trimToWidth(title.getString(),Math.max(1,panelWidth-28)),6,10,0xFFFFFFFF,false);
        undoButton.active=SU2MC.BRIDGE.canUndo();
        String undoHint="仅撤销最近一次实际放置的方块；已变更或带容器的位置保留。";
        if(!SU2MC.BRIDGE.undoStatus().isEmpty()) undoHint+="\n"+SU2MC.BRIDGE.undoStatus();
        if(!undoHint.equals(lastUndoHint)) { explain(undoButton,undoHint); lastUndoHint=undoHint; }
        positionMode.setMessage(fit("拾取："+(SU2MC.BRIDGE.referenceAbove()?"上方一格":"方块本身")));
        boolean locked=SU2MC.BRIDGE.referenceLocked();
        boolean hasAnchor=SU2MC.BRIDGE.referenceAnchor()!=null;
        pickReference.active=!locked; applyReference.active=!locked; positionMode.active=!locked;
        clearReference.active=hasAnchor && !locked;
        referenceX.setEditable(!locked); referenceY.setEditable(!locked); referenceZ.setEditable(!locked);
        lockReference.setMessage(fit(locked?"解锁参考点":"锁定参考点"));
        syncReferenceFields();
        g.enableScissor(0,VIEW_TOP,panelWidth,Math.max(VIEW_TOP,height-BOTTOM_SPACE));
        super.render(g,mx,my,delta);
        String message = "";
        if (client != null) {
            String raw = client.getServer()==null?"仅支持本机单人世界": SU2MC.BRIDGE.status();
            message = raw != null ? raw : "";
        }
        text(g,message,0,2,SU2MC.BRIDGE.connected()?0xFF8DE2C5:0xFFFF8A8A);
        text(g,SU2MC.BRIDGE.anchorDescription(),30,2,0xFFFFFFFF);
        text(g,SU2MC.BRIDGE.counts(),54,1,0xFFB5BFCD);
        text(g,SU2MC.BRIDGE.reverseStatus(),318,2,0xFFB5BFCD);
        g.disableScissor();
        collapseButton.render(g,mx,my,delta);
        // HUD containers are not vanilla Screens; render hover help explicitly,
        // including disabled buttons, and ignore clipped/scrolled-out widgets.
        ClickableWidget hovered=null;
        for(var child:children()) if(child instanceof ClickableWidget widget && widget.visible
                && (widget==collapseButton || (my>=VIEW_TOP && my<height-BOTTOM_SPACE))
                && mx>=widget.getX() && mx<widget.getX()+widget.getWidth()
                && my>=widget.getY() && my<widget.getY()+widget.getHeight()) { hovered=widget; break; }
        if(hovered!=hoveredWidget) { hoveredWidget=hovered; hoverStarted=System.nanoTime(); }
        if(maxScroll()>0) {
            int track=Math.max(1,height-VIEW_TOP-BOTTOM_SPACE), thumb=Math.max(12,track*track/CONTENT_HEIGHT);
            int y=VIEW_TOP+(track-thumb)*scroll/maxScroll();
            g.fill(panelWidth-3,y,panelWidth-1,y+thumb,0xFF63B79E);
        }
        if(hovered!=null && hoverHelp.containsKey(hovered) && System.nanoTime()-hoverStarted>=400_000_000L
                && activeConfirm()==null)
            drawHudTooltip(g,hoverHelp.get(hovered),mx,my);
        PanelConfirm confirm = activeConfirm();
        if (confirm != null) confirm.render(g, panelWidth, height);
    }

    /**
     * HUD sidebars are not installed as {@code currentScreen}, so vanilla
     * {@code DrawContext.drawTooltip} may defer/skip rendering. Draw immediately
     */
    private void drawHudTooltip(DrawContext g,Text tip,int mouseX,int mouseY) {
        if(client==null || tip==null) return;
        java.util.List<Text> lines=new java.util.ArrayList<>();
        for(String part:tip.getString().split("\n",-1)) lines.add(Text.literal(part));
        if(lines.isEmpty()) return;
        int padding=4, lineGap=2, maxW=0;
        for(Text line:lines) maxW=Math.max(maxW,textRenderer.getWidth(line));
        int lineH=textRenderer.fontHeight;
        int boxW=maxW+padding*2;
        int boxH=padding*2+lines.size()*lineH+Math.max(0,lines.size()-1)*lineGap;
        int x=mouseX+12, y=mouseY-12;
        int sw=width, sh=height;
        if(x+boxW>sw) x=Math.max(0,mouseX-boxW-8);
        if(y+boxH>sh) y=Math.max(0,sh-boxH-2);
        if(y<0) y=mouseY+12;
        g.fill(x,y,x+boxW,y+boxH,0xF0100010);
        g.fill(x,y,x+boxW,y+1,0x505000FF);
        g.fill(x,y+boxH-1,x+boxW,y+boxH,0x505000FF);
        g.fill(x,y,x+1,y+boxH,0x505000FF);
        g.fill(x+boxW-1,y,x+boxW,y+boxH,0x505000FF);
        int ty=y+padding;
        for(Text line:lines) {
            g.drawTextWithShadow(textRenderer,line,x+padding,ty,0xFFFFFFFF);
            ty+=lineH+lineGap;
        }
    }

    private void syncReferenceFields() {
        var anchor=SU2MC.BRIDGE.referenceAnchor();
        if(anchor==null) {
            if(displayedAnchor!=null && !referenceX.isFocused() && !referenceY.isFocused() && !referenceZ.isFocused()) {
                referenceX.setText(""); referenceY.setText(""); referenceZ.setText(""); displayedAnchor=null;
            }
            return;
        }
        if(displayedAnchor!=null && displayedAnchor.equals(anchor)) return;
        if(referenceX.isFocused() || referenceY.isFocused() || referenceZ.isFocused()) return;
        referenceX.setText(Integer.toString(anchor.getX()));
        referenceY.setText(Integer.toString(anchor.getY()));
        referenceZ.setText(Integer.toString(anchor.getZ()));
        displayedAnchor=anchor;
    }

    @Override public void close() { SU2MCClient.requestClosePanel(true); }
    @Override public boolean shouldPause() { return false; }
}
