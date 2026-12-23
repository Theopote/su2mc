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
import net.minecraft.client.resource.language.I18n;
import net.minecraft.client.util.InputUtil;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.text.Text;
import java.util.function.BiConsumer;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;

/**
 * Compact left-docked sync sidebar. Runs either inside {@link SyncPanelOverlay} (HUD mode,
 * keeping WASD + middle-drag look outside the panel) or as a native Minecraft
 * {@link Screen} ({@code nativeScreen = true}, Shift+K / {@code /su2mc ui}) to
 * bypass ImGui / raw-GLFW input hijacking from other mods.
 */
public final class SyncScreen extends Screen {
    private static final int VIEW_TOP = 21, BOTTOM_SPACE = 4, CONTENT_HEIGHT = 269;
    private static final int BTN_H = 16;
    private static final int CARD1_Y = 3, CARD1_H = 80;
    private static final int CARD2_Y = 86, CARD2_H = 84;
    private static final int CARD3_Y = 173, CARD3_H = 93;

    private final boolean nativeScreen;
    private int panelWidth, scroll;
    private ButtonWidget modeButton, collapseButton;
    private ButtonWidget reconnectButton, pauseButton;
    private ButtonWidget pickReference, positionMode, markerButton, applyReference, lockReference, clearReference;
    private ButtonWidget previewButton, exportButton, undoButton;
    private BelowSlider belowSlider;
    private TextFieldWidget referenceX, referenceY, referenceZ;
    private net.minecraft.util.math.BlockPos displayedAnchor;
    private String lastUndoHint;
    private PanelConfirm localConfirm;
    private final java.util.Map<ClickableWidget, Text> hoverHelp = new java.util.IdentityHashMap<>();
    private ClickableWidget hoveredWidget;
    private long hoverStarted;
    private long lastReconnectClickMs;

    public SyncScreen() { this(false); }
    public SyncScreen(boolean nativeScreen) {
        super(Text.translatable(nativeScreen ? "screen.su2mc.title.compat" : "screen.su2mc.title"));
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

    private static String tr(String key, Object... args) {
        return I18n.translate(key, args);
    }

    private static String formatCount(int n) {
        if (n >= 1_000_000) return String.format(java.util.Locale.ROOT, "%.2fM", n / 1_000_000.0);
        if (n >= 100_000) return String.format(java.util.Locale.ROOT, "%.1fK", n / 1_000.0);
        return Integer.toString(n);
    }

    @Override protected void init() {
        lastUndoHint = null; hoveredWidget = null; hoverHelp.clear();
        int maxAllowed = Math.max(116, width - 20);
        panelWidth = Math.min(maxAllowed, Math.max(146, Math.min(188, width / 4)));
        scroll = Math.min(scroll, maxScroll());

        // Fixed header controls (Esc / K closes panel, so no redundant close button).
        if (nativeScreen) {
            collapseButton = null;
            modeButton = addDrawableChild(ButtonWidget.builder(Text.translatable("screen.su2mc.mode.hud"), b -> SU2MCClient.openHudPanel())
                    .dimensions(Math.max(0, panelWidth - 18), 3, 15, 15).build());
            explain(modeButton, tr("screen.su2mc.mode.hud.tip"));
        } else {
            modeButton = addDrawableChild(ButtonWidget.builder(Text.translatable("screen.su2mc.mode.window"), b -> SU2MCClient.openNativePanel())
                    .dimensions(Math.max(0, panelWidth - 35), 3, 15, 15).build());
            explain(modeButton, tr("screen.su2mc.mode.window.tip"));
            collapseButton = addDrawableChild(ButtonWidget.builder(Text.literal("<"), b -> SyncPanelOverlay.collapse())
                    .dimensions(Math.max(0, panelWidth - 18), 3, 15, 15).build());
            explain(collapseButton, tr("screen.su2mc.collapse.tip"));
        }

        int ix = 8;
        int iw = Math.max(1, panelWidth - 16);
        int gap = 2;
        int halfW = Math.max(1, (iw - gap) / 2);
        int rightW = Math.max(1, iw - halfW - gap);

        // Section 1: Connection & Status controls.
        reconnectButton = addDrawableChild(ButtonWidget.builder(fit(tr("screen.su2mc.btn.reconnect"), halfW), b -> {
            long now = System.currentTimeMillis();
            if (now - lastReconnectClickMs < 1500L) return;
            lastReconnectClickMs = now;
            SU2MC.LOGGER.info("SU2MC UI reconnect clicked (nativeScreen={}, hasClient={}, hasPlayer={}, hasIntegratedServer={})",
                    nativeScreen, client != null, client != null && client.player != null,
                    client != null && client.getServer() != null);
            onServer(SU2MC.BRIDGE::connect);
            SU2MCClient.flashBridgeStatusSoon();
        }).dimensions(ix, VIEW_TOP + CARD1_Y + 60 - scroll, halfW, BTN_H).build());
        explain(reconnectButton, tr("screen.su2mc.btn.reconnect.tip"));

        pauseButton = addDrawableChild(ButtonWidget.builder(fit(tr("screen.su2mc.btn.pause"), rightW), b -> {
            onServer((s, p) -> SU2MC.BRIDGE.togglePause());
            SU2MCClient.flashBridgeStatusSoon();
        }).dimensions(ix + halfW + gap, VIEW_TOP + CARD1_Y + 60 - scroll, rightW, BTN_H).build());
        explain(pauseButton, tr("screen.su2mc.btn.pause.tip"));

        // Section 2: Reference anchor controls.
        int fieldW = Math.max(1, (iw - gap * 2) / 3);
        int field3W = Math.max(1, iw - (fieldW + gap) * 2);
        int refTopY = VIEW_TOP + CARD2_Y + 25 - scroll;
        pickReference = addDrawableChild(ButtonWidget.builder(fit(tr("screen.su2mc.btn.pick"), fieldW), b -> SU2MCClient.beginPick())
                .dimensions(ix, refTopY, fieldW, BTN_H).build());
        explain(pickReference, tr("screen.su2mc.btn.pick.tip"));

        positionMode = addDrawableChild(ButtonWidget.builder(fit(tr("screen.su2mc.btn.pos_block"), fieldW), b -> onServer((s, p) -> SU2MC.BRIDGE.toggleReferenceAbove()))
                .dimensions(ix + fieldW + gap, refTopY, fieldW, BTN_H).build());
        explain(positionMode, tr("screen.su2mc.btn.pos.tip"));

        markerButton = addDrawableChild(ButtonWidget.builder(fit(tr("screen.su2mc.btn.marker_on"), field3W), b -> SU2MCClient.toggleAnchorMarkerVisible())
                .dimensions(ix + (fieldW + gap) * 2, refTopY, field3W, BTN_H).build());
        explain(markerButton, tr("screen.su2mc.btn.marker.tip"));

        int fieldY = VIEW_TOP + CARD2_Y + 44 - scroll;
        referenceX = addDrawableChild(new TextFieldWidget(textRenderer, ix, fieldY, fieldW, BTN_H, Text.literal("X")));
        referenceY = addDrawableChild(new TextFieldWidget(textRenderer, ix + fieldW + gap, fieldY, fieldW, BTN_H, Text.literal("Y")));
        referenceZ = addDrawableChild(new TextFieldWidget(textRenderer, ix + (fieldW + gap) * 2, fieldY, field3W, BTN_H, Text.literal("Z")));
        String coordTip = tr("screen.su2mc.field.coord.tip");
        for (var field : new TextFieldWidget[]{referenceX, referenceY, referenceZ}) {
            field.setMaxLength(12);
            field.setTextPredicate(text -> text.matches("-?\\d*"));
            field.setPlaceholder(Text.literal(field == referenceX ? "X" : field == referenceY ? "Y" : "Z"));
            explain(field, coordTip);
        }

        int refBtnY = VIEW_TOP + CARD2_Y + 63 - scroll;
        applyReference = addDrawableChild(ButtonWidget.builder(fit(tr("screen.su2mc.btn.apply"), fieldW), b -> {
            onServer((s, p) -> SU2MC.BRIDGE.setReferenceCoordinates(s, p, referenceX.getText(), referenceY.getText(), referenceZ.getText()));
            SU2MCClient.flashBridgeStatusSoon();
        }).dimensions(ix, refBtnY, fieldW, BTN_H).build());
        explain(applyReference, tr("screen.su2mc.btn.apply.tip"));

        lockReference = addDrawableChild(ButtonWidget.builder(fit(tr("screen.su2mc.btn.lock"), fieldW), b -> {
            onServer(SU2MC.BRIDGE::toggleReferenceLock);
            SU2MCClient.flashBridgeStatusSoon();
        }).dimensions(ix + fieldW + gap, refBtnY, fieldW, BTN_H).build());
        explain(lockReference, tr("screen.su2mc.btn.lock.tip"));

        clearReference = addDrawableChild(ButtonWidget.builder(fit(tr("screen.su2mc.btn.clear"), field3W), b -> SU2MCClient.requestClearReference())
                .dimensions(ix + (fieldW + gap) * 2, refBtnY, field3W, BTN_H).build());
        explain(clearReference, tr("screen.su2mc.btn.clear.tip"));

        // Section 3: Reverse export & undo.
        addDrawableChild(new SliderWidget(ix, VIEW_TOP + CARD3_Y + 14 - scroll, iw, BTN_H, Text.empty(), (SU2MCClient.exportRadius() - 1) / 63.0) {
            { updateMessage(); explain(this, tr("screen.su2mc.slider.radius.tip")); }
            @Override protected void updateMessage() {
                setMessage(fit(tr("screen.su2mc.slider.radius", 1 + (int) Math.round(value * 63)), iw));
            }
            @Override protected void applyValue() {
                SU2MCClient.setExportRadius(1 + (int) Math.round(value * 63));
                if (belowSlider != null) belowSlider.syncFromState();
            }
        });

        belowSlider = addDrawableChild(new BelowSlider(ix, VIEW_TOP + CARD3_Y + 33 - scroll, iw, BTN_H));
        explain(belowSlider, tr("screen.su2mc.slider.below.tip"));

        int revBtnY = VIEW_TOP + CARD3_Y + 52 - scroll;
        previewButton = addDrawableChild(ButtonWidget.builder(fit(tr("screen.su2mc.btn.preview_off"), fieldW), b -> SU2MCClient.toggleExportPreview())
                .dimensions(ix, revBtnY, fieldW, BTN_H).build());
        explain(previewButton, tr("screen.su2mc.btn.preview.tip"));

        exportButton = addDrawableChild(ButtonWidget.builder(fit(tr("screen.su2mc.btn.export"), fieldW), b -> {
            int radius = SU2MCClient.exportRadius();
            int below = SU2MCClient.exportBelow();
            onServer((s, p) -> SU2MC.BRIDGE.exportArea(s, p, radius, below));
        }).dimensions(ix + fieldW + gap, revBtnY, fieldW, BTN_H).build());
        explain(exportButton, tr("screen.su2mc.btn.export.tip"));

        undoButton = addDrawableChild(ButtonWidget.builder(fit(tr("screen.su2mc.btn.undo"), field3W), b -> onServer(SU2MC.BRIDGE::undoImport))
                .dimensions(ix + (fieldW + gap) * 2, revBtnY, field3W, BTN_H).build());
        explain(undoButton, tr("screen.su2mc.btn.undo.tip"));

        displayedAnchor = null;
        syncReferenceFields();
    }

    private Text fit(String text, int buttonWidth) {
        return Text.literal(textRenderer.trimToWidth(text, Math.max(1, buttonWidth - 4)));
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
        scrollTo(scroll - (int) Math.round(vertical * 20));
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
        // Keep the right area transparent when opened as a native Screen.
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
        int left = 4;
        int right = panelWidth - 4;
        g.fill(left, top, right, top + h, 0x991C2736);
        g.fill(left, top, right, top + 1, 0xFF283A4E);
        g.fill(left, top + h - 1, right, top + h, 0xFF283A4E);
        g.fill(left, top, left + 1, top + h, 0xFF283A4E);
        g.fill(right - 1, top, right, top + h, 0xFF283A4E);
        g.drawText(textRenderer, textRenderer.trimToWidth(sectionTitle, Math.max(1, right - left - 8)),
                left + 4, top + 3, 0xFF7FD1B9, false);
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
        // Sidebar backdrop + accent edge.
        g.fill(0, 0, panelWidth, height, 0xED131B24);
        g.fill(panelWidth - 1, 0, panelWidth, height, 0xFF2E856E);

        // Compact header bar.
        g.fill(0, 0, panelWidth - 1, VIEW_TOP, 0xF20F161E);
        g.fill(0, VIEW_TOP - 1, panelWidth - 1, VIEW_TOP, 0xFF233242);
        boolean connected = SU2MC.BRIDGE.connected();
        boolean paused = SU2MC.BRIDGE.isPaused();
        int dotColor = !connected ? 0xFFFF6B6B : (paused ? 0xFFF5B74F : 0xFF39D98A);
        g.fill(5, 8, 10, 13, dotColor);
        int headerRightReserve = nativeScreen ? 22 : 39;
        g.drawText(textRenderer, textRenderer.trimToWidth(title.getString(), Math.max(1, panelWidth - 14 - headerRightReserve)),
                13, 6, 0xFFFFFFFF, false);

        // Dynamic widget labels & enabled states.
        int iw = Math.max(1, panelWidth - 16);
        int gap = 2;
        int halfW = Math.max(1, (iw - gap) / 2);
        int rightW = Math.max(1, iw - halfW - gap);
        int thirdW = Math.max(1, (iw - gap * 2) / 3);

        pauseButton.setMessage(fit(tr(paused ? "screen.su2mc.btn.resume" : "screen.su2mc.btn.pause"), rightW));
        previewButton.setMessage(fit(tr(SU2MCClient.isExportPreviewEnabled() ? "screen.su2mc.btn.preview_on" : "screen.su2mc.btn.preview_off"), thirdW));
        undoButton.active = SU2MC.BRIDGE.canUndo();
        String undoHint = tr("screen.su2mc.btn.undo.tip");
        if (!SU2MC.BRIDGE.undoStatus().isEmpty()) undoHint += "\n" + SU2MC.BRIDGE.undoStatus();
        if (!undoHint.equals(lastUndoHint)) { explain(undoButton, undoHint); lastUndoHint = undoHint; }

        positionMode.setMessage(fit(tr(SU2MC.BRIDGE.referenceAbove() ? "screen.su2mc.btn.pos_above" : "screen.su2mc.btn.pos_block"), thirdW));
        markerButton.setMessage(fit(tr(SU2MCClient.isAnchorMarkerVisible() ? "screen.su2mc.btn.marker_on" : "screen.su2mc.btn.marker_off"), thirdW));
        boolean locked = SU2MC.BRIDGE.referenceLocked();
        boolean hasAnchor = SU2MC.BRIDGE.referenceAnchor() != null;
        pickReference.active = !locked;
        applyReference.active = !locked;
        positionMode.active = !locked;
        clearReference.active = hasAnchor && !locked;
        referenceX.setEditable(!locked);
        referenceY.setEditable(!locked);
        referenceZ.setEditable(!locked);
        lockReference.setMessage(fit(tr(locked ? "screen.su2mc.btn.unlock" : "screen.su2mc.btn.lock"), thirdW));
        syncReferenceFields();

        // Scrollable body.
        g.enableScissor(0, VIEW_TOP, panelWidth, Math.max(VIEW_TOP, height - BOTTOM_SPACE));

        drawCard(g, CARD1_Y, CARD1_H, tr("screen.su2mc.section.status"));
        drawCard(g, CARD2_Y, CARD2_H, tr("screen.su2mc.section.reference"));
        drawCard(g, CARD3_Y, CARD3_H, tr("screen.su2mc.section.reverse"));

        int ix = 8;
        String message = "";
        if (client != null) {
            String raw = client.getServer() == null ? tr("screen.su2mc.singleplayer_only") : SU2MC.BRIDGE.status();
            message = raw != null ? raw : "";
        }
        int statusColor = !connected ? 0xFFFF8A8A : (paused ? 0xFFF5C97B : 0xFF8DE2C5);
        drawWrapped(g, message, ix, VIEW_TOP + CARD1_Y + 14 - scroll, iw, 2, 9, statusColor);

        // 2x2 compact stats grid.
        int statY1 = VIEW_TOP + CARD1_Y + 35 - scroll;
        int statY2 = statY1 + 10;
        int col2X = ix + iw / 2 + 1;
        int colW = Math.max(1, iw / 2 - 1);
        int owned = SU2MC.BRIDGE.ownedCount();
        int pending = SU2MC.BRIDGE.pendingCount();
        int skipped = SU2MC.BRIDGE.skippedCount();
        int conflicts = SU2MC.BRIDGE.conflictCount();
        g.drawText(textRenderer, textRenderer.trimToWidth(tr("screen.su2mc.stat.owned", formatCount(owned)), colW), ix, statY1, 0xFFD5E1EE, false);
        g.drawText(textRenderer, textRenderer.trimToWidth(tr("screen.su2mc.stat.pending", formatCount(pending)), colW), col2X, statY1, pending > 0 ? 0xFF8DE2C5 : 0xFF9FB0C3, false);
        g.drawText(textRenderer, textRenderer.trimToWidth(tr("screen.su2mc.stat.skipped", formatCount(skipped)), colW), ix, statY2, 0xFF9FB0C3, false);
        g.drawText(textRenderer, textRenderer.trimToWidth(tr("screen.su2mc.stat.conflicts", formatCount(conflicts)), colW), col2X, statY2, conflicts > 0 ? 0xFFFF8A8A : 0xFF9FB0C3, false);

        // Compact anchor summary inside Card 2.
        var anchor = SU2MC.BRIDGE.referenceAnchor();
        String anchorSummary = anchor == null
                ? tr("screen.su2mc.anchor.unset")
                : "(" + anchor.getX() + ", " + anchor.getY() + ", " + anchor.getZ() + ")"
                + (locked ? tr("screen.su2mc.anchor.locked_suffix") : "");
        g.drawText(textRenderer, textRenderer.trimToWidth(anchorSummary, iw), ix, VIEW_TOP + CARD2_Y + 14 - scroll,
                anchor == null ? 0xFF9FB0C3 : 0xFFFFFFFF, false);

        // Reverse export status inside Card 3.
        drawWrapped(g, SU2MC.BRIDGE.reverseStatus(), ix, VIEW_TOP + CARD3_Y + 71 - scroll, iw, 2, 9, 0xFFB5BFCD);

        for (var child : children()) {
            if (child instanceof ClickableWidget widget && !isHeaderWidget(widget)) {
                widget.render(g, mx, my, delta);
            }
        }
        g.disableScissor();

        // Fixed header buttons.
        modeButton.render(g, mx, my, delta);
        if (collapseButton != null) collapseButton.render(g, mx, my, delta);

        // Scrollbar indicator when needed.
        if (maxScroll() > 0) {
            int track = Math.max(1, height - VIEW_TOP - BOTTOM_SPACE);
            int thumb = Math.max(12, track * track / CONTENT_HEIGHT);
            int y = VIEW_TOP + (track - thumb) * scroll / maxScroll();
            g.fill(panelWidth - 3, y, panelWidth - 1, y + thumb, 0xFF63B79E);
        }

        // Hover tooltip.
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

    private void drawHudTooltip(DrawContext g, Text tip, int mouseX, int mouseY) {
        if (client == null || tip == null) return;
        int maxTipW = Math.max(120, Math.min(240, width - 16));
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

    private final class BelowSlider extends SliderWidget {
        private final int labelWidth;
        BelowSlider(int x, int y, int w, int h) {
            super(x, y, w, h, Text.empty(), ratioForCurrent());
            this.labelWidth = w;
            updateMessage();
        }
        private static double ratioForCurrent() {
            int r = Math.max(1, SU2MCClient.exportRadius());
            return SU2MCClient.exportBelow() / (double) r;
        }
        void syncFromState() {
            this.value = ratioForCurrent();
            updateMessage();
        }
        @Override protected void updateMessage() {
            int r = SU2MCClient.exportRadius();
            int below = Math.max(0, Math.min(r, (int) Math.round(value * r)));
            int above = 2 * r - below;
            setMessage(fit(tr("screen.su2mc.slider.below", below, above), labelWidth));
        }
        @Override protected void applyValue() {
            int r = SU2MCClient.exportRadius();
            SU2MCClient.setExportBelow((int) Math.round(value * r));
            updateMessage();
        }
    }

    @Override public void close() { SU2MCClient.requestClosePanel(true); }
    @Override public boolean shouldPause() { return false; }
}
