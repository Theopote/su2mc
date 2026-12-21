package com.su2mc.client;

import com.su2mc.SU2MC;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexRendering;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

/** Persistent, full-world-height marker for the model coordinate origin. */
public final class AnchorMarkerRenderer {
    private static final float[] BEAM_OFFSETS = {-0.035f, 0.0f, 0.035f};
    private static volatile int markerFrames;
    private AnchorMarkerRenderer() {}
    public static boolean renderedThisRun() { return markerFrames>0; }

    public static void register() {
        WorldRenderEvents.BEFORE_DEBUG_RENDER.register(context -> {
            var client=MinecraftClient.getInstance();
            if(client.world==null || client.player==null || !client.player.isInCreativeMode()) return;
            var anchor=SU2MC.BRIDGE.referenceAnchor();
            String dimension=SU2MC.BRIDGE.referenceDimension();
            if(anchor==null || dimension==null
                    || !dimension.equals(client.world.getRegistryKey().getValue().toString())) return;
            MatrixStack matrices=context.matrices();
            if(matrices==null) return;
            boolean showAnchorMarker=SU2MCClient.isAnchorMarkerVisible() && SU2MCClient.isHoldingSyncTool(client);
            boolean showExportPreview=SU2MCClient.isExportPreviewEnabled();
            if(!showAnchorMarker && !showExportPreview) return;
            markerFrames++;

            Vec3d camera=context.gameRenderer().getCamera().getPos();
            RenderLayer layer=RenderLayer.getLines();
            VertexConsumer lines=context.consumers().getBuffer(layer);

            if(showAnchorMarker) {
                Box outline=new Box(anchor).offset(-camera.x,-camera.y,-camera.z).expand(0.002);
                boolean locked=SU2MC.BRIDGE.referenceLocked();
                float red=locked?1.0f:0.25f, green=locked?0.72f:1.0f, blue=locked?0.15f:0.82f;
                VertexRendering.drawBox(matrices.peek(),lines,outline,red,green,blue,1.0f);

                float x=(float)(anchor.getX()+0.5-camera.x);
                float z=(float)(anchor.getZ()+0.5-camera.z);
                float bottom=(float)(client.world.getBottomY()-camera.y);
                float top=(float)(client.world.getTopYInclusive()+1-camera.y);
                for(float offset : BEAM_OFFSETS) {
                    lines.vertex(matrices.peek(),x+offset,bottom,z).color(red,green,blue,1.0f).normal(matrices.peek(),0,1,0);
                    lines.vertex(matrices.peek(),x+offset,top,z).color(red,green,blue,1.0f).normal(matrices.peek(),0,1,0);
                }
            }
            if(showExportPreview) {
                int r=SU2MCClient.exportRadius();
                int below=SU2MCClient.exportBelow();
                int above=2*r-below;
                Box exportBox=new Box(
                        anchor.getX()-r, anchor.getY()-below, anchor.getZ()-r,
                        anchor.getX()+r+1, anchor.getY()+above+1, anchor.getZ()+r+1
                ).offset(-camera.x,-camera.y,-camera.z).expand(0.004);
                VertexRendering.drawBox(matrices.peek(),lines,exportBox,0.20f,0.85f,1.0f,0.95f);
                // Highlight the anchor's Y-plane perimeter so ground vs above-ground split is immediately clear.
                float x0=(float)(anchor.getX()-r-camera.x);
                float x1=(float)(anchor.getX()+r+1-camera.x);
                float z0=(float)(anchor.getZ()-r-camera.z);
                float z1=(float)(anchor.getZ()+r+1-camera.z);
                float y0=(float)(anchor.getY()-camera.y);
                var entry=matrices.peek();
                lines.vertex(entry,x0,y0,z0).color(1.0f,0.85f,0.25f,0.9f).normal(entry,1,0,0);
                lines.vertex(entry,x1,y0,z0).color(1.0f,0.85f,0.25f,0.9f).normal(entry,1,0,0);
                lines.vertex(entry,x1,y0,z0).color(1.0f,0.85f,0.25f,0.9f).normal(entry,0,0,1);
                lines.vertex(entry,x1,y0,z1).color(1.0f,0.85f,0.25f,0.9f).normal(entry,0,0,1);
                lines.vertex(entry,x1,y0,z1).color(1.0f,0.85f,0.25f,0.9f).normal(entry,-1,0,0);
                lines.vertex(entry,x0,y0,z1).color(1.0f,0.85f,0.25f,0.9f).normal(entry,-1,0,0);
                lines.vertex(entry,x0,y0,z1).color(1.0f,0.85f,0.25f,0.9f).normal(entry,0,0,-1);
                lines.vertex(entry,x0,y0,z0).color(1.0f,0.85f,0.25f,0.9f).normal(entry,0,0,-1);
            }
            if(context.consumers() instanceof VertexConsumerProvider.Immediate immediate) immediate.draw(layer);
        });
    }
}
