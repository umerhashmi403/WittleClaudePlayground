package dev.wittle.popupcloser.core;

import java.util.ArrayList;
import java.util.List;

/** Snapshot of one AccessibilityWindowInfo. Type values mirror AccessibilityWindowInfo.TYPE_*. */
public final class WinSnap {
    public static final int TYPE_APPLICATION = 1;
    public static final int TYPE_INPUT_METHOD = 2;
    public static final int TYPE_SYSTEM = 3;
    public static final int TYPE_ACCESSIBILITY_OVERLAY = 4;
    public static final int TYPE_SPLIT_SCREEN_DIVIDER = 5;
    public static final int TYPE_MAGNIFICATION_OVERLAY = 6;

    public int id;
    public int type;
    public int layer;
    public String pkg = "";
    public String title = "";
    public Box bounds = new Box(0, 0, 0, 0);
    public boolean focused;
    public boolean active;
    public boolean pip;
    /** Filled only for windows the service chose to inspect. */
    public final List<NodeSnap> nodes = new ArrayList<>();

    public WinSnap() {}

    public static WinSnap app(int id, String pkg, Box bounds) {
        WinSnap w = new WinSnap();
        w.id = id; w.type = TYPE_APPLICATION; w.pkg = pkg; w.bounds = bounds;
        return w;
    }

    public static WinSnap of(int id, int type, String pkg, Box bounds) {
        WinSnap w = new WinSnap();
        w.id = id; w.type = type; w.pkg = pkg; w.bounds = bounds;
        return w;
    }

    public WinSnap add(NodeSnap n) {
        n.windowId = id;
        if (n.pkg.isEmpty()) n.pkg = pkg;
        nodes.add(n);
        return this;
    }

    public static String typeName(int type) {
        switch (type) {
            case TYPE_APPLICATION: return "APP";
            case TYPE_INPUT_METHOD: return "IME";
            case TYPE_SYSTEM: return "SYSTEM";
            case TYPE_ACCESSIBILITY_OVERLAY: return "A11Y_OVERLAY";
            case TYPE_SPLIT_SCREEN_DIVIDER: return "SPLIT_DIVIDER";
            case TYPE_MAGNIFICATION_OVERLAY: return "MAGNIFICATION";
            default: return "TYPE" + type;
        }
    }

    @Override public String toString() {
        return "win#" + id + " " + typeName(type) + " pkg=" + pkg + " title=\"" + title + "\" " + bounds
                + " layer=" + layer + (focused ? " FOCUSED" : "") + (active ? " ACTIVE" : "") + (pip ? " PIP" : "");
    }
}
