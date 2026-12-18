package com.su2mc.client;

import com.su2mc.SU2MC;
import com.su2mc.SyncTool;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.input.KeyInput;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

public final class SU2MCClient implements ClientModInitializer {
    private static boolean openRequested;
    private static boolean openNativeRequested;
    private static KeyBinding panelKey;
    public static boolean isPanelKey(KeyInput event) { return panelKey!=null && panelKey.matchesKey(event); }

    /** Open the panel as a standard Minecraft Screen (bypasses ImGui / Mixin input conflicts). */
    public static void openNativePanel() {
        var client = MinecraftClient.getInstance();
        if (client == null || client.player == null || client.world == null) return;
        if (!client.player.isInCreativeMode()) {
            client.inGameHud.setOverlayMessage(Text.literal("SU2MC 仅支持创造模式。"), false);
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
            client.inGameHud.setOverlayMessage(Text.literal("SU2MC 仅支持创造模式。"), false);
            return;
        }
        if (SU2MC.BRIDGE.referenceLocked()) {
            client.inGameHud.setOverlayMessage(Text.literal("参考点已锁定；请先在 SU2MC 面板中解锁。"), false);
            return;
        }
        if (!client.player.getMainHandStack().isOf(SyncTool.ITEM) && !client.player.getOffHandStack().isOf(SyncTool.ITEM)) {
            client.inGameHud.setOverlayMessage(Text.literal("请先手持 SU2MC 同步工具（创造模式：工具与实用物品）"), false);
            return;
        }
        SyncPanelOverlay.clearConfirm();
        SyncPanelOverlay.close(true);
        if (client.currentScreen instanceof SyncScreen screen && screen.isNativeScreen()) {
            screen.forceCloseNative();
        }
        client.inGameHud.setOverlayMessage(Text.literal("用同步工具右键方块即可设置模型参考点。K 可返回面板。"), false);
    }

    /**
     * Close the panel (HUD sidebar or native Screen fallback). If a model sync is in progress,
     * ask first inside the panel.
     */
    public static void requestClosePanel(boolean grab) {
        var client = MinecraftClient.getInstance();
        if (client != null && client.currentScreen instanceof SyncScreen screen && screen.isNativeScreen()) {
            if (!SU2MC.BRIDGE.syncInProgress()) {
                screen.forceCloseNative();
                return;
            }
            screen.showLocalConfirm(
                    "模型正在同步中",
                    "关闭面板不会停止生成，同步会在后台继续。若要暂停施工，请先点「暂停 / 继续」。确认关闭面板？",
                    "确认关闭",
                    "取消",
                    screen::forceCloseNative,
                    null
            );
            return;
        }
        if (!SyncPanelOverlay.isOpen()) return;
        if (!SU2MC.BRIDGE.syncInProgress()) {
            SyncPanelOverlay.close(grab);
            return;
        }
        SyncPanelOverlay.showConfirm(
                "模型正在同步中",
                "关闭面板不会停止生成，同步会在后台继续。若要暂停施工，请先点「暂停 / 继续」。确认关闭面板？",
                "确认关闭",
                "取消",
                () -> SyncPanelOverlay.close(grab),
                null
        );
    }

    /** In-panel confirm before clearing the reference point. */
    public static void requestClearReference() {
        var client = MinecraftClient.getInstance();
        if (client.player == null) return;
        if (!client.player.isInCreativeMode()) {
            client.inGameHud.setOverlayMessage(Text.literal("SU2MC 仅支持创造模式。"), false);
            return;
        }
        if (SU2MC.BRIDGE.referenceAnchor() == null) {
            client.inGameHud.setOverlayMessage(Text.literal("参考点尚未设置。请先拾取或应用坐标。"), false);
            return;
        }
        if (SU2MC.BRIDGE.referenceLocked()) {
            client.inGameHud.setOverlayMessage(Text.literal("参考点已锁定；请先解锁后再清除。"), false);
            return;
        }
        Runnable doClear = () -> {
            IntegratedServer server = client.getServer();
            if (server != null && client.player != null) {
                var id = client.player.getUuid();
                server.execute(() -> SU2MC.BRIDGE.clearReference(server, id));
            }
        };
        if (client.currentScreen instanceof SyncScreen screen && screen.isNativeScreen()) {
            screen.showLocalConfirm(
                    "清除参考点？",
                    "将清除当前模型参考点坐标。清除后必须重新设置参考点才能连接 SketchUp。已放置的方块不会被删除。",
                    "确认清除",
                    "取消",
                    doClear,
                    null
            );
            return;
        }
        if (!SyncPanelOverlay.isOpen()) return;
        SyncPanelOverlay.showConfirm(
                "清除参考点？",
                "将清除当前模型参考点坐标。清除后必须重新设置参考点才能连接 SketchUp。已放置的方块不会被删除。",
                "确认清除",
                "取消",
                doClear,
                null
        );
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
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null) {
                openRequested = false;
                openNativeRequested = false;
                SyncPanelOverlay.close(false);
                return;
            }
            if (!client.player.isInCreativeMode()) {
                openRequested = false;
                openNativeRequested = false;
                SyncPanelOverlay.close(false);
                return;
            }
            // InputEventHandler: re-assert GLFW cursor every tick while open.
            SyncPanelOverlay.ensureCursorState();
            SyncPanelOverlay.tick();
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
