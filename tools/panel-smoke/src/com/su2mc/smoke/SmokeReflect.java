package com.su2mc.smoke;

import com.su2mc.SyncBridge;
import com.su2mc.UndoEngine;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** GameTest helpers after SyncBridge Phase-1 UndoEngine extraction. */
public final class SmokeReflect {
    private SmokeReflect() {}

    public static UndoEngine undo(SyncBridge bridge) {
        try {
            Field f = SyncBridge.class.getDeclaredField("undo");
            f.setAccessible(true);
            return (UndoEngine) f.get(bridge);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    public static Field undoField(String name) {
        try {
            Field f = UndoEngine.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    public static Method undoMethod(String name, Class<?>... params) {
        try {
            Method m = UndoEngine.class.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    public static Object getUndo(SyncBridge bridge, String field) {
        try {
            return undoField(field).get(undo(bridge));
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    }

    public static void setUndo(SyncBridge bridge, String field, Object value) {
        try {
            undoField(field).set(undo(bridge), value);
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    }

    /** Resolve a field on SyncBridge, falling back to UndoEngine. */
    public static Field field(String name) {
        try {
            Field f = SyncBridge.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException e) {
            return undoField(name);
        }
    }

    public static void setField(SyncBridge bridge, String name, Object value) {
        try {
            Field f = field(name);
            Object target = f.getDeclaringClass() == UndoEngine.class ? undo(bridge) : bridge;
            f.set(target, value);
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    }

    public static Object getField(SyncBridge bridge, String name) {
        try {
            Field f = field(name);
            Object target = f.getDeclaringClass() == UndoEngine.class ? undo(bridge) : bridge;
            return f.get(target);
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    }
}
