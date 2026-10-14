package com.su2mc.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.input.MouseButtonEvent;

/** HUD lifecycle and input routing; actual vanilla screens always take precedence. */
public final class SyncPanelOverlay {
    private static final PanelInputState INPUT=new PanelInputState();
    private static SyncScreen panel;
    private static boolean middleDown, resetMouse, collapsed, previousPause, wasActive;
    private static double lastX,lastY;
    private SyncPanelOverlay() {}
    public static boolean isOpen() { return panel!=null; }
    public static boolean collapsed() { return collapsed; }
    public static void collapse() { collapsed=true; INPUT.reset(); middleDown=false; resetMouse=true; KeyMapping.releaseAll(); }
    public static void expand() { collapsed=false; INPUT.reset(); resetMouse=true; }
    private static boolean contains(double x,double y) { return collapsed ? x>=Minecraft.getInstance().getWindow().getGuiScaledWidth()-12 && y>=0 && y<Minecraft.getInstance().getWindow().getGuiScaledHeight() : panel.contains(x,y); }
    public static boolean active() {
        var mc=Minecraft.getInstance();
        return panel!=null && mc.player!=null && mc.level!=null && mc.gui.screen()==null && mc.gui.overlay()==null && mc.isWindowActive();
    }
    public static void toggle() { if(isOpen()) close(true); else open(); }
    public static void open() {
        var mc=Minecraft.getInstance();
        if(mc.player==null || mc.gui.screen()!=null || mc.gui.overlay()!=null) return;
        if(panel!=null) return;
        previousPause=mc.options.pauseOnLostFocus; mc.options.pauseOnLostFocus=false;
        collapsed=false; wasActive=mc.isWindowActive();
        panel=new SyncScreen(); resize();
        INPUT.reset(); middleDown=false; resetMouse=true; KeyMapping.releaseAll();
        mc.mouseHandler.releaseMouse();
        updatePointer();
    }
    public static void close(boolean grab) {
        if(panel==null) return;
        Minecraft.getInstance().options.pauseOnLostFocus=previousPause;
        panel=null; INPUT.reset(); middleDown=false; resetMouse=true; KeyMapping.releaseAll();
        var mc=Minecraft.getInstance();
        mc.mouseHandler.setIgnoreFirstMove();
        if(grab && mc.player!=null && mc.gui.screen()==null && mc.gui.overlay()==null && mc.isWindowActive()) mc.mouseHandler.grabMouse();
    }
    private static void resize() {
        var window=Minecraft.getInstance().getWindow();
        if(panel!=null && (panel.width!=window.getGuiScaledWidth() || panel.height!=window.getGuiScaledHeight())) panel.init(window.getGuiScaledWidth(),window.getGuiScaledHeight());
    }
    public static void tick() {
        if(panel==null) return;
        var mc=Minecraft.getInstance();
        if(mc.player==null || mc.level==null || mc.gui.screen()!=null || mc.gui.overlay()!=null) { close(false); return; }
        if(!mc.isWindowActive()) {
            if(wasActive) { INPUT.reset(); KeyMapping.releaseAll(); middleDown=false; resetMouse=true; panel.clearFocus(); }
            wasActive=false; return;
        }
        if(!wasActive) { INPUT.reset(); middleDown=false; resetMouse=true; updatePointer(); }
        wasActive=true;
        resize(); updatePointer(); panel.tick();
    }
    public static void render(GuiGraphicsExtractor g,float delta) {
        if(!active()) return;
        resize(); updatePointer();
        if(collapsed) {
            int x=Minecraft.getInstance().getWindow().getGuiScaledWidth()-12;
            int h=Minecraft.getInstance().getWindow().getGuiScaledHeight();
            g.fill(x,0,x+12,h,0xED203B39);
            g.text(Minecraft.getInstance().font,"<",x+3,h/2,0xFF8DE2C5);
        } else panel.extractRenderState(g,(int)lastX,(int)lastY,delta);
    }
    private static void updatePointer() {
        var mc=Minecraft.getInstance();
        moved(mc.mouseHandler.getScaledXPos(mc.getWindow()),mc.mouseHandler.getScaledYPos(mc.getWindow()));
    }
    public static void moved(double x,double y) {
        if(!active()) return;
        resize();
        if(INPUT.move(contains(x,y))) KeyMapping.releaseAll();
        if(INPUT.draggingUi(InputConstants.MOUSE_BUTTON_LEFT))
            panel.mouseDragged(new MouseButtonEvent(x,y,new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT,0)),x-lastX,y-lastY);
        else if(!contains(x,y)) panel.clearFocus();
        panel.mouseMoved(x,y); lastX=x; lastY=y;
    }
    public static boolean inside() { return active() && contains(lastX,lastY); }
    public static boolean worldButton(int button) { return active() && !inside() && INPUT.worldButton(button); }
    public static boolean consumeMouseReset() { boolean result=resetMouse; resetMouse=false; return result; }
    public static void button(MouseButtonInfo info,int action) {
        updatePointer();
        int button=info.button(); boolean press=action==InputConstants.PRESS;
        if(button==InputConstants.MOUSE_BUTTON_MIDDLE) { middleDown=press && !inside() && !INPUT.capturesMouse(); return; }
        boolean ui=INPUT.button(button,press);
        var event=new MouseButtonEvent(lastX,lastY,info);
        if(ui && collapsed) { if(press && button==InputConstants.MOUSE_BUTTON_LEFT) expand(); return; }
        if(ui) {
            if(press) panel.mouseClicked(event,false); else panel.mouseReleased(event);
        } else if(!inside() || !press) {
            var key=InputConstants.Type.MOUSE.getOrCreate(button);
            KeyMapping.set(key,press);
            if(press) KeyMapping.click(key);
        }
    }
    public static boolean scroll(double horizontal,double vertical) {
        updatePointer();
        if(!inside() && !INPUT.capturesMouse()) return false;
        if(!collapsed) panel.mouseScrolled(lastX,lastY,horizontal,vertical); return true;
    }
    public static boolean key(KeyEvent event,int action) {
        int key=event.key(); boolean release=action==InputConstants.RELEASE;
        if(!active()) {
            boolean suppressed=INPUT.suppressed(key);
            if(release) INPUT.key(key,true);
            return suppressed && !release;
        }
        updatePointer();
        if(!release && (key==InputConstants.KEY_ESCAPE || SU2MCClient.isPanelKey(event))) {
            INPUT.suppressKey(key);
            if(action==InputConstants.PRESS) close(true);
            return true;
        }
        boolean consumed=INPUT.key(key,release);
        if(release) { panel.keyReleased(event); return false; }
        if(consumed && inside() && !collapsed) panel.keyPressed(event);
        return consumed;
    }
    public static boolean character(CharacterEvent event) {
        if(!active()) return false;
        updatePointer(); if(!inside()) return false;
        if(!collapsed) panel.charTyped(event); return true;
    }
    public static void look(double dx,double dy) {
        var mc=Minecraft.getInstance();
        if(!active() || !middleDown || inside() || INPUT.capturesMouse()) return;
        double f=mc.options.sensitivity().get()*0.6+0.2, sensitivity=f*f*f*8.0;
        mc.player.turn(dx*sensitivity*(mc.options.invertMouseX().get()?-1:1),dy*sensitivity*(mc.options.invertMouseY().get()?-1:1));
    }
}
