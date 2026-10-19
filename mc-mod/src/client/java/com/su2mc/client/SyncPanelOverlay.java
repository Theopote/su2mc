package com.su2mc.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.Click;
import net.minecraft.client.input.KeyInput;
import net.minecraft.client.input.CharInput;
import net.minecraft.client.input.MouseInput;
import net.minecraft.client.util.InputUtil;

/**
 * HUD sidebar lifecycle and input routing.
 * <ul>
 *   <li>Cursor inside panel → mouse/keyboard drive the UI only (game bindings suppressed).</li>
 *   <li>Cursor outside panel → mouse/keyboard drive the game; camera turns only while middle-dragging.</li>
 * </ul>
 */
public final class SyncPanelOverlay {
    private static final PanelInputState INPUT=new PanelInputState();
    private static SyncScreen panel;
    private static boolean middleDown, resetMouse, collapsed, previousPause, wasActive;
    private static double lastX,lastY;
    private SyncPanelOverlay() {}
    public static boolean isOpen() { return panel!=null; }
    /** True while the sidebar owns the HUD (hotbar/hands should stay hidden). */
    public static boolean hidesVanillaHud() { return panel!=null; }
    public static boolean collapsed() { return collapsed; }
    public static void collapse() { collapsed=true; INPUT.reset(); middleDown=false; resetMouse=true; KeyBinding.unpressAll(); }
    public static void expand() { collapsed=false; INPUT.reset(); resetMouse=true; }
    private static boolean contains(double x,double y) { return collapsed ? x>=0 && x<12 && y>=0 && y<MinecraftClient.getInstance().getWindow().getScaledHeight() : panel.contains(x,y); }
    public static boolean active() {
        var mc=MinecraftClient.getInstance();
        return panel!=null && mc.player!=null && mc.world!=null && mc.currentScreen==null && mc.getOverlay()==null && mc.isWindowFocused();
    }
    public static void toggle() { if(isOpen()) close(true); else open(); }
    public static void open() {
        var mc=MinecraftClient.getInstance();
        if(mc.player==null || mc.currentScreen!=null || mc.getOverlay()!=null) return;
        if(panel!=null) return;
        previousPause=mc.options.pauseOnLostFocus; mc.options.pauseOnLostFocus=false;
        collapsed=false; wasActive=mc.isWindowFocused();
        panel=new SyncScreen(); resize();
        INPUT.reset(); middleDown=false; resetMouse=true; KeyBinding.unpressAll();
        mc.mouse.unlockCursor();
        updatePointer();
    }
    public static void close(boolean grab) {
        if(panel==null) return;
        MinecraftClient.getInstance().options.pauseOnLostFocus=previousPause;
        panel=null; INPUT.reset(); middleDown=false; resetMouse=true; KeyBinding.unpressAll();
        var mc=MinecraftClient.getInstance();
        mc.mouse.setResolutionChanged();
        if(grab && mc.player!=null && mc.currentScreen==null && mc.getOverlay()==null && mc.isWindowFocused()) mc.mouse.lockCursor();
    }
    private static void resize() {
        var mc=MinecraftClient.getInstance();
        var window=mc.getWindow();
        if(panel!=null && (panel.width!=window.getScaledWidth() || panel.height!=window.getScaledHeight()))
            panel.init(mc, window.getScaledWidth(), window.getScaledHeight());
    }
    public static void tick() {
        if(panel==null) return;
        var mc=MinecraftClient.getInstance();
        if(mc.player==null || mc.world==null || mc.currentScreen!=null || mc.getOverlay()!=null) { close(false); return; }
        if(!mc.isWindowFocused()) {
            if(wasActive) { INPUT.reset(); KeyBinding.unpressAll(); middleDown=false; resetMouse=true; panel.blur(); }
            wasActive=false; return;
        }
        if(!wasActive) { INPUT.reset(); middleDown=false; resetMouse=true; updatePointer(); }
        wasActive=true;
        resize(); updatePointer(); panel.tick();
    }
    public static void render(DrawContext g,float delta) {
        if(!active()) return;
        resize(); updatePointer();
        if(collapsed) {
            int x=0;
            int h=MinecraftClient.getInstance().getWindow().getScaledHeight();
            g.fill(x,0,x+12,h,0xED203B39);
            g.drawText(MinecraftClient.getInstance().textRenderer,">",x+3,h/2,0xFF8DE2C5,false);
        } else panel.render(g,(int)lastX,(int)lastY,delta);
    }
    private static void updatePointer() {
        var mc=MinecraftClient.getInstance();
        moved(mc.mouse.getScaledX(mc.getWindow()),mc.mouse.getScaledY(mc.getWindow()));
    }
    public static void moved(double x,double y) {
        if(!active()) return;
        resize();
        boolean nowInside=contains(x,y);
        // Entering the panel releases game holds so WASD/attack cannot stick into the UI.
        if(INPUT.move(nowInside)) {
            KeyBinding.unpressAll();
            middleDown=false;
        }
        if(INPUT.draggingUi(InputUtil.GLFW_MOUSE_BUTTON_LEFT))
            panel.mouseDragged(new Click(x,y,new MouseInput(InputUtil.GLFW_MOUSE_BUTTON_LEFT,0)),x-lastX,y-lastY);
        else if(!nowInside) panel.blur();
        panel.mouseMoved(x,y); lastX=x; lastY=y;
    }
    public static boolean inside() { return active() && contains(lastX,lastY); }
    public static boolean worldButton(int button) { return active() && !inside() && INPUT.worldButton(button); }
    public static boolean consumeMouseReset() { boolean result=resetMouse; resetMouse=false; return result; }

    public static void button(MouseInput info,int action) {
        updatePointer();
        int button=info.button(); boolean press=action==InputUtil.GLFW_PRESS;
        boolean inUi=inside();

        // Middle button: never pick-block; only starts look when pressed outside the panel.
        if(button==InputUtil.GLFW_MOUSE_BUTTON_MIDDLE) {
            if(press) middleDown=!inUi && !INPUT.capturesMouse();
            else middleDown=false;
            return;
        }

        boolean uiOwned=INPUT.button(button,press);
        var event=new Click(lastX,lastY,info);
        if(uiOwned && collapsed) {
            if(press && button==InputUtil.GLFW_MOUSE_BUTTON_LEFT) expand();
            return;
        }
        if(uiOwned) {
            // Cursor was inside (or drag started inside): UI only.
            if(press) panel.mouseClicked(event,false); else panel.mouseReleased(event);
            return;
        }
        // Outside: drive game attack/use bindings. Release is always forwarded so holds cannot stick.
        if(!inUi || !press) {
            var key=InputUtil.Type.MOUSE.createFromCode(button);
            KeyBinding.setKeyPressed(key,press);
            if(press) KeyBinding.onKeyPressed(key);
        }
    }

    public static boolean scroll(double horizontal,double vertical) {
        updatePointer();
        // UI scroll while pointer is inside, or while a UI drag still owns the mouse.
        if(inside() || INPUT.capturesMouse()) {
            if(!collapsed) panel.mouseScrolled(lastX,lastY,horizontal,vertical);
            return true; // cancel vanilla (hotbar) while UI owns the wheel
        }
        return false; // outside → let vanilla handle (hotbar etc.)
    }

    public static boolean key(KeyInput event,int action) {
        int keyCode=event.key();
        boolean release=action==InputUtil.GLFW_RELEASE;
        boolean press=action==InputUtil.GLFW_PRESS;

        if(!active()) {
            var mc=MinecraftClient.getInstance();
            // Own the panel key in-world so GLFW REPEAT never reaches KeyBinding.
            if(SU2MCClient.isPanelKey(event) && mc.currentScreen==null && mc.getOverlay()==null && mc.player!=null) {
                if(press) open();
                return true;
            }
            boolean suppressed=INPUT.suppressed(keyCode);
            if(release) INPUT.key(keyCode,true);
            return suppressed && !release;
        }

        updatePointer();
        boolean inUi=inside();

        // Esc / panel key always close the sidebar (both inside and outside).
        if(!release && (keyCode==InputUtil.GLFW_KEY_ESCAPE || SU2MCClient.isPanelKey(event))) {
            INPUT.suppressKey(keyCode);
            if(press) close(true);
            return true;
        }

        if(inUi || INPUT.suppressed(keyCode)) {
            // Inside (or key was pressed inside): UI only — never let the game see it.
            boolean uiKey=INPUT.key(keyCode,release);
            if(release) {
                if(!collapsed) panel.keyReleased(event);
                return true;
            }
            if(uiKey && !collapsed) panel.keyPressed(event);
            return true;
        }

        // Outside: game owns the keyboard. Do not cancel — vanilla KeyBinding path runs.
        INPUT.key(keyCode,release);
        if(release && !collapsed) panel.keyReleased(event);
        return false;
    }

    public static boolean character(CharInput event) {
        if(!active()) return false;
        updatePointer();
        if(!inside()) return false; // outside → let chat/vanilla handle if any
        if(!collapsed) panel.charTyped(event);
        return true;
    }

    public static void look(double dx,double dy) {
        var mc=MinecraftClient.getInstance();
        // Camera only when pointer is outside and middle button is held.
        if(!active() || !middleDown || inside() || INPUT.capturesMouse() || mc.player==null) return;
        if(dx==0 && dy==0) return;
        double f=mc.options.getMouseSensitivity().getValue()*0.6+0.2, sensitivity=f*f*f*8.0;
        mc.player.changeLookDirection(
            dx*sensitivity*(mc.options.getInvertMouseX().getValue()?-1:1),
            dy*sensitivity*(mc.options.getInvertMouseY().getValue()?-1:1));
    }
}
