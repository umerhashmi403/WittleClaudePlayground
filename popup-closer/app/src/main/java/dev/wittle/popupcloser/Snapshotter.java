package dev.wittle.popupcloser;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.wittle.popupcloser.core.Box;
import dev.wittle.popupcloser.core.NodeSnap;
import dev.wittle.popupcloser.core.WinSnap;

/** Converts live accessibility windows/nodes into plain snapshots, remembering the live nodes for clicking. */
final class Snapshotter {
    private static final int MAX_NODES_PER_WINDOW = 1500;
    private static final int MAX_DEPTH = 40;

    private final List<AccessibilityNodeInfo> live = new ArrayList<>();
    private final List<Integer> depths = new ArrayList<>();
    private final Map<Integer, AccessibilityNodeInfo> roots = new HashMap<>();
    private final Set<Integer> loaded = new HashSet<>();
    final List<WinSnap> windows = new ArrayList<>();

    Snapshotter(List<AccessibilityWindowInfo> wins) {
        Rect r = new Rect();
        for (AccessibilityWindowInfo wi : wins) {
            WinSnap s = new WinSnap();
            s.id = wi.getId();
            s.type = wi.getType();
            s.layer = wi.getLayer();
            wi.getBoundsInScreen(r);
            s.bounds = new Box(r.left, r.top, r.right, r.bottom);
            s.focused = wi.isFocused();
            s.active = wi.isActive();
            s.pip = wi.isInPictureInPictureMode();
            CharSequence title = wi.getTitle();
            s.title = title == null ? "" : title.toString();
            if (s.type != WinSnap.TYPE_ACCESSIBILITY_OVERLAY) {
                try {
                    AccessibilityNodeInfo root = wi.getRoot();
                    if (root != null) {
                        roots.put(s.id, root);
                        CharSequence p = root.getPackageName();
                        s.pkg = p == null ? "" : p.toString();
                    }
                } catch (RuntimeException ignored) { }
            }
            windows.add(s);
        }
    }

    /** Walks the node tree of the given window (once per snapshot). */
    void loadNodes(WinSnap s) {
        if (!loaded.add(s.id)) return;
        AccessibilityNodeInfo root = roots.get(s.id);
        if (root == null) return;
        ArrayDeque<Object[]> queue = new ArrayDeque<>();
        queue.add(new Object[]{root, -1, 0});
        Rect r = new Rect();
        int count = 0;
        while (!queue.isEmpty() && count < MAX_NODES_PER_WINDOW) {
            Object[] item = queue.poll();
            AccessibilityNodeInfo node = (AccessibilityNodeInfo) item[0];
            int parentKey = (Integer) item[1];
            int depth = (Integer) item[2];
            NodeSnap n = new NodeSnap();
            n.key = live.size();
            live.add(node);
            depths.add(depth);
            n.parentKey = parentKey;
            n.windowId = s.id;
            n.pkg = str(node.getPackageName());
            n.viewId = str(node.getViewIdResourceName());
            n.text = str(node.getText());
            n.desc = str(node.getContentDescription());
            n.className = str(node.getClassName());
            n.clickable = node.isClickable();
            n.visible = node.isVisibleToUser();
            node.getBoundsInScreen(r);
            n.bounds = new Box(r.left, r.top, r.right, r.bottom);
            for (AccessibilityNodeInfo.AccessibilityAction a : node.getActionList()) {
                if (a.getLabel() != null) n.actions.add(new NodeSnap.Action(a.getId(), a.getLabel().toString()));
            }
            s.nodes.add(n);
            count++;
            if (depth >= MAX_DEPTH) continue;
            int cc = node.getChildCount();
            for (int i = 0; i < cc; i++) {
                AccessibilityNodeInfo child;
                try {
                    child = node.getChild(i);
                } catch (RuntimeException e) {
                    child = null;
                }
                if (child != null) queue.add(new Object[]{child, n.key, depth + 1});
            }
        }
    }

    AccessibilityNodeInfo live(NodeSnap n) {
        return n.key >= 0 && n.key < live.size() ? live.get(n.key) : null;
    }

    private static String str(CharSequence cs) { return cs == null ? "" : cs.toString(); }

    /** Human-readable dump of all windows; node trees only for windows that were loaded. */
    String describe() {
        StringBuilder sb = new StringBuilder();
        for (WinSnap w : windows) {
            sb.append(w).append('\n');
            for (NodeSnap n : w.nodes) {
                int depth = n.key >= 0 && n.key < depths.size() ? depths.get(n.key) : 0;
                sb.append("  ");
                for (int i = 0; i < depth; i++) sb.append(". ");
                sb.append(n).append('\n');
            }
        }
        return sb.toString();
    }
}
