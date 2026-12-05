package dev.wittle.popupcloser.core;

import java.util.ArrayList;
import java.util.List;

/** Snapshot of one accessibility node. {@code key} lets the Android side find the live node again. */
public final class NodeSnap {
    public static final class Action {
        public final int id;
        public final String label;
        public Action(int id, String label) { this.id = id; this.label = label; }
    }

    public int key = -1;
    public int parentKey = -1;
    public int windowId = -1;
    public String pkg = "";
    public String viewId = "";
    public String text = "";
    public String desc = "";
    public String className = "";
    public boolean clickable;
    public boolean visible = true;
    public Box bounds = new Box(0, 0, 0, 0);
    public final List<Action> actions = new ArrayList<>();

    public NodeSnap() {}

    /** Convenience constructor for tests. */
    public static NodeSnap of(String viewId, String desc, String text, Box bounds, boolean clickable) {
        NodeSnap n = new NodeSnap();
        n.viewId = viewId == null ? "" : viewId;
        n.desc = desc == null ? "" : desc;
        n.text = text == null ? "" : text;
        n.bounds = bounds;
        n.clickable = clickable;
        return n;
    }

    public NodeSnap withAction(int id, String label) {
        actions.add(new Action(id, label));
        return this;
    }

    /** Part of the view id after ":id/", or the whole id if there is no such part. */
    public String idName() {
        int i = viewId.indexOf(":id/");
        return i >= 0 ? viewId.substring(i + 4) : viewId;
    }

    /** Package part of the view id before ":id/", or "" if none. */
    public String idPackage() {
        int i = viewId.indexOf(":id/");
        return i >= 0 ? viewId.substring(0, i) : "";
    }

    @Override public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append(className.isEmpty() ? "?" : className.substring(className.lastIndexOf('.') + 1));
        if (!viewId.isEmpty()) sb.append(" id=").append(viewId);
        if (!desc.isEmpty()) sb.append(" desc=\"").append(desc).append('"');
        if (!text.isEmpty()) sb.append(" text=\"").append(text.length() > 60 ? text.substring(0, 60) + "…" : text).append('"');
        if (clickable) sb.append(" CLICKABLE");
        if (!visible) sb.append(" invisible");
        sb.append(' ').append(bounds);
        for (Action a : actions) sb.append(" action(").append(a.id).append(':').append(a.label).append(')');
        return sb.toString();
    }
}
