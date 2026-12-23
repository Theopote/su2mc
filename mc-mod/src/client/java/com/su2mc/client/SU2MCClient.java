package com.su2mc.client;

import com.su2mc.SU2MC;
import com.su2mc.SyncTool;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.resource.language.I18n;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.input.KeyInput;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

public final class SU2MCClient implements ClientModInitializer {
    private static boolean openRequested;
    private static boolean openNativeRequested;
    private static boolean pauseOverrideActive;
    private static boolean savedPauseOnLostFocus;
    private static KeyBinding panelKey;
    private static volatile int exportRadius = 8;
    private static volatile int exportBelow = 2;
    private static volatile boolean exportPreview;
    private static volatile boolean anchorMarkerVisible = true;

    public static boolean isPanelKey(KeyInput event) { return panelKey!=null && panelKey.matchesKey(event); }
    public static int exportRadius() { return exportRadius; }
    public static void setExportRadius(int radius) {
        int clamped = Math.max(1, Math.min(64, radius));
        exportRadius = clamped;
        if (exportBelow > clamped) exportBelow = clamped;
    }
    public static int exportBelow() { return Math.max(0, Math.min(exportRadius, exportBelow)); }
    public static void setExportBelow(int below) {
        exportBelow = Math.max(0, Math.min(exportRadius, below));
    }
    public static boolean isExportPreviewEnabled() { return exportPreview; }
    public static void toggleExportPreview() { exportPreview = !exportPreview; }
    public static boolean isAnchorMarkerVisible() { return anchorMarkerVisible; }
    public static void toggleAnchorMarkerVisible() { anchorMarkerVisible = !anchorMarkerVisible; }
    public static boolean isHoldingSyncTool(MinecraftClient client) {
        return client != null && client.player != null
                && (client.player.getMainHandStack().isOf(SyncTool.ITEM)
                || client.player.getOffHandStack().isOf(SyncTool.ITEM));
    }

    /** Open the panel as a standard Minecraft Screen (bypasses ImGui / Mixin input conflicts). */
    public static void openNativePanel() {
        var client = MinecraftClient.getInstance();
        if (client == null || client.player == null || client.world == null) return;
        if (!client.player.isInCreativeMode()) {
            client.inGameHud.setOverlayMessage(Text.translatable("message.su2mc.creative_only"), false);
            return;
        }
        SyncPanelOverlay.close(false);
        client.setScreen(new SyncScreen(true));
    }

    /** Switch from the native Screen fallback back to the HUD sidebar (WASD + middle-drag look). */
    public static void openHudPanel() {
        var client = MinecraftClient.getInstance();
        if (client == null || client.player == null || client.world == null) return;
        if (client.currentScreen instanceof SyncScreen screen && screen.isNativeScreen()) {
            screen.forceCloseNative();
        }
        SyncPanelOverlay.open();
    }

    public static void beginPick() {
        var client = MinecraftClient.getInstance();
        if (client.player == null) return;
        if (!client.player.isInCreativeMode()) {
            client.inGameHud.setOverlayMessage(Text.translatable("message.su2mc.creative_only"), false);
            return;
        }
        if (SU2MC.BRIDGE.referenceLocked()) {
            client.inGameHud.setOverlayMessage(Text.translatable("message.su2mc.anchor_locked"), false);
            return;
        }
        if (!client.player.getMainHandStack().isOf(SyncTool.ITEM) && !client.player.getOffHandStack().isOf(SyncTool.ITEM)) {
            client.inGameHud.setOverlayMessage(Text.translatable("message.su2mc.need_tool"), false);
            return;
        }
        SyncPanelOverlay.clearConfirm();
        SyncPanelOverlay.close(true);
        if (client.currentScreen instanceof SyncScreen screen && screen.isNativeScreen()) {
            screen.forceCloseNative();
        }
        client.inGameHud.setOverlayMessage(Text.translatable("message.su2mc.pick_hint"), false);
    }

    /**
     * Close the panel (HUD sidebar or native Screen fallback) immediately.
     * If a model sync is running, let it continue in the background with a brief action-bar hint.
     */
    public static void requestClosePanel(boolean grab) {
        var client = MinecraftClient.getInstance();
        boolean syncing = SU2MC.BRIDGE.syncInProgress();
        if (client != null && client.currentScreen instanceof SyncScreen screen && screen.isNativeScreen()) {
            screen.forceCloseNative();
            if (syncing && client.inGameHud != null) {
                client.inGameHud.setOverlayMessage(Text.translatable("message.su2mc.sync_continues_bg"), false);
            }
            return;
        }
        if (!SyncPanelOverlay.isOpen()) return;
        SyncPanelOverlay.close(grab);
        if (syncing && client != null && client.inGameHud != null) {
            client.inGameHud.setOverlayMessage(Text.translatable("message.su2mc.sync_continues_bg"), false);
        }
    }

    /** In-panel confirm before clearing the reference point. */
    public static void requestClearReference() {
        var client = MinecraftClient.getInstance();
        if (client.player == null) return;
        if (!client.player.isInCreativeMode()) {
            client.inGameHud.setOverlayMessage(Text.translatable("message.su2mc.creative_only"), false);
            return;
        }
        if (SU2MC.BRIDGE.referenceAnchor() == null) {
            client.inGameHud.setOverlayMessage(Text.translatable("message.su2mc.anchor_unset"), false);
            return;
        }
        if (SU2MC.BRIDGE.referenceLocked()) {
            client.inGameHud.setOverlayMessage(Text.translatable("message.su2mc.anchor_locked"), false);
            return;
        }
        Runnable doClear = () -> {
            IntegratedServer server = client.getServer();
            if (server != null && client.player != null) {
                var id = client.player.getUuid();
                server.execute(() -> SU2MC.BRIDGE.clearReference(server, id));
            }
        };
        String title = I18n.translate("message.su2mc.confirm.clear.title");
        String body = I18n.translate("message.su2mc.confirm.clear.body");
        String yes = I18n.translate("message.su2mc.confirm.clear.yes");
        String no = I18n.translate("message.su2mc.confirm.cancel");
        if (client.currentScreen instanceof SyncScreen screen && screen.isNativeScreen()) {
            screen.showLocalConfirm(title, body, yes, no, doClear, null);
            return;
        }
        if (!SyncPanelOverlay.isOpen()) return;
        SyncPanelOverlay.showConfirm(title, body, yes, no, doClear, null);
    }

    /** Flash bridge status on the action bar after a server-side panel action. */
    public static void flashBridgeStatusSoon() {
        var client = MinecraftClient.getInstance();
        IntegratedServer server = client.getServer();
        if (server == null) return;
        server.execute(() -> client.execute(() -> {
            String status = SU2MC.BRIDGE.status();
            if (status != null && !status.isBlank())
                client.inGameHud.setOverlayMessage(Text.literal(status), false);
        }));
    }

    /** Keep singleplayer ticking while the panel is open OR background sync is actively placing blocks. */
    private static void syncPauseOnLostFocus(MinecraftClient client) {
        if (client == null || client.options == null) return;
        boolean preventPause = client.player != null && client.world != null
                && (SyncPanelOverlay.isOpen() || SU2MC.BRIDGE.syncInProgress());
        if (preventPause) {
            if (!pauseOverrideActive) {
                savedPauseOnLostFocus = client.options.pauseOnLostFocus;
                pauseOverrideActive = true;
            }
            client.options.pauseOnLostFocus = false;
        } else if (pauseOverrideActive) {
            client.options.pauseOnLostFocus = savedPauseOnLostFocus;
            pauseOverrideActive = false;
        }
    }

    @Override public void onInitializeClient() {
        SyncTool.clientUse = pos -> openRequested = true;
        var category = KeyBinding.Category.create(SU2MC.id("controls"));
        var open = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.su2mc.open", InputUtil.Type.KEYSYM, InputUtil.GLFW_KEY_K, category));
        panelKey=open;
        HudElementRegistry.addLast(SU2MC.id("sync_panel"),(g,tickCounter)->SyncPanelOverlay.render(g,tickCounter.getTickProgress(false)));
        AnchorMarkerRenderer.register();
        // Hide the bottom hotbar stack while the sidebar owns the view; leave crosshair for aiming.
        suppressHud(VanillaHudElements.HOTBAR);
        suppressHud(VanillaHudElements.INFO_BAR);
        suppressHud(VanillaHudElements.EXPERIENCE_LEVEL);
        suppressHud(VanillaHudElements.HELD_ITEM_TOOLTIP);
        suppressHud(VanillaHudElements.SPECTATOR_MENU);
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("su2mc")
                        .then(ClientCommandManager.literal("ui").executes(ctx -> {
                            openNativeRequested = true;
                            return 1;
                        }))));
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> SU2MC.BRIDGE.shutdownExecutors());
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null) {
                openRequested = false;
                openNativeRequested = false;
                SyncPanelOverlay.close(false);
                syncPauseOnLostFocus(client);
                return;
            }
            if (!client.player.isInCreativeMode()) {
                openRequested = false;
                openNativeRequested = false;
                SyncPanelOverlay.close(false);
                syncPauseOnLostFocus(client);
                return;
            }
            // InputEventHandler: re-assert GLFW cursor every tick while open.
            SyncPanelOverlay.ensureCursorState();
            SyncPanelOverlay.tick();
            syncPauseOnLostFocus(client);
            // Panel key is handled in Keyboard mixin (PRESS only). Do not use
            // KeyBinding.wasPressed(): GLFW REPEAT would toggle every tick.
            if (openNativeRequested && client.currentScreen == null && client.getOverlay() == null) {
                openNativeRequested = false;
                openNativePanel();
            } else if (openRequested) {
                openRequested = false;
                if (!SyncPanelOverlay.isOpen() && !(client.currentScreen instanceof SyncScreen)) SyncPanelOverlay.open();
            }
        });
    }

    private static void suppressHud(Identifier layer) {
        HudElementRegistry.replaceElement(layer, original -> (HudElement) (context, tickCounter) -> {
            if (!SyncPanelOverlay.hidesVanillaHud()) original.render(context, tickCounter);
        });
    }
}
