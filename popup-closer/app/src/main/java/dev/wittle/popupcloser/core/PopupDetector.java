package dev.wittle.popupcloser.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Decides which windows are pop-up view (freeform) windows and which on-screen control closes them.
 *
 * <p>Two stages, so the service only walks the node trees it needs:
 * <ol>
 *   <li>{@link #floatingWindows}: geometry only. An application window that fills neither the screen width nor
 *       its height, is not picture-in-picture, and is not a split-screen tile.</li>
 *   <li>{@link #analyze}: looks at nodes in that window and in system windows around its top edge (where the
 *       pop-up bar lives) for caption evidence, the close (X) control and the bar/handle that reveals it.</li>
 * </ol>
 * Geometry alone cannot tell a pop-up from a dialog, so nothing is acted on without caption evidence.
 */
public final class PopupDetector {
    private PopupDetector() {}

    /** Packages whose small windows are almost always dialogs over another app, never pop-ups the user opened. */
    public static final Set<String> DIALOG_HOST_PACKAGES = new HashSet<>(Arrays.asList(
            "android", "com.android.systemui", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "com.android.packageinstaller",
            "com.google.android.packageinstaller", "com.samsung.android.packageinstaller",
            "com.google.android.gms", "com.android.intentresolver", "com.android.credentialmanager",
            "com.samsung.android.biometrics.app.setting", "com.android.settings.intelligence"));

    public static final class Target {
        public final NodeSnap node;
        /** Non-null when the control should be triggered through a custom accessibility action. */
        public final NodeSnap.Action action;
        public final int tapX, tapY;
        public final int score;

        Target(NodeSnap node, NodeSnap.Action action, int tapX, int tapY, int score) {
            this.node = node; this.action = action; this.tapX = tapX; this.tapY = tapY; this.score = score;
        }

        @Override public String toString() {
            return node + (action != null ? " via action " + action.id + ":" + action.label : "")
                    + " tap@" + tapX + "," + tapY + " score=" + score;
        }
    }

    public static final class Analysis {
        public WinSnap win;
        public Target close;
        public Target handle;
        public boolean strongEvidence;
        public boolean weakEvidence;
        /** A small system window sitting on the top edge of this window, like a pop-up bar (labels unknown). */
        public WinSnap captionWindow;
        public boolean excludedPackage;
        public boolean sameAppDialog;
        public final List<String> evidence = new ArrayList<>();

        /** True when it is safe to try closing this window. */
        public boolean actionable() {
            return strongEvidence || ((weakEvidence || captionWindow != null) && !excludedPackage && !sameAppDialog);
        }

        @Override public String toString() {
            return "analysis " + win + "\n  actionable=" + actionable() + " strong=" + strongEvidence + " weak="
                    + weakEvidence + " captionWindow=" + (captionWindow == null ? "none" : "win#" + captionWindow.id)
                    + " excludedPkg=" + excludedPackage + " sameAppDialog=" + sameAppDialog
                    + "\n  evidence=" + evidence + "\n  close=" + close + "\n  handle=" + handle;
        }
    }

    // ---------------------------------------------------------------- stage 1: geometry

    public static List<WinSnap> floatingWindows(List<WinSnap> all, Screen s) {
        List<WinSnap> apps = new ArrayList<>();
        List<WinSnap> dividers = new ArrayList<>();
        for (WinSnap w : all) {
            if (w.bounds.isEmpty()) continue;
            if (w.type == WinSnap.TYPE_APPLICATION) apps.add(w);
            else if (w.type == WinSnap.TYPE_SPLIT_SCREEN_DIVIDER) dividers.add(w);
        }
        // Windows that cover nearly the whole screen show where system bars sit; learn their offsets.
        for (WinSnap w : apps) {
            if (w.bounds.w() >= s.w * 0.85 && w.bounds.h() >= s.h * 0.85) s.learnFrom(w.bounds);
        }
        List<WinSnap> out = new ArrayList<>();
        for (WinSnap w : apps) {
            if (isFloating(w, apps, dividers, s)) out.add(w);
        }
        // Top-most first.
        out.sort((a, b) -> Integer.compare(b.layer, a.layer));
        return out;
    }

    static boolean isFloating(WinSnap w, List<WinSnap> apps, List<WinSnap> dividers, Screen s) {
        if (w.pip) return false;
        Box b = w.bounds;
        if (b.w() < s.dp(64) || b.h() < s.dp(64)) return false;
        boolean fillW = s.touchesLeft(b) && s.touchesRight(b);
        boolean fillH = s.touchesTop(b) && s.touchesBottom(b);
        if (fillW || fillH) return false; // full screen, split-screen tile, or full-width sheet
        for (WinSnap d : dividers) if (abuts(b, d.bounds, s.dp(24))) return false;
        for (WinSnap o : apps) {
            if (o == w || o.pip) continue;
            if (abuts(b, o.bounds, s.dp(24)) && !o.bounds.intersects(b)) return false; // multi-split tile
        }
        return true;
    }

    /** True if an edge of {@code a} lies along an edge of {@code o} (side by side, not overlapping). */
    static boolean abuts(Box a, Box o, int tol) {
        int minH = Math.min(a.h(), o.h());
        int minW = Math.min(a.w(), o.w());
        boolean sideBySide = (Math.abs(a.r - o.l) <= tol || Math.abs(a.l - o.r) <= tol)
                && a.overlapY(o) >= minH / 2;
        boolean stacked = (Math.abs(a.b - o.t) <= tol || Math.abs(a.t - o.b) <= tol)
                && a.overlapX(o) >= minW / 2;
        return sideBySide || stacked;
    }

    /**
     * True while the notification shade, lock screen or a similar large system surface is on top.
     * Nothing should be clicked then: the close button might be hidden and the shade has its own "Close" actions.
     */
    public static boolean screenBusy(List<WinSnap> all, Screen s) {
        return busyWindow(all, s) != null;
    }

    /** The large system window making the screen busy, or null. */
    public static WinSnap busyWindow(List<WinSnap> all, Screen s) {
        for (WinSnap w : all) {
            if (w.type == WinSnap.TYPE_SYSTEM && w.bounds.area() >= s.area() / 2) return w;
        }
        return null;
    }

    // ---------------------------------------------------------------- stage 2: nodes

    /** Region around the top edge of the window where a pop-up bar, handle or its revealed buttons appear. */
    public static Box captionBand(WinSnap w, Screen s) {
        return new Box(w.bounds.l - s.dp(16), w.bounds.t - s.dp(72), w.bounds.r + s.dp(16), w.bounds.t + s.dp(72));
    }

    /** Wider region used for system-owned windows (a revealed button menu may drop further below the bar). */
    public static Box wideCaptionBand(WinSnap w, Screen s) {
        return new Box(w.bounds.l - s.dp(24), w.bounds.t - s.dp(120), w.bounds.r + s.dp(24), w.bounds.t + s.dp(160));
    }

    /** Non-application windows whose nodes may hold this pop-up's caption controls. */
    public static boolean shouldInspectForCaption(WinSnap other, WinSnap floating, Screen s) {
        if (other.id == floating.id) return true;
        if (other.type == WinSnap.TYPE_ACCESSIBILITY_OVERLAY || other.type == WinSnap.TYPE_INPUT_METHOD
                || other.type == WinSnap.TYPE_MAGNIFICATION_OVERLAY) return false;
        if (other.bounds.area() >= s.area() / 2) return false;
        // System-server dialogs ("X isn't responding": Close app / Wait) are never caption bars.
        if (other.pkg.equals("android") && other.bounds.h() > s.dp(160)) return false;
        boolean systemish = other.type == WinSnap.TYPE_SYSTEM
                || (other.type == WinSnap.TYPE_APPLICATION && (other.pkg.equals("android")
                || other.pkg.equals("com.android.systemui")));
        return systemish && other.bounds.intersects(wideCaptionBand(floating, s));
    }

    public static Analysis analyze(WinSnap f, List<WinSnap> all, Screen s) {
        Analysis a = new Analysis();
        a.win = f;
        a.excludedPackage = DIALOG_HOST_PACKAGES.contains(f.pkg);
        for (WinSnap o : all) {
            if (o.id == f.id || o.type != WinSnap.TYPE_APPLICATION || o.pip) continue;
            if (o.pkg.equals(f.pkg) && o.bounds.area() > f.bounds.area()
                    && o.bounds.contains(f.bounds.cx(), f.bounds.cy())) {
                a.sameAppDialog = true;
            }
        }
        Box ownBand = captionBand(f, s);
        Box sysBand = wideCaptionBand(f, s);
        Target bestClose = null, bestHandle = null;
        for (WinSnap w : all) {
            boolean own = w.id == f.id;
            if (!own && !shouldInspectForCaption(w, f, s)) continue;
            Box band = own ? ownBand : sysBand;
            for (NodeSnap n : w.nodes) {
                if (!n.visible || n.bounds.isEmpty()) continue;
                boolean inBand = band.contains(n.bounds.cx(), n.bounds.cy());
                boolean topInBand = n.bounds.t >= band.t && n.bounds.t <= band.b
                        && n.bounds.overlapX(f.bounds) > 0;

                // ---- evidence that this is a pop-up/freeform window
                if ((inBand || topInBand) && Labels.isCaptionControlId(n)) {
                    a.strongEvidence = true; a.evidence.add("caption-control-id " + n.viewId);
                }
                if (topInBand && Labels.isCaptionId(n)) {
                    a.strongEvidence = true; a.evidence.add("caption-id " + n.viewId);
                }
                // The caption container of an AOSP-style pop-up describes itself ("YouTube app in Pop-up window").
                if ((own || topInBand) && Labels.isCaptionDesc(n.desc)) {
                    a.strongEvidence = true; a.evidence.add("caption-desc \"" + n.desc + "\"");
                }

                // ---- close control
                NodeSnap.Action act = Labels.closeAction(n);
                // System-drawn captions may name the app: "Close Settings", "Close YouTube".
                boolean closeLike = Labels.looksLikeClose(n)
                        || (!own && (Labels.isCloseAppLabel(n.desc) || Labels.isCloseAppLabel(n.text)));
                if ((closeLike && inBand) || (act != null && (inBand || topInBand))) {
                    int score = 0;
                    if (Labels.isSystemCloseId(n)) score += 8;
                    else if (Labels.isCloseId(n)) score += 3;
                    if (Labels.isCloseLabel(n.desc) || Labels.isCloseAppLabel(n.desc)) score += 4;
                    if (Labels.isCloseLabel(n.text)) score += 3;
                    if (!own) score += 2;
                    if (act != null) score += 5;
                    if (Labels.isSystemCloseId(n) || !own) {
                        a.strongEvidence = true; a.evidence.add("system-close " + n.viewId + " in win#" + w.id);
                    } else {
                        a.weakEvidence = true; a.evidence.add("close-label \"" + n.desc + n.text + "\"");
                    }
                    Target t = new Target(n, act, n.bounds.cx(), n.bounds.cy(), score);
                    if (better(t, bestClose)) bestClose = t;
                }

                // ---- bar / handle that reveals the buttons
                boolean handleLike = Labels.isCaptionId(n) || Labels.isCaptionDesc(n.desc);
                if (handleLike && topInBand && !closeLike) {
                    boolean small = n.bounds.h() <= s.dp(80);
                    int score = (Labels.isCaptionId(n) ? 3 : 0) + (Labels.isCaptionDesc(n.desc) ? 3 : 0)
                            + (n.clickable ? 1 : 0) + (small ? 2 : 0);
                    int x, y;
                    if (small) {
                        x = n.bounds.cx(); y = n.bounds.cy();
                    } else {
                        // A container spanning the whole window: tap just inside its top edge, centred on the window.
                        x = (Math.max(n.bounds.l, f.bounds.l) + Math.min(n.bounds.r, f.bounds.r)) / 2;
                        y = Math.max(n.bounds.t, f.bounds.t) + s.dp(8);
                    }
                    Target t = new Target(n, null, x, y, score);
                    if (better(t, bestHandle)) bestHandle = t;
                }
            }
        }
        a.captionWindow = captionWindow(f, all, s);
        if (a.captionWindow != null) {
            a.evidence.add("caption-window win#" + a.captionWindow.id + " " + a.captionWindow.bounds);
            if (bestHandle == null && bestClose == null) {
                // Unlabelled bar: tap its middle to reveal the buttons.
                NodeSnap target = null;
                for (NodeSnap n : a.captionWindow.nodes) {
                    if (!n.visible || n.bounds.isEmpty() || !n.clickable) continue;
                    if (target == null || Math.abs(n.bounds.cx() - a.captionWindow.bounds.cx())
                            < Math.abs(target.bounds.cx() - a.captionWindow.bounds.cx())) target = n;
                }
                if (target == null) {
                    target = new NodeSnap();
                    target.windowId = a.captionWindow.id;
                    target.bounds = a.captionWindow.bounds;
                    target.className = "(caption window)";
                }
                bestHandle = new Target(target, null, target.bounds.cx(), target.bounds.cy(), 1);
            }
        }
        a.close = bestClose;
        a.handle = bestHandle;
        return a;
    }

    /**
     * A system-owned window no wider than this window, at most ~96dp tall, sitting on its top edge. That is how a
     * pop-up bar drawn by SystemUI looks, even when its controls carry no recognisable label.
     */
    public static WinSnap captionWindow(WinSnap f, List<WinSnap> all, Screen s) {
        WinSnap best = null;
        for (WinSnap o : all) {
            if (o.id == f.id || o.bounds.isEmpty()) continue;
            boolean systemish = o.type == WinSnap.TYPE_SYSTEM
                    || (o.type == WinSnap.TYPE_APPLICATION && (o.pkg.equals("android")
                    || o.pkg.equals("com.android.systemui")));
            if (!systemish) continue;
            Box b = o.bounds, fb = f.bounds;
            if (b.h() > s.dp(96) || b.w() < s.dp(24)) continue;
            if (b.l < fb.l - s.dp(16) || b.r > fb.r + s.dp(16)) continue;
            if (b.b < fb.t - s.dp(48) || b.t > fb.t + s.dp(48)) continue;
            if (best == null || b.w() > best.bounds.w()) best = o;
        }
        return best;
    }

    private static boolean better(Target t, Target best) {
        if (best == null) return true;
        if (t.score != best.score) return t.score > best.score;
        return t.tapX > best.tapX; // the X is conventionally the right-most control
    }
}
