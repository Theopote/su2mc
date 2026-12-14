package com.su2mc.smoke;

import com.su2mc.BatchEngine;
import com.su2mc.SyncBridge;
import com.su2mc.UndoEngine;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** GameTest helpers after SyncBridge UndoEngine / BatchEngine extraction. */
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

    public static BatchEngine batch(SyncBridge bridge) {
        try {
            Field f = SyncBridge.class.getDeclaredField("batchEngine");
            f.setAccessible(true);
            return (BatchEngine) f.get(bridge);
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

    public static Field batchField(String name) {
        try {
            Field f = BatchEngine.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    public static Method batchMethod(String name, Class<?>... params) {
        try {
            Method m = BatchEngine.class.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    /** Resolve a field on SyncBridge, falling back to UndoEngine then BatchEngine. */
    public static Field field(String name) {
        try {
            Field f = SyncBridge.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException e) {
            try {
                return undoField(name);
            } catch (RuntimeException undoMiss) {
                return batchField(name);
            }
        }
    }

    private static Object targetFor(SyncBridge bridge, Field f) {
        Class<?> decl = f.getDeclaringClass();
        if (decl == UndoEngine.class) return undo(bridge);
        if (decl == BatchEngine.class) return batch(bridge);
        return bridge;
    }

    public static void setField(SyncBridge bridge, String name, Object value) {
        try {
            Field f = field(name);
            f.set(targetFor(bridge, f), value);
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    }

    public static Object getField(SyncBridge bridge, String name) {
        try {
            Field f = field(name);
            return f.get(targetFor(bridge, f));
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    }
}
