package com.su2mc;

import java.util.function.Consumer;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

/** Client UI is supplied without loading client classes on a server. */
public final class SyncTool {
    public static final RegistryKey<Item> KEY = RegistryKey.of(RegistryKeys.ITEM, SU2MC.id("sync_tool"));
    public static final Item ITEM = Registry.register(Registries.ITEM, KEY,
            new Item(new Item.Settings().registryKey(KEY).maxCount(1)));
    public static Consumer<BlockPos> clientUse = ignored -> {};

    public static void initialize() {
        ItemGroupEvents.modifyEntriesEvent(RegistryKey.of(RegistryKeys.ITEM_GROUP, Identifier.ofVanilla("tools_and_utilities")))
                .register(entries -> entries.addAfter(Items.COMPASS, ITEM));
        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (!player.getStackInHand(hand).isOf(ITEM) || player.isSpectator()) return ActionResult.PASS;
            if (!player.isInCreativeMode()) return ActionResult.PASS;
            if (world.isClient()) clientUse.accept(null);
            return ActionResult.SUCCESS;
        });
        // Cancel block interaction, including chests, while the tool is held.
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!player.getStackInHand(hand).isOf(ITEM) || player.isSpectator()) return ActionResult.PASS;
            if (!player.isInCreativeMode()) return ActionResult.PASS;
            if (!world.isClient() && world.getServer() != null)
                SU2MC.BRIDGE.pickReference(world.getServer(), player.getUuid(), hit.getBlockPos().toImmutable());
            return ActionResult.SUCCESS;
        });
        UseEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (!player.getStackInHand(hand).isOf(ITEM) || player.isSpectator()) return ActionResult.PASS;
            if (!player.isInCreativeMode()) return ActionResult.PASS;
            if (world.isClient()) clientUse.accept(null);
            return ActionResult.SUCCESS;
        });
    }
    private SyncTool() {}
}
