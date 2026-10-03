package com.su2mc;

import java.util.function.Consumer;
import net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/** Client UI is supplied without loading client classes on a server. */
public final class SyncTool {
    public static final ResourceKey<Item> KEY = ResourceKey.create(Registries.ITEM, SU2MC.id("sync_tool"));
    public static final Item ITEM = Registry.register(BuiltInRegistries.ITEM, KEY,
            new Item(new Item.Properties().setId(KEY).stacksTo(1)));
    public static Consumer<BlockPos> clientUse = ignored -> {};

    public static void initialize() {
        CreativeModeTabEvents.modifyOutputEvent(CreativeModeTabs.TOOLS_AND_UTILITIES)
                .register(output -> output.insertAfter(Items.COMPASS, ITEM));
        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (!player.getItemInHand(hand).is(ITEM) || player.isSpectator()) return InteractionResult.PASS;
            if (world.isClientSide()) clientUse.accept(null);
            return InteractionResult.SUCCESS;
        });
        // Cancel block interaction, including chests, while the tool is held.
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!player.getItemInHand(hand).is(ITEM) || player.isSpectator()) return InteractionResult.PASS;
            if (!world.isClientSide() && world.getServer() != null)
                SU2MC.BRIDGE.pickReference(world.getServer(), player.getUUID(), hit.getBlockPos().immutable());
            return InteractionResult.SUCCESS;
        });
        UseEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (!player.getItemInHand(hand).is(ITEM) || player.isSpectator()) return InteractionResult.PASS;
            if (world.isClientSide()) clientUse.accept(null);
            return InteractionResult.SUCCESS;
        });
    }
    private SyncTool() {}
}
