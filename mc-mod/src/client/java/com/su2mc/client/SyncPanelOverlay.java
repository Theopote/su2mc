package com.su2mc.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.Click;
import net.minecraft.client.input.KeyInput;
import net.minecraft.client.input.CharInput;
import net.minecraft.client.input.MouseInput;
import net.minecraft.client.util.InputUtil;
import org.lwjgl.glfw.GLFW;

/**
 * HUD sidebar lifecycle + FormaCraft-style input helpers used by {@code MouseHandlerMixin}.
 * <p>
 * Cursor policy (FormaCraft {@code FormacraftUIState}): never call {@code Mouse.unlockCursor}
 * / {@code lockCursor} while open — only switch GLFW cursor mode. Vanilla {@code cursorLocked}
 * stays true; free-look is blocked by zeroing deltas in the mouse mixin.
 */
public final class SyncPanelOverlay {
    private static final PanelInputState INPUT=new PanelInputState();
    private static SyncScreen panel;
    /** Same role as FormaCraft {@code FormacraftUIState.isOpen}. */
    private static boolean open;
    private static boolean collapsed, previousPause, wasActive;
    private static double mouseX, mouseY;
    /** In-HUD confirm; never uses {@code setScreen} (avoids cursor/input deadlock). */
    private static PanelConfirm pendingConfirm;

    private SyncPanelOverlay() {}

    public static boolean isOpen() { return open; }
    public static boolean hasPendingConfirm() { return pendingConfirm != null; }

    public static void showConfirm(String title, String body, String yesLabel, String noLabel,
                                   Runnable onYes, Runnable onNo) {
        if (!open || panel == null) return;
        pendingConfirm = new PanelConfirm(title, body, yesLabel, noLabel, () -> {
            pendingConfirm = null;
            if (onYes != null) onYes.run();
        }, () -> {
            pendingConfirm = null;
            if (onNo != null) onNo.run();
        });
    }

    public static void clearConfirm() { pendingConfirm = null; }

    static PanelConfirm pendingConfirm() { return pendingConfirm; }
    /** Only hide vanilla HUD while the sidebar is visible (including unfocused). */
    public static boolean hidesVanillaHud() { return active(); }
    public static boolean collapsed() { return collapsed; }

    public static double getMouseX() { return mouseX; }
    public static double getMouseY() { return mouseY; }

    /** FormaCraft {@code InputRouter.updateMouse} + enter-panel unpress (prevents sticky WASD). */
    public static void updateMouse(double x,double y) {
        mouseX=x;
        mouseY=y;
        if(!open) return;
        // Entering the panel must release game holds; otherwise a later UI-consumed
        // key release never reaches KeyBinding and the player keeps walking.
        if(INPUT.move(isMouseInsideUI(x,y))) KeyBinding.unpressAll();
    }

    /** Prefer Mouse.scaleX/Y so tooltip hit-tests match widget GUI coordinates. */
    public static void syncMouseFromClient() {
        var mc=MinecraftClient.getInstance();
        if(mc==null) return;
        var window=mc.getWindow();
        updateMouse(mc.mouse.getScaledX(window),mc.mouse.getScaledY(window));
    }

    /** FormaCraft {@code InputRouter.isMouseInsideUI}. */
    public static boolean isMouseInsideUI(double x,double y) {
        if(!open || panel==null) return false;
        if(collapsed) return x>=0 && x<12 && y>=0 && y<MinecraftClient.getInstance().getWindow().getScaledHeight();
        return panel.contains(x,y);
    }

    public static boolean isMouseInsideUI() { return isMouseInsideUI(mouseX,mouseY); }

    public static void collapse() { collapsed=true; INPUT.reset(); KeyBinding.unpressAll(); }
    public static void expand() { collapsed=false; INPUT.reset(); }

    /**
     * Sidebar may stay visible after window focus loss (mouse left the game to use
     * another app). Focus is not required here — see {@link #acceptsInput()}.
     */
    public static boolean active() {
        var mc=MinecraftClient.getInstance();
        return open && mc.player!=null && mc.player.isInCreativeMode() && mc.world!=null
            && mc.currentScreen==null && mc.getOverlay()==null;
    }

    /** True only while the window is focused — mouse/keyboard routing stays paused when unfocused. */
    public static boolean acceptsInput() {
        return active() && MinecraftClient.getInstance().isWindowFocused();
    }

    public static void toggle() { if(open) SU2MCClient.requestClosePanel(true); else open(); }

    public static void open() {
        var mc=MinecraftClient.getInstance();
        if(mc.player==null || mc.currentScreen!=null || mc.getOverlay()!=null) return;
        if(open) return;
        previousPause=mc.options.pauseOnLostFocus;
        mc.options.pauseOnLostFocus=false;
        collapsed=false;
        wasActive=mc.isWindowFocused();
        panel=new SyncScreen();
        open=true;
        pendingConfirm=null;
        resize();
        INPUT.clearAll();
        KeyBinding.unpressAll();
        // FormaCraft: GLFW only — do NOT call unlockCursor.
        updateCursor();
    }

    public static void close(boolean grab) {
        if(!open) return;
        open=false;
        panel=null;
        pendingConfirm=null;
        INPUT.clearAll();
        KeyBinding.unpressAll();
        var mc=MinecraftClient.getInstance();
        mc.options.pauseOnLostFocus=previousPause;
        // FormaCraft: GLFW only on close as well.
        updateCursor();
        if(grab && mc.player!=null && mc.currentScreen==null && mc.getOverlay()==null && mc.isWindowFocused()) {
            // If something previously unlocked the cursor, re-grab for vanilla look.
            if(!mc.mouse.isCursorLocked()) mc.mouse.lockCursor();
        }
    }

    /** FormaCraft {@code FormacraftUIState.updateCursor}. */
    private static void updateCursor() {
        var mc=MinecraftClient.getInstance();
        if(mc==null || mc.currentScreen!=null) return;
        long win=mc.getWindow().getHandle();
        if(open) GLFW.glfwSetInputMode(win,GLFW.GLFW_CURSOR,GLFW.GLFW_CURSOR_NORMAL);
        else GLFW.glfwSetInputMode(win,GLFW.GLFW_CURSOR,GLFW.GLFW_CURSOR_DISABLED);
    }

    /** FormaCraft {@code FormacraftUIState.ensureCursorState}. */
    public static void ensureCursorState() {
        if(!open) return;
        updateCursor();
        MinecraftClient.getInstance().options.pauseOnLostFocus=false;
    }

    private static void resize() {
        if(panel==null) return;
        var mc=MinecraftClient.getInstance();
        var window=mc.getWindow();
        if(panel.width!=window.getScaledWidth() || panel.height!=window.getScaledHeight())
            panel.init(mc,window.getScaledWidth(),window.getScaledHeight());
        else if(panel.width==0) panel.init(mc,window.getScaledWidth(),window.getScaledHeight());
    }

    public static void tick() {
        if(!open) return;
        var mc=MinecraftClient.getInstance();
        // Close for any non-active condition (screen/overlay/survival/etc.) so mixins
        // never keep stealing Escape/mouse from Axiom and other mods.
        if(mc.player==null || mc.world==null || mc.currentScreen!=null || mc.getOverlay()!=null
                || !mc.player.isInCreativeMode()) {
            close(false);
            return;
        }
        ensureCursorState();
        // Keep the panel on screen when the mouse leaves Minecraft; only pause input.
        if(!mc.isWindowFocused()) {
            if(wasActive) { INPUT.reset(); KeyBinding.unpressAll(); if(panel!=null) panel.blur(); }
            wasActive=false;
            resize();
            if(panel!=null) panel.tick();
            return;
        }
        if(!wasActive) INPUT.reset();
        wasActive=true;
        resize();
        if(panel!=null) panel.tick();
    }

    public static void render(DrawContext g,float delta) {
        // Render even when the window is unfocused so leaving the game does not hide the UI.
        if(!active() || panel==null) return;
        resize();
        if(acceptsInput()) syncMouseFromClient();
        if(collapsed) {
            int h=mcHeight();
            g.fill(0,0,12,h,0xED203B39);
            g.drawText(MinecraftClient.getInstance().textRenderer,">",3,h/2,0xFF8DE2C5,false);
        } else panel.render(g,(int)mouseX,(int)mouseY,delta);
    }

    private static int mcHeight() {
        return MinecraftClient.getInstance().getWindow().getScaledHeight();
    }

    /**
     * FormaCraft {@code InputRouter.onMouseClick}.
     * Only press (action==1) can be consumed; releases return false and are handled by {@link #onMouseReleased}.
     */
    public static boolean onMouseClick(double x,double y,int button,int action) {
        updateMouse(x,y);
        if(!acceptsInput() || panel==null) return false;

        // updateMouse already ran INPUT.move / unpressAll for enter-panel.
        boolean inside=isMouseInsideUI(x,y);

        // FormaCraft: only handle presses here.
        if(action!=1) return false;

        if(collapsed) {
            if(inside && button==0) { expand(); return true; }
            return inside;
        }

        if(!inside) {
            if(pendingConfirm!=null) return true; // block world clicks while confirm is open
            INPUT.button(button,true); // world ownership
            return false;
        }

        INPUT.button(button,true); // ui ownership (for drag)
        panel.mouseClicked(new Click(x,y,new MouseInput(button,0)),false);
        return true;
    }

    public static void onMouseReleased(double x,double y,int button) {
        updateMouse(x,y);
        boolean wasUi=INPUT.draggingUi(button);
        INPUT.button(button,false);
        if(panel==null || collapsed) return;
        if(wasUi || isMouseInsideUI(x,y))
            panel.mouseReleased(new Click(x,y,new MouseInput(button,0)));
    }

    /** @return true if a UI drag consumed this move (FormaCraft slider leave-panel behavior). */
    public static boolean onMouseDragged(double x,double y) {
        updateMouse(x,y);
        if(!acceptsInput() || panel==null || collapsed) return false;
        if(!INPUT.draggingUi(InputUtil.GLFW_MOUSE_BUTTON_LEFT)) return false;
        panel.mouseDragged(new Click(x,y,new MouseInput(InputUtil.GLFW_MOUSE_BUTTON_LEFT,0)),0,0);
        return true;
    }

    public static void onMouseScroll(double x,double y,double horizontal,double vertical) {
        updateMouse(x,y);
        if(!acceptsInput() || panel==null || collapsed) return;
        panel.mouseScrolled(x,y,horizontal,vertical);
    }

    public static boolean key(KeyInput event,int action) {
        int keyCode=event.key();
        boolean release=action==GLFW.GLFW_RELEASE;
        boolean press=action==GLFW.GLFW_PRESS;

        // Panel closed: fully inert except optional creative-only toggle on our key.
        // Never keep suppressed Escape/WASD that would block other mods' UIs.
        if(!open) {
            INPUT.clearAll();
            var mc=MinecraftClient.getInstance();
            if(!SU2MCClient.isPanelKey(event) || mc.currentScreen!=null || mc.getOverlay()!=null || mc.player==null)
                return false;
            if(press) {
                if(!mc.player.isInCreativeMode())
                    mc.inGameHud.setOverlayMessage(net.minecraft.text.Text.literal("SU2MC 仅支持创造模式。"),false);
                else open();
            }
            // Consume only our panel key so conflicting binds do not double-fire; all other keys pass.
            return true;
        }

        if(!active()) {
            // Open but not viable (screen/survival/etc.) — force close and pass input through.
            close(false);
            return false;
        }

        // Window unfocused: keep the sidebar visible, do not steal keys.
        if(!acceptsInput()) return false;

        updateMouse(mouseX,mouseY);
        if(!isMouseInsideUI() && press && INPUT.suppressed(keyCode)) {
            INPUT.releaseSuppression(keyCode);
        }

        if(!release && (keyCode==InputUtil.GLFW_KEY_ESCAPE || SU2MCClient.isPanelKey(event))) {
            INPUT.suppressKey(keyCode);
            if(press) {
                if(pendingConfirm!=null) clearConfirm();
                else SU2MCClient.requestClosePanel(true);
            }
            return true;
        }

        if(isMouseInsideUI() || INPUT.suppressed(keyCode)) {
            boolean uiKey=INPUT.key(keyCode,release);
            if(release) {
                // Even when cancelling vanilla, clear the binding so movement cannot stick.
                clearKeyBinding(keyCode);
                if(!collapsed && panel!=null) panel.keyReleased(event);
                return true;
            }
            if(uiKey && !collapsed && panel!=null) panel.keyPressed(event);
            return true;
        }

        INPUT.key(keyCode,release);
        if(release && !collapsed && panel!=null) panel.keyReleased(event);
        return false;
    }

    private static void setKeyBinding(int keyCode,boolean pressed) {
        KeyBinding.setKeyPressed(InputUtil.Type.KEYSYM.createFromCode(keyCode),pressed);
    }

    private static void clearKeyBinding(int keyCode) {
        setKeyBinding(keyCode,false);
    }

    public static boolean character(CharInput event) {
        if(!acceptsInput()) return false;
        if(!isMouseInsideUI()) return false;
        if(!collapsed && panel!=null) panel.charTyped(event);
        return true;
    }
}
