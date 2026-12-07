package com.su2mc.client;

import java.util.HashSet;
import java.util.Set;

/** Input ownership survives pointer crossings until the matching release. */
public final class PanelInputState {
    private final Set<Integer> uiButtons=new HashSet<>(), worldButtons=new HashSet<>();
    private final Set<Integer> worldKeys=new HashSet<>(), suppressedKeys=new HashSet<>();
    private boolean inside;
    public boolean move(boolean nowInside) {
        boolean entered=nowInside && !inside;
        inside=nowInside;
        if(entered) { worldButtons.clear(); suppressedKeys.addAll(worldKeys); worldKeys.clear(); }
        return entered;
    }
    public boolean key(int key,boolean release) {
        if(release) { suppressedKeys.remove(key); worldKeys.remove(key); return false; }
        if(suppressedKeys.contains(key)) return true;
        if(inside) { suppressedKeys.add(key); return true; }
        worldKeys.add(key); return false;
    }
    public void suppressKey(int key) { suppressedKeys.add(key); }
    public boolean suppressed(int key) { return suppressedKeys.contains(key); }
    public void releaseSuppression(int key) { suppressedKeys.remove(key); }
    public boolean button(int button,boolean press) {
        if(press) {
            if(inside) { uiButtons.add(button); return true; }
            worldButtons.add(button); return false;
        }
        worldButtons.remove(button);
        return uiButtons.remove(button);
    }
    public boolean worldButton(int button) { return worldButtons.contains(button); }
    public boolean draggingUi(int button) { return uiButtons.contains(button); }
    public boolean capturesMouse() { return !uiButtons.isEmpty(); }
    public void reset() {
        suppressedKeys.addAll(worldKeys); worldKeys.clear();
        uiButtons.clear(); worldButtons.clear(); inside=false;
    }

    /** Drop all ownership — used when the panel is closed so other mods keep full input. */
    public void clearAll() {
        suppressedKeys.clear();
        worldKeys.clear();
        uiButtons.clear();
        worldButtons.clear();
        inside=false;
    }
}
