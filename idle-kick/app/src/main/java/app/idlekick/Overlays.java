package app.idlekick;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

final class Overlays {

    interface TouchSink {
        void onTouchStart(MotionEvent e);
    }

    /**
     * 1x1 px window that Android notifies (ACTION_OUTSIDE) whenever a touch starts anywhere else.
     * It doesn't block or see what was touched, only that a touch started.
     */
    static View addWatcher(Context c, WindowManager wm, int type, TouchSink sink) {
        View v = new View(c);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                1, 1, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        v.setOnTouchListener((view, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_OUTSIDE || a == MotionEvent.ACTION_DOWN) sink.onTouchStart(e);
            return false;
        });
        try {
            wm.addView(v, lp);
            return v;
        } catch (Exception e) {
            return null;
        }
    }

    static void remove(WindowManager wm, View v) {
        if (v == null) return;
        try {
            wm.removeView(v);
        } catch (Exception ignored) {
        }
    }

    /** Small non-touchable countdown banner near the top of the screen. */
    static final class Pill {
        private final Context c;
        private final WindowManager wm;
        private final int type;
        private final float alpha;
        private TextView v;

        /**
         * @param alpha keep at 0.8 for app overlays: Android 12+ blocks touches that pass through a
         *              more opaque window from another app.
         */
        Pill(Context c, WindowManager wm, int type, float alpha) {
            this.c = c;
            this.wm = wm;
            this.type = type;
            this.alpha = alpha;
        }

        void show(String text) {
            if (v == null) {
                TextView t = new TextView(c);
                t.setTextColor(Color.WHITE);
                t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                int h = Ui.dp(c, 16), vv = Ui.dp(c, 8);
                t.setPadding(h, vv, h, vv);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xF0202020);
                bg.setCornerRadius(Ui.dp(c, 20));
                t.setBackground(bg);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT);
                lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                lp.y = Ui.dp(c, 56);
                lp.alpha = alpha;
                try {
                    wm.addView(t, lp);
                    v = t;
                } catch (Exception e) {
                    return;
                }
            }
            v.setText(text);
        }

        void hide() {
            if (v != null) {
                remove(wm, v);
                v = null;
            }
        }
    }
}
