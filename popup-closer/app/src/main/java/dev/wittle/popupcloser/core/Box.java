package dev.wittle.popupcloser.core;

/** Immutable screen rectangle (pixels). Plain Java so the detector can be unit-tested on the JVM. */
public final class Box {
    public final int l, t, r, b;

    public Box(int l, int t, int r, int b) {
        this.l = l; this.t = t; this.r = r; this.b = b;
    }

    public int w() { return Math.max(0, r - l); }
    public int h() { return Math.max(0, b - t); }
    public long area() { return (long) w() * h(); }
    public int cx() { return (l + r) / 2; }
    public int cy() { return (t + b) / 2; }
    public boolean isEmpty() { return w() <= 0 || h() <= 0; }

    public boolean contains(int x, int y) { return x >= l && x < r && y >= t && y < b; }

    public boolean intersects(Box o) {
        return l < o.r && o.l < r && t < o.b && o.t < b;
    }

    /** Length of the overlap of the horizontal spans. */
    public int overlapX(Box o) { return Math.max(0, Math.min(r, o.r) - Math.max(l, o.l)); }
    /** Length of the overlap of the vertical spans. */
    public int overlapY(Box o) { return Math.max(0, Math.min(b, o.b) - Math.max(t, o.t)); }

    @Override public boolean equals(Object o) {
        if (!(o instanceof Box)) return false;
        Box x = (Box) o;
        return x.l == l && x.t == t && x.r == r && x.b == b;
    }

    @Override public int hashCode() { return ((l * 31 + t) * 31 + r) * 31 + b; }

    @Override public String toString() { return "[" + l + "," + t + "][" + r + "," + b + "]"; }
}
