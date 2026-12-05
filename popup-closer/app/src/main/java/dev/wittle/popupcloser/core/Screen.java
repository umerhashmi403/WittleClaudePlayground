package dev.wittle.popupcloser.core;

import java.util.Arrays;

/**
 * Screen geometry plus, for each side, the pixel offsets at which a full-screen or split-screen window
 * edge may legitimately sit (0, status bar, navigation bar, display cutout...).
 */
public final class Screen {
    public final int w, h;
    public final float density;
    private int[] left = {0}, top = {0}, right = {0}, bottom = {0};

    public Screen(int w, int h, float density) {
        this.w = w; this.h = h; this.density = density;
    }

    public Screen insets(int[] left, int[] top, int[] right, int[] bottom) {
        this.left = withZero(left); this.top = withZero(top);
        this.right = withZero(right); this.bottom = withZero(bottom);
        return this;
    }

    /** Adds the offsets of a window that is known to be full screen (e.g. the launcher or a full-screen app). */
    public Screen learnFrom(Box fullscreen) {
        left = add(left, fullscreen.l);
        top = add(top, fullscreen.t);
        right = add(right, w - fullscreen.r);
        bottom = add(bottom, h - fullscreen.b);
        return this;
    }

    public int dp(float v) { return Math.round(v * density); }

    public long area() { return (long) w * h; }

    private boolean at(int dist, int[] allowed) {
        if (dist <= 0) return true; // on or past the edge
        int tol = dp(6);
        for (int a : allowed) if (Math.abs(dist - a) <= tol) return true;
        return false;
    }

    public boolean touchesLeft(Box b) { return at(b.l, left); }
    public boolean touchesTop(Box b) { return at(b.t, top); }
    public boolean touchesRight(Box b) { return at(w - b.r, right); }
    public boolean touchesBottom(Box b) { return at(h - b.b, bottom); }

    public int edgesTouched(Box b) {
        return (touchesLeft(b) ? 1 : 0) + (touchesTop(b) ? 1 : 0) + (touchesRight(b) ? 1 : 0) + (touchesBottom(b) ? 1 : 0);
    }

    private static int[] withZero(int[] a) {
        if (a == null) return new int[]{0};
        return add(a, 0);
    }

    private static int[] add(int[] a, int v) {
        if (v < 0) return a;
        for (int x : a) if (x == v) return a;
        int[] n = Arrays.copyOf(a, a.length + 1);
        n[a.length] = v;
        return n;
    }

    @Override public String toString() {
        return "screen " + w + "x" + h + " d=" + density + " insets L" + Arrays.toString(left) + " T" + Arrays.toString(top)
                + " R" + Arrays.toString(right) + " B" + Arrays.toString(bottom);
    }
}
