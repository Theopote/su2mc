package com.su2mc;
import com.google.gson.*;
import net.minecraft.SharedConstants;
import net.minecraft.Bootstrap;
import net.minecraft.block.AbstractBannerBlock;
import net.minecraft.block.BlockState;
import net.minecraft.block.FallingBlock;
import net.minecraft.registry.Registries;
import net.minecraft.state.property.Property;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.EmptyBlockView;
import net.minecraft.world.biome.FoliageColors;
import java.nio.file.*;

/** Build-time registry facts; does not launch a world or connect to a service. */
public final class ExportBlockCatalog {
    public static void main(String[] args) throws Exception {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
        JsonObject catalog = new JsonObject();
        for (var block : Registries.BLOCK) {
            var state = block.getDefaultState();
            String id = Registries.BLOCK.getId(block).toString();
            if (SyncBridge.supportsBlock(id) == state.isAir()) throw new IllegalStateException("Receiver registry mismatch: " + id);
            JsonObject entry = new JsonObject();
            entry.addProperty("air", state.isAir());
            entry.addProperty("full_cube", state.isFullCube(EmptyBlockView.INSTANCE, BlockPos.ORIGIN));
            entry.addProperty("light", state.getLuminance());
            entry.addProperty("map_color", state.getMapColor(EmptyBlockView.INSTANCE, BlockPos.ORIGIN).color);
            entry.addProperty("class", block.getClass().getSimpleName());
            entry.addProperty("fluid", !state.getFluidState().isEmpty());
            entry.addProperty("falling", block instanceof FallingBlock);
            entry.addProperty("random_ticks", state.hasRandomTicks());
            if (block instanceof AbstractBannerBlock banner) entry.addProperty("dye", banner.getColor().getEntityColor());
            String name = Registries.BLOCK.getId(block).getPath();
            if (name.contains("leaves") || name.contains("vine")) {
                entry.addProperty("tint", name.contains("spruce") ? FoliageColors.SPRUCE :
                    name.contains("birch") ? FoliageColors.BIRCH :
                    name.contains("mangrove") ? FoliageColors.MANGROVE : FoliageColors.DEFAULT);
            }
            JsonObject properties = new JsonObject();
            for (var property : state.getProperties()) properties.addProperty(property.getName(), value(property, state));
            entry.add("properties", properties);
            catalog.add(Registries.BLOCK.getId(block).toString(), entry);
        }
        Path output = Path.of(args[0]);
        Files.createDirectories(output.getParent());
        Files.writeString(output, new GsonBuilder().setPrettyPrinting().create().toJson(catalog));
        System.out.println("Exported " + catalog.size() + " registered blocks");
    }
    private static <T extends Comparable<T>> String value(Property<T> property, BlockState state) {
        return property.name(state.get(property));
    }
}
