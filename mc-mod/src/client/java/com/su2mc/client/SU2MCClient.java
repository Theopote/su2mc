package com.su2mc.client;

import com.su2mc.SU2MC;
import com.su2mc.SyncTool;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ConfirmScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.input.KeyInput;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

public final class SU2MCClient implements ClientModInitializer {
    private static boolean openRequested;
    private static KeyBinding panelKey;
    public static boolean isPanelKey(KeyInput event) { return panelKey!=null && panelKey.matchesKey(event); }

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
        SyncPanelOverlay.close(true);
        client.inGameHud.setOverlayMessage(Text.literal("用同步工具右键方块即可设置模型参考点。K 可返回面板。"), false);
    }

    /**
     * Close the HUD panel. If a model sync is in progress, ask first — closing the panel
     * does not stop generation (use Pause for that).
     */
    public static void requestClosePanel(boolean grab) {
        var client = MinecraftClient.getInstance();
        if (!SyncPanelOverlay.isOpen()) return;
        if (!SU2MC.BRIDGE.syncInProgress()) {
            SyncPanelOverlay.close(grab);
            return;
        }
        SyncPanelOverlay.close(false);
        client.setScreen(new ConfirmScreen(
                confirmed -> {
                    client.setScreen(null);
                    if (confirmed) {
                        if (grab && client.player != null && client.currentScreen == null
                                && client.getOverlay() == null && client.isWindowFocused()
                                && !client.mouse.isCursorLocked())
                            client.mouse.lockCursor();
                        return;
                    }
                    if (client.player != null && client.player.isInCreativeMode())
                        SyncPanelOverlay.open();
                },
                Text.literal("模型正在同步中"),
                Text.literal("关闭面板不会停止生成，同步会在后台继续。若要暂停施工，请先点「暂停 / 继续」。确认关闭面板？"),
                Text.literal("确认关闭"),
                Text.literal("取消")
        ));
    }

    /** Close the HUD panel and show a confirm dialog before clearing the reference point. */
    public static void requestClearReference() {
        var client = MinecraftClient.getInstance();
        if (client.player == null) return;
        if (!client.player.isInCreativeMode()) {
            client.inGameHud.setOverlayMessage(Text.literal("SU2MC 仅支持创造模式。"), false);
            return;
        }
        if (SU2MC.BRIDGE.referenceAnchor() == null) {
            client.inGameHud.setOverlayMessage(Text.literal("参考点尚未设置。"), false);
            return;
        }
        if (SU2MC.BRIDGE.referenceLocked()) {
            client.inGameHud.setOverlayMessage(Text.literal("参考点已锁定；请先解锁后再清除。"), false);
            return;
        }
        SyncPanelOverlay.close(false);
        client.setScreen(new ConfirmScreen(
                confirmed -> {
                    client.setScreen(null);
                    if (confirmed) {
                        IntegratedServer server = client.getServer();
                        if (server != null && client.player != null) {
                            var id = client.player.getUuid();
                            server.execute(() -> SU2MC.BRIDGE.clearReference(server, id));
                        }
                    }
                    if (client.player != null && client.player.isInCreativeMode())
                        SyncPanelOverlay.open();
                },
                Text.literal("清除参考点？"),
                Text.literal("将清除当前模型参考点坐标。清除后必须重新设置参考点才能连接 SketchUp。已放置的方块不会被删除。"),
                Text.literal("确认清除"),
                Text.literal("取消")
        ));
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
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null) {
                openRequested = false;
                SyncPanelOverlay.close(false);
                return;
            }
            if (!client.player.isInCreativeMode()) {
                openRequested = false;
                SyncPanelOverlay.close(false);
                return;
            }
            // FormaCraft InputEventHandler: re-assert GLFW cursor every tick while open.
            SyncPanelOverlay.ensureCursorState();
            SyncPanelOverlay.tick();
            // Panel key is handled in Keyboard mixin (PRESS only). Do not use
            // KeyBinding.wasPressed(): GLFW REPEAT would toggle every tick.
            if (openRequested) {
                openRequested = false;
                if (!SyncPanelOverlay.isOpen()) SyncPanelOverlay.open();
            }
        });
    }

    private static void suppressHud(Identifier layer) {
        HudElementRegistry.replaceElement(layer, original -> (HudElement) (context, tickCounter) -> {
            if (!SyncPanelOverlay.hidesVanillaHud()) original.render(context, tickCounter);
        });
    }
}
