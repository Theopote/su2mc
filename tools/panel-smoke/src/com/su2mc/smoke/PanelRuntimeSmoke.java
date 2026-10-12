package com.su2mc.smoke;
import com.su2mc.client.SyncScreen;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.gui.components.AbstractWidget;
import java.nio.file.Files;
import java.nio.file.Path;

public final class PanelRuntimeSmoke implements ClientModInitializer {
    private int ticks;
    public void onInitializeClient() {
        if(Boolean.getBoolean("fabric.client.gametest")) return;
        ClientTickEvents.END_CLIENT_TICK.register(mc->{
            if(++ticks<30 || mc.font==null || mc.gui.screen()==null) return;
            try {
                // Loading these classes requires the production mixins to apply successfully.
                Class.forName("net.minecraft.client.MouseHandler");
                Class.forName("net.minecraft.client.KeyboardHandler");
                for(int[] size:new int[][]{{1280,720},{640,360},{320,240}}) {
                    var panel=new SyncScreen(); panel.init(size[0],size[1]);
                    if(!panel.contains(size[0]/4-1,100) || panel.contains(size[0]/4,100)) throw new AssertionError("Quarter width");
                    for(var child:panel.children()) if(child instanceof AbstractWidget w && (w.getX()<0 || w.getX()+w.getWidth()>size[0]/4)) throw new AssertionError("Widget outside sidebar");
                    panel.mouseScrolled(10,100,0,-20);
                    panel.mouseScrolled(10,100,0,20);
                }
                Files.writeString(Path.of("panel-runtime-result.json"),"{\"ok\":true,\"checks\":[\"production mouse/keyboard mixins loaded\",\"quarter-width layout and bounded widgets at three sizes\",\"scroll handlers execute\"]}");
                System.exit(0);
            } catch(Throwable e) {
                e.printStackTrace();
                try { Files.writeString(Path.of("panel-runtime-result.json"),"{\"ok\":false}"); } catch(Exception ignored) {}
                System.exit(1);
            }
        });
    }
}
