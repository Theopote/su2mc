package com.su2mc.client;

import com.su2mc.SU2MC;
import com.su2mc.SyncTool;
import net.minecraft.core.BlockPos;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import com.mojang.blaze3d.platform.InputConstants;

public final class SU2MCClient implements ClientModInitializer {
    private static boolean openRequested;
    private static BlockPos target;

    public static void beginPick() {
        var client = Minecraft.getInstance();
        if (client.player == null) return;
        if (!client.player.getMainHandItem().is(SyncTool.ITEM) && !client.player.getOffhandItem().is(SyncTool.ITEM)) {
            client.player.sendOverlayMessage(Component.literal("请先手持 SU2MC 同步工具（创造模式：工具与实用物品）"));
            return;
        }
        client.gui.setScreen(null);
        client.player.sendOverlayMessage(Component.literal("用同步工具右键目标方块，然后在面板确认原点。K 可返回面板。"));
    }

    @Override public void onInitializeClient() {
        SyncTool.clientUse = pos -> { target = pos; openRequested = true; };
        var category = KeyMapping.Category.register(SU2MC.id("controls"));
        var open = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.su2mc.open", InputConstants.KEY_K, category));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null) { target = null; openRequested = false; return; }
            while (open.consumeClick()) { target = null; openRequested = true; }
            if (openRequested) {
                openRequested = false;
                client.gui.setScreen(new SyncScreen(target));
                target = null;
            }
        });
    }
}
