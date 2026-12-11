package dev.studyfirst;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

final class Views {
    static final int INK = 0xff153633, MUTED = 0xff526966, TEAL = 0xff06675d,
            PALE = 0xffd9ede1, PAPER = 0xffffffff, WARN = 0xff9c4226;
    private final Activity host;
    private final ScrollView scroll;
    final LinearLayout page;

    Views(Activity host) {
        this.host = host;
        scroll = new ScrollView(host);
        scroll.setFillViewport(true);
        if (Build.VERSION.SDK_INT >= 35) {
            scroll.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        page = column();
        page.setPadding(dp(22), dp(18), dp(22), dp(24));
        scroll.addView(page, new ScrollView.LayoutParams(-1, -2));
        host.setContentView(scroll);
    }

    int dp(int value) { return Math.round(value * host.getResources().getDisplayMetrics().density); }

    LinearLayout column() {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    LinearLayout row(LinearLayout parent, int gap) {
        LinearLayout box = new LinearLayout(host);
        box.setGravity(Gravity.CENTER_VERTICAL);
        add(parent, box, gap);
        return box;
    }

    void add(LinearLayout parent, View child, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(gap);
        if (parent.getOrientation() == LinearLayout.HORIZONTAL) {
            params.width = 0;
            params.weight = 1;
            if (parent.getChildCount() != 0) params.setMarginStart(dp(7));
        }
        parent.addView(child, params);
    }

    GradientDrawable shape(int fill, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radius));
        return g;
    }

    LinearLayout panel(int color, int gap) {
        LinearLayout box = column();
        box.setPadding(dp(18), dp(17), dp(18), dp(18));
        box.setBackground(shape(color, 22));
        add(page, box, gap);
        return box;
    }

    TextView text(LinearLayout parent, CharSequence value, int size, int color, boolean bold, int gap) {
        TextView t = new TextView(host);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        t.setLineSpacing(dp(2), 1f);
        add(parent, t, gap);
        return t;
    }

    void caption(LinearLayout parent, String value, int color, int gap) {
        text(parent, value, 12, color, true, gap).setLetterSpacing(0.1f);
    }

    void detail(LinearLayout parent, String value) {
        text(parent, value, 15, MUTED, false, 7);
    }

    Button action(LinearLayout parent, String label, int foreground, int color, int gap, Runnable call) {
        Button b = new Button(host);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextSize(16);
        b.setTextColor(foreground);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(52));
        b.setPadding(dp(8), dp(10), dp(8), dp(10));
        b.setElevation(0);
        b.setStateListAnimator(null);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22000000), shape(color, 16), null));
        b.setOnClickListener(v -> call.run());
        add(parent, b, gap);
        return b;
    }

    Button primary(String label, Runnable call) { return action(page, label, PAPER, TEAL, 16, call); }
    Button secondary(String label, Runnable call) { return action(page, label, TEAL, PALE, 10, call); }

    void header(String status) {
        page.removeAllViews();
        LinearLayout brand = row(page, 0);
        ImageView icon = new ImageView(host);
        icon.setImageResource(R.drawable.stack);
        brand.addView(icon, new LinearLayout.LayoutParams(dp(32), dp(32)));
        text(brand, "Study First", 18, INK, true, 0);
        TextView state = text(brand, status, 12, TEAL, true, 0);
        state.setGravity(Gravity.END);
        scroll.scrollTo(0, 0);
    }

    void title(String value) { text(page, value, 31, INK, true, 23); }
}
