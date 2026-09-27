package com.su2mc.client;

import com.su2mc.SU2MC;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import com.mojang.blaze3d.platform.InputConstants;

public final class SU2MCClient implements ClientModInitializer {
    @Override public void onInitializeClient() {
        var category = KeyMapping.Category.register(SU2MC.id("controls"));
        var open = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.su2mc.open", InputConstants.KEY_K, category));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (open.consumeClick()) if (client.player != null) client.gui.setScreen(new SyncScreen());
        });
    }
}
