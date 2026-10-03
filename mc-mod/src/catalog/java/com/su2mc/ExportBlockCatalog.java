package com.su2mc;
import com.google.gson.*;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.FoliageColor;
import net.minecraft.world.level.block.AbstractBannerBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import java.nio.file.*;

/** Build-time registry facts; does not launch a world or connect to a service. */
public final class ExportBlockCatalog {
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        JsonObject catalog = new JsonObject();
        for (var block : BuiltInRegistries.BLOCK) {
            var state = block.defaultBlockState();
            String id = BuiltInRegistries.BLOCK.getKey(block).toString();
            if (SyncBridge.supportsBlock(id) == state.isAir()) throw new IllegalStateException("Receiver registry mismatch: " + id);
            JsonObject entry = new JsonObject();
            entry.addProperty("air", state.isAir());
            entry.addProperty("full_cube", state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
            entry.addProperty("light", state.getLightEmission());
            entry.addProperty("map_color", state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col);
            entry.addProperty("class", block.getClass().getSimpleName());
            entry.addProperty("fluid", !state.getFluidState().isEmpty());
            entry.addProperty("falling", block instanceof FallingBlock);
            entry.addProperty("random_ticks", state.isRandomlyTicking());
            if (block instanceof AbstractBannerBlock banner) entry.addProperty("dye", banner.getColor().getTextureDiffuseColor());
            String name = BuiltInRegistries.BLOCK.getKey(block).getPath();
            if (name.contains("leaves") || name.contains("vine")) {
                entry.addProperty("tint", name.contains("spruce") ? FoliageColor.FOLIAGE_EVERGREEN :
                    name.contains("birch") ? FoliageColor.FOLIAGE_BIRCH :
                    name.contains("mangrove") ? FoliageColor.FOLIAGE_MANGROVE : FoliageColor.FOLIAGE_DEFAULT);
            }
            JsonObject properties = new JsonObject();
            for (var property : state.getProperties()) properties.addProperty(property.getName(), value(property, state));
            entry.add("properties", properties);
            catalog.add(BuiltInRegistries.BLOCK.getKey(block).toString(), entry);
        }
        Path output = Path.of(args[0]);
        Files.createDirectories(output.getParent());
        Files.writeString(output, new GsonBuilder().setPrettyPrinting().create().toJson(catalog));
        System.out.println("Exported " + catalog.size() + " registered blocks");
    }
    private static <T extends Comparable<T>> String value(Property<T> property, BlockState state) {
        return property.getName(state.getValue(property));
    }
}
