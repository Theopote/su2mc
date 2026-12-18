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
    private static final int VIEW_TOP = 26, BOTTOM_SPACE = 6, CONTENT_HEIGHT = 346;
    private static final int CARD1_Y = 4, CARD1_H = 104;
    private static final int CARD2_Y = 114, CARD2_H = 106;
    private static final int CARD3_Y = 226, CARD3_H = 88;

    private final boolean nativeScreen;
    private int panelWidth, scroll;
    private ButtonWidget modeButton, collapseButton;
    private ButtonWidget reconnectButton, pauseButton;
    private ButtonWidget pickReference, positionMode, applyReference, lockReference, clearReference;
    private ButtonWidget exportButton, undoButton, closeButton;
    private TextFieldWidget referenceX, referenceY, referenceZ;
    private net.minecraft.util.math.BlockPos displayedAnchor;
    private int exportRadius = 8;
    private String lastUndoHint;
    private PanelConfirm localConfirm;
    private final java.util.Map<ClickableWidget, Text> hoverHelp = new java.util.IdentityHashMap<>();
    private ClickableWidget hoveredWidget;
    private long hoverStarted;

    public SyncScreen() { this(false); }
    public SyncScreen(boolean nativeScreen) {
        super(Text.literal(nativeScreen ? "SU2MC · 兼容窗口" : "SU2MC · 模型同步"));
        this.nativeScreen = nativeScreen;
    }

    public boolean isNativeScreen() { return nativeScreen; }
    public boolean contains(double x, double y) { return x >= 0 && x < panelWidth && y >= 0 && y < height; }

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

    private boolean isHeaderWidget(ClickableWidget widget) {
        return widget == collapseButton || widget == modeButton;
    }

    @Override protected void init() {
        lastUndoHint = null; hoveredWidget = null; hoverHelp.clear();
        // Adaptive width: wide enough for 3 coordinate boxes & 2-col buttons, never hogs ultrawide.
        int maxAllowed = Math.max(120, width - 24);
        panelWidth = Math.min(maxAllowed, Math.max(168, Math.min(224, width / 4)));
        scroll = Math.min(scroll, maxScroll());

        // Header buttons (fixed, not scrolled).
        if (nativeScreen) {
            modeButton = addDrawableChild(ButtonWidget.builder(Text.literal("浮"), b -> SU2MCClient.openHudPanel())
                    .dimensions(Math.max(0, panelWidth - 40), 4, 18, 18).build());
            explain(modeButton, "切回悬浮侧边栏（支持面板外 WASD 移动与中键转视角）");
            collapseButton = addDrawableChild(ButtonWidget.builder(Text.literal("×"), b -> close())
                    .dimensions(Math.max(0, panelWidth - 20), 4, 18, 18).build());
            explain(collapseButton, "关闭兼容窗口（K / Esc）");
        } else {
            modeButton = addDrawableChild(ButtonWidget.builder(Text.literal("窗"), b -> SU2MCClient.openNativePanel())
                    .dimensions(Math.max(0, panelWidth - 40), 4, 18, 18).build());
            explain(modeButton, "切换到兼容窗口（Shift+K / /su2mc ui，防 ImGui 抢输入）");
            collapseButton = addDrawableChild(ButtonWidget.builder(Text.literal("<"), b -> SyncPanelOverlay.collapse())
                    .dimensions(Math.max(0, panelWidth - 20), 4, 18, 18).build());
            explain(collapseButton, "收起到左侧边缘；点击左侧窄条展开");
        }

        int ix = 11;
        int iw = Math.max(1, panelWidth - 22);
        int gap = 4;
        int halfW = Math.max(1, (iw - gap) / 2);
        int rightW = Math.max(1, iw - halfW - gap);

        // Section 1: Connection & Status controls.
        reconnectButton = addDrawableChild(ButtonWidget.builder(fit("重新连接", halfW), b -> {
            onServer(SU2MC.BRIDGE::connect);
            SU2MCClient.flashBridgeStatusSoon();
        }).dimensions(ix, VIEW_TOP + CARD1_Y + 79 - scroll, halfW, 20).build());
        explain(reconnectButton, "重新连接本地 SU2MC 核心服务。");

        pauseButton = addDrawableChild(ButtonWidget.builder(fit("暂停生成", rightW), b -> {
            onServer((s, p) -> SU2MC.BRIDGE.togglePause());
            SU2MCClient.flashBridgeStatusSoon();
        }).dimensions(ix + halfW + gap, VIEW_TOP + CARD1_Y + 79 - scroll, rightW, 20).build());
        explain(pauseButton, "暂停或继续方块生成；撤销后默认保持暂停。");

        // Section 2: Reference anchor controls.
        pickReference = addDrawableChild(ButtonWidget.builder(fit("工具拾取", halfW), b -> SU2MCClient.beginPick())
                .dimensions(ix, VIEW_TOP + CARD2_Y + 31 - scroll, halfW, 20).build());
        explain(pickReference, "返回游戏，手持同步工具右键方块设点；该点对应 SketchUp 原点。");

        positionMode = addDrawableChild(ButtonWidget.builder(fit("方块本身", rightW), b -> onServer((s, p) -> SU2MC.BRIDGE.toggleReferenceAbove()))
                .dimensions(ix + halfW + gap, VIEW_TOP + CARD2_Y + 31 - scroll, rightW, 20).build());
        explain(positionMode, "切换右键设点坐标：点击方块本身，或方块上方一格。");

        int fieldGap = 3;
        int fieldW = Math.max(1, (iw - fieldGap * 2) / 3);
        int field3W = Math.max(1, iw - (fieldW + fieldGap) * 2);
        int fieldY = VIEW_TOP + CARD2_Y + 55 - scroll;
        referenceX = addDrawableChild(new TextFieldWidget(textRenderer, ix, fieldY, fieldW, 20, Text.literal("X")));
        referenceY = addDrawableChild(new TextFieldWidget(textRenderer, ix + fieldW + fieldGap, fieldY, fieldW, 20, Text.literal("Y")));
        referenceZ = addDrawableChild(new TextFieldWidget(textRenderer, ix + (fieldW + fieldGap) * 2, fieldY, field3W, 20, Text.literal("Z")));
        for (var field : new TextFieldWidget[]{referenceX, referenceY, referenceZ}) {
            field.setMaxLength(12);
            field.setTextPredicate(text -> text.matches("-?\\d*"));
            field.setPlaceholder(Text.literal(field == referenceX ? "X" : field == referenceY ? "Y" : "Z"));
            explain(field, "输入 Minecraft 方块整数坐标；点击「应用」后生效。");
        }

        int thirdGap = 3;
        int thirdW = Math.max(1, (iw - thirdGap * 2) / 3);
        int third3W = Math.max(1, iw - (thirdW + thirdGap) * 2);
        int refBtnY = VIEW_TOP + CARD2_Y + 79 - scroll;
        applyReference = addDrawableChild(ButtonWidget.builder(fit("应用", thirdW), b -> {
            onServer((s, p) -> SU2MC.BRIDGE.setReferenceCoordinates(s, p, referenceX.getText(), referenceY.getText(), referenceZ.getText()));
            SU2MCClient.flashBridgeStatusSoon();
        }).dimensions(ix, refBtnY, thirdW, 20).build());
        explain(applyReference, "将 X/Y/Z 输入框坐标设为 SketchUp 原点；锁定后需先解锁。");

        lockReference = addDrawableChild(ButtonWidget.builder(fit("锁定", thirdW), b -> {
            onServer(SU2MC.BRIDGE::toggleReferenceLock);
            SU2MCClient.flashBridgeStatusSoon();
        }).dimensions(ix + thirdW + thirdGap, refBtnY, thirdW, 20).build());
        explain(lockReference, "锁定后，工具拾取和手动输入都不能修改参考点；标记仍保持显示。");

        clearReference = addDrawableChild(ButtonWidget.builder(fit("清除", third3W), b -> SU2MCClient.requestClearReference())
                .dimensions(ix + (thirdW + thirdGap) * 2, refBtnY, third3W, 20).build());
        explain(clearReference, "清除当前参考点坐标（需确认）；锁定时需先解锁。");

        // Section 3: Reverse export & undo.
        addDrawableChild(new SliderWidget(ix, VIEW_TOP + CARD3_Y + 18 - scroll, iw, 20, Text.empty(), (exportRadius - 1) / 63.0) {
            { updateMessage(); explain(this, "导出半径 1–64 格，以参考点为中心，区域边长 = 2 × 半径 + 1。"); }
            @Override protected void updateMessage() { setMessage(fit("导出半径：" + (1 + (int) Math.round(value * 63)) + " 格", iw)); }
            @Override protected void applyValue() { exportRadius = 1 + (int) Math.round(value * 63); }
        });

        exportButton = addDrawableChild(ButtonWidget.builder(fit("导入到 SU", halfW), b -> {
            int radius = exportRadius;
            onServer((s, p) -> SU2MC.BRIDGE.exportArea(s, p, radius));
        }).dimensions(ix, VIEW_TOP + CARD3_Y + 42 - scroll, halfW, 20).build());
        explain(exportButton, "导出参考点周围区域，SketchUp 自动接收为独立组。");

        undoButton = addDrawableChild(ButtonWidget.builder(fit("撤销导入", rightW), b -> onServer(SU2MC.BRIDGE::undoImport))
                .dimensions(ix + halfW + gap, VIEW_TOP + CARD3_Y + 42 - scroll, rightW, 20).build());
        explain(undoButton, "仅撤销最近一次实际放置的方块；已变更或带容器的位置保留。");

        // Footer close button.
        closeButton = addDrawableChild(ButtonWidget.builder(fit("关闭面板", Math.max(1, panelWidth - 12)), b -> close())
                .dimensions(6, VIEW_TOP + 320 - scroll, Math.max(1, panelWidth - 12), 20).build());
        explain(closeButton, nativeScreen
                ? "K / Esc 关闭；兼容窗口模式不与其他模组抢输入。"
                : "K / Esc 关闭；面板外可 WASD 移动与中键转视角。若被 ImGui 抢输入，按 Shift+K 或 /su2mc ui。");

        displayedAnchor = null;
        syncReferenceFields();
    }

    private Text fit(String text, int buttonWidth) {
        return Text.literal(textRenderer.trimToWidth(text, Math.max(1, buttonWidth - 8)));
    }

    private <T extends ClickableWidget> T explain(T widget, String text) {
        Text message = Text.literal(text);
        hoverHelp.put(widget, message);
        if (!nativeScreen) {
            widget.setTooltip(Tooltip.of(message));
            widget.setTooltipDelay(java.time.Duration.ofMillis(400));
        }
        return widget;
    }

    private int maxScroll() { return Math.max(0, CONTENT_HEIGHT - Math.max(1, height - VIEW_TOP - BOTTOM_SPACE)); }

    private void scrollTo(int value) {
        int previous = scroll;
        scroll = Math.max(0, Math.min(maxScroll(), value));
        for (var child : children()) {
            if (child instanceof ClickableWidget widget && !isHeaderWidget(widget)) {
                widget.setY(widget.getY() + previous - scroll);
            }
        }
    }

    @Override public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (activeConfirm() != null || (nativeScreen && !contains(x, y))) return false;
        scrollTo(scroll - (int) Math.round(vertical * 24));
        return true;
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
        boolean handled = super.keyPressed(event);
        if (getFocused() instanceof ClickableWidget widget && !isHeaderWidget(widget)) {
            if (widget.getY() < VIEW_TOP) scrollTo(scroll + widget.getY() - VIEW_TOP);
            else if (widget.getY() + widget.getHeight() > height - BOTTOM_SPACE)
                scrollTo(scroll + widget.getY() + widget.getHeight() - (height - BOTTOM_SPACE));
        }
        return handled;
    }

    @Override public boolean mouseClicked(Click event, boolean doubleClick) {
        PanelConfirm confirm = activeConfirm();
        if (confirm != null) return confirm.mouseClicked(event);
        if (nativeScreen && !contains(event.x(), event.y())) return false;
        if (event.y() < VIEW_TOP) {
            if (collapseButton != null && collapseButton.mouseClicked(event, doubleClick)) return true;
            if (modeButton != null && modeButton.mouseClicked(event, doubleClick)) return true;
            return false;
        }
        if (event.y() >= height - BOTTOM_SPACE) return false;
        return super.mouseClicked(event, doubleClick);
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

    private void onServer(BiConsumer<MinecraftServer, UUID> action) {
        if (client == null || client.player == null) return;
        IntegratedServer server = client.getServer();
        if (server == null) return;
        UUID id = client.player.getUuid();
        server.execute(() -> action.accept(server, id));
    }

    private void drawCard(DrawContext g, int y, int h, String sectionTitle) {
        int top = VIEW_TOP + y - scroll;
        int left = 6;
        int right = panelWidth - 6;
        g.fill(left, top, right, top + h, 0x991C2736);
        g.fill(left, top, right, top + 1, 0xFF283A4E);
        g.fill(left, top + h - 1, right, top + h, 0xFF283A4E);
        g.fill(left, top, left + 1, top + h, 0xFF283A4E);
        g.fill(right - 1, top, right, top + h, 0xFF283A4E);
        g.drawText(textRenderer, textRenderer.trimToWidth(sectionTitle, Math.max(1, right - left - 10)),
                left + 5, top + 5, 0xFF7FD1B9, false);
    }

    private void drawWrapped(DrawContext g, String text, int x, int y, int maxW, int maxLines, int lineH, int color) {
        String remaining = text == null ? "" : text;
        for (int i = 0; i < maxLines && !remaining.isEmpty(); i++) {
            String part = textRenderer.trimToWidth(remaining, Math.max(1, maxW));
            if (part.isEmpty()) break;
            boolean last = (i == maxLines - 1) && part.length() < remaining.length();
            String line = last && part.length() > 1 ? part.substring(0, part.length() - 1) + "…" : part;
            g.drawText(textRenderer, line, x, y + i * lineH, color, false);
            remaining = remaining.substring(part.length());
        }
    }

    @Override public void render(DrawContext g, int mx, int my, float delta) {
        // Sidebar backdrop + accent border.
        g.fill(0, 0, panelWidth, height, 0xED131B24);
        g.fill(panelWidth - 1, 0, panelWidth, height, 0xFF2E856E);

        // Header bar.
        g.fill(0, 0, panelWidth - 1, VIEW_TOP, 0xF20F161E);
        g.fill(0, VIEW_TOP - 1, panelWidth - 1, VIEW_TOP, 0xFF233242);
        boolean connected = SU2MC.BRIDGE.connected();
        boolean paused = SU2MC.BRIDGE.isPaused();
        int dotColor = !connected ? 0xFFFF6B6B : (paused ? 0xFFF5B74F : 0xFF39D98A);
        g.fill(7, 10, 13, 16, dotColor);
        g.drawText(textRenderer, textRenderer.trimToWidth(title.getString(), Math.max(1, panelWidth - 60)), 17, 9, 0xFFFFFFFF, false);

        // Dynamic widget labels & enabled states.
        int iw = Math.max(1, panelWidth - 22);
        int halfW = Math.max(1, (iw - 4) / 2);
        int rightW = Math.max(1, iw - halfW - 4);
        int thirdW = Math.max(1, (iw - 6) / 3);

        pauseButton.setMessage(fit(paused ? "▶ 继续生成" : "暂停生成", rightW));
        undoButton.active = SU2MC.BRIDGE.canUndo();
        String undoHint = "仅撤销最近一次实际放置的方块；已变更或带容器的位置保留。";
        if (!SU2MC.BRIDGE.undoStatus().isEmpty()) undoHint += "\n" + SU2MC.BRIDGE.undoStatus();
        if (!undoHint.equals(lastUndoHint)) { explain(undoButton, undoHint); lastUndoHint = undoHint; }

        positionMode.setMessage(fit(SU2MC.BRIDGE.referenceAbove() ? "上方一格" : "方块本身", rightW));
        boolean locked = SU2MC.BRIDGE.referenceLocked();
        boolean hasAnchor = SU2MC.BRIDGE.referenceAnchor() != null;
        pickReference.active = !locked;
        applyReference.active = !locked;
        positionMode.active = !locked;
        clearReference.active = hasAnchor && !locked;
        referenceX.setEditable(!locked);
        referenceY.setEditable(!locked);
        referenceZ.setEditable(!locked);
        lockReference.setMessage(fit(locked ? "解锁" : "锁定", thirdW));
        syncReferenceFields();

        // Scrollable body.
        g.enableScissor(0, VIEW_TOP, panelWidth, Math.max(VIEW_TOP, height - BOTTOM_SPACE));

        drawCard(g, CARD1_Y, CARD1_H, "连接与状态");
        drawCard(g, CARD2_Y, CARD2_H, "模型参考点");
        drawCard(g, CARD3_Y, CARD3_H, "反向导入与撤销");

        int ix = 11;
        String message = "";
        if (client != null) {
            String raw = client.getServer() == null ? "仅支持本机单人世界" : SU2MC.BRIDGE.status();
            message = raw != null ? raw : "";
        }
        int statusColor = !connected ? 0xFFFF8A8A : (paused ? 0xFFF5C97B : 0xFF8DE2C5);
        drawWrapped(g, message, ix, VIEW_TOP + CARD1_Y + 18 - scroll, iw, 3, 10, statusColor);

        // 2x2 compact stats grid (never truncates pending / skipped / conflicts).
        int statY1 = VIEW_TOP + CARD1_Y + 52 - scroll;
        int statY2 = statY1 + 11;
        int col2X = ix + iw / 2 + 2;
        int colW = Math.max(1, iw / 2 - 2);
        int owned = SU2MC.BRIDGE.ownedCount();
        int pending = SU2MC.BRIDGE.pendingCount();
        int skipped = SU2MC.BRIDGE.skippedCount();
        int conflicts = SU2MC.BRIDGE.conflictCount();
        g.drawText(textRenderer, textRenderer.trimToWidth("已管理 " + owned, colW), ix, statY1, 0xFFD5E1EE, false);
        g.drawText(textRenderer, textRenderer.trimToWidth("待处理 " + pending, colW), col2X, statY1, pending > 0 ? 0xFF8DE2C5 : 0xFF9FB0C3, false);
        g.drawText(textRenderer, textRenderer.trimToWidth("跳过 " + skipped, colW), ix, statY2, 0xFF9FB0C3, false);
        g.drawText(textRenderer, textRenderer.trimToWidth("失败 " + conflicts, colW), col2X, statY2, conflicts > 0 ? 0xFFFF8A8A : 0xFF9FB0C3, false);

        // Compact anchor summary inside Card 2.
        var anchor = SU2MC.BRIDGE.referenceAnchor();
        String anchorSummary = anchor == null
                ? "尚未设置参考点"
                : "(" + anchor.getX() + ", " + anchor.getY() + ", " + anchor.getZ() + ")" + (locked ? " · 已锁定" : "");
        g.drawText(textRenderer, textRenderer.trimToWidth(anchorSummary, iw), ix, VIEW_TOP + CARD2_Y + 18 - scroll,
                anchor == null ? 0xFF9FB0C3 : 0xFFFFFFFF, false);

        // Reverse export status inside Card 3.
        drawWrapped(g, SU2MC.BRIDGE.reverseStatus(), ix, VIEW_TOP + CARD3_Y + 66 - scroll, iw, 2, 10, 0xFFB5BFCD);

        // Render scrollable widgets (skip header buttons inside scissor).
        for (var child : children()) {
            if (child instanceof ClickableWidget widget && !isHeaderWidget(widget)) {
                widget.render(g, mx, my, delta);
            }
        }
        g.disableScissor();

        // Render fixed header buttons on top.
        modeButton.render(g, mx, my, delta);
        collapseButton.render(g, mx, my, delta);

        // Scrollbar indicator when content overflows.
        if (maxScroll() > 0) {
            int track = Math.max(1, height - VIEW_TOP - BOTTOM_SPACE);
            int thumb = Math.max(12, track * track / CONTENT_HEIGHT);
            int y = VIEW_TOP + (track - thumb) * scroll / maxScroll();
            g.fill(panelWidth - 3, y, panelWidth - 1, y + thumb, 0xFF63B79E);
        }

        // Hover tooltip (also covers disabled buttons & full status text on hover).
        ClickableWidget hovered = null;
        for (var child : children()) {
            if (child instanceof ClickableWidget widget && widget.visible
                    && (isHeaderWidget(widget) || (my >= VIEW_TOP && my < height - BOTTOM_SPACE))
                    && mx >= widget.getX() && mx < widget.getX() + widget.getWidth()
                    && my >= widget.getY() && my < widget.getY() + widget.getHeight()) {
                hovered = widget;
                break;
            }
        }
        if (hovered != hoveredWidget) {
            hoveredWidget = hovered;
            hoverStarted = System.nanoTime();
        }
        if (hovered != null && hoverHelp.containsKey(hovered) && System.nanoTime() - hoverStarted >= 400_000_000L
                && activeConfirm() == null) {
            drawHudTooltip(g, hoverHelp.get(hovered), mx, my);
        }
        PanelConfirm confirm = activeConfirm();
        if (confirm != null) confirm.render(g, panelWidth, height);
    }

    /**
     * HUD sidebars are not installed as {@code currentScreen}, so vanilla
     * {@code DrawContext.drawTooltip} may defer/skip rendering. Draw immediately.
     */
    private void drawHudTooltip(DrawContext g, Text tip, int mouseX, int mouseY) {
        if (client == null || tip == null) return;
        int maxTipW = Math.max(120, Math.min(260, width - 16));
        java.util.List<Text> lines = new java.util.ArrayList<>();
        for (String raw : tip.getString().split("\n", -1)) {
            String rem = raw;
            if (rem.isEmpty()) { lines.add(Text.empty()); continue; }
            while (!rem.isEmpty()) {
                String part = textRenderer.trimToWidth(rem, maxTipW);
                if (part.isEmpty()) break;
                lines.add(Text.literal(part));
                rem = rem.substring(part.length());
            }
        }
        if (lines.isEmpty()) return;
        int padding = 4, lineGap = 2, maxW = 0;
        for (Text line : lines) maxW = Math.max(maxW, textRenderer.getWidth(line));
        int lineH = textRenderer.fontHeight;
        int boxW = maxW + padding * 2;
        int boxH = padding * 2 + lines.size() * lineH + Math.max(0, lines.size() - 1) * lineGap;
        int x = mouseX + 12, y = mouseY - 12;
        int sw = width, sh = height;
        if (x + boxW > sw) x = Math.max(0, mouseX - boxW - 8);
        if (y + boxH > sh) y = Math.max(0, sh - boxH - 2);
        if (y < 0) y = mouseY + 12;
        g.fill(x, y, x + boxW, y + boxH, 0xF0101820);
        g.fill(x, y, x + boxW, y + 1, 0xFF2E856E);
        g.fill(x, y + boxH - 1, x + boxW, y + boxH, 0xFF2E856E);
        g.fill(x, y, x + 1, y + boxH, 0xFF2E856E);
        g.fill(x + boxW - 1, y, x + boxW, y + boxH, 0xFF2E856E);
        int ty = y + padding;
        for (Text line : lines) {
            g.drawTextWithShadow(textRenderer, line, x + padding, ty, 0xFFFFFFFF);
            ty += lineH + lineGap;
        }
    }

    private void syncReferenceFields() {
        var anchor = SU2MC.BRIDGE.referenceAnchor();
        if (anchor == null) {
            if (displayedAnchor != null && !referenceX.isFocused() && !referenceY.isFocused() && !referenceZ.isFocused()) {
                referenceX.setText(""); referenceY.setText(""); referenceZ.setText(""); displayedAnchor = null;
            }
            return;
        }
        if (displayedAnchor != null && displayedAnchor.equals(anchor)) return;
        if (referenceX.isFocused() || referenceY.isFocused() || referenceZ.isFocused()) return;
        referenceX.setText(Integer.toString(anchor.getX()));
        referenceY.setText(Integer.toString(anchor.getY()));
        referenceZ.setText(Integer.toString(anchor.getZ()));
        displayedAnchor = anchor;
    }

    @Override public void close() { SU2MCClient.requestClosePanel(true); }
    @Override public boolean shouldPause() { return false; }
}
