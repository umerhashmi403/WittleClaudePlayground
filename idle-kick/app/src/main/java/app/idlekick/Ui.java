package app.idlekick;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Tiny helpers so the screens can be built in code without layout files. */
final class Ui {
    static final int GOOD = 0xFF43A047, BAD = 0xFFE53935, MUTED = 0xFF8A8A8A;

    static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics());
    }

    static TextView text(Context c, CharSequence s, float sp) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        return t;
    }

    static TextView heading(Context c, String s) {
        TextView t = text(c, s, 13);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setAllCaps(true);
        t.setLetterSpacing(0.06f);
        t.setTextColor(MUTED);
        t.setPadding(0, dp(c, 22), 0, dp(c, 8));
        return t;
    }

    static final long[] UNIT_MS = {60_000L, 3_600_000L, 86_400_000L};
    static final long MAX_ADD_MS = 366L * 86_400_000L;

    /** minutes / hours / days picker; hours selected. Index matches UNIT_MS. */
    static android.widget.Spinner unitSpinner(Context c) {
        android.widget.Spinner s = new android.widget.Spinner(c);
        android.widget.ArrayAdapter<String> a = new android.widget.ArrayAdapter<>(c,
                android.R.layout.simple_spinner_item, new String[]{"minutes", "hours", "days"});
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(a);
        s.setSelection(1);
        return s;
    }

    static android.widget.EditText number(Context c, String def) {
        android.widget.EditText e = new android.widget.EditText(c);
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        e.setText(def);
        e.setSingleLine(true);
        e.setGravity(android.view.Gravity.CENTER);
        e.setMinWidth(dp(c, 80));
        return e;
    }

    static android.widget.Button flatButton(Context c, String text) {
        android.widget.Button b = new android.widget.Button(c, null,
                android.R.attr.borderlessButtonStyle);
        b.setText(text);
        b.setAllCaps(false);
        return b;
    }

    static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        int p = dp(c, 14);
        l.setPadding(p, p, p, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(c, 14));
        bg.setColor(0x14808080);
        bg.setStroke(dp(c, 1), 0x33808080);
        l.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 10);
        l.setLayoutParams(lp);
        return l;
    }
}
