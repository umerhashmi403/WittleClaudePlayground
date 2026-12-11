package dev.studyfirst;

import android.app.Activity;
import android.app.TimePickerDialog;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

import static dev.studyfirst.Views.*;

public final class RulesActivity extends Activity {
    private static final ExecutorService HASH = Executors.newSingleThreadExecutor();
    private Plan plan;
    private Views v;
    private EditText percent, pass, again;
    private Button save;
    private CheckBox typed;
    private final CheckBox[] rules = new CheckBox[8], weekdays = new CheckBox[7];
    private int from, to;
    private LinearLayout schedule, password;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        plan = new Plan(this);
        if (!plan.canConfigure()) { finish(); return; }
        v = new Views(this);
        v.header("PLAN");
        v.title("Score & editing");
        LinearLayout score = v.panel(PAPER, 14);
        v.caption(score, "MINIMUM SCORE  ·  0–100%", TEAL, 0);
        percent = field(score, "Percent", InputType.TYPE_CLASS_NUMBER);
        percent.setText(String.valueOf(plan.threshold()));
        typed = check(score, "Require typed answers", plan.typed());
        v.detail(score, "Clear the Anki queue and reach your target. Good and Easy count as correct. You can retry missed cards after the queue clears.");
        v.detail(score, "Typed mode compares short text answers, ignoring case and spacing. Correct answers get Good, misses get Again. Use a deck with simple text backs.");

        LinearLayout access = v.panel(PAPER, 14);
        v.caption(access, "ALLOW DECK EDITING", TEAL, 0);
        v.detail(access, "Any checked row grants access. A + means both conditions must hold. Daily goal includes your score.");
        for (int i : new int[]{1,2,4,3,5,6,7}) {
            rules[i] = check(access, Policy.LABELS[i], (plan.rules() & (1 << i)) != 0);
            rules[i].setOnCheckedChangeListener((b, value) -> sections());
        }
        schedule = v.panel(PAPER, 14);
        v.caption(schedule, "LOCAL EDITING HOURS", TEAL, 0);
        from = plan.start();
        to = plan.end();
        LinearLayout time = v.row(schedule, 10);
        Button start = v.action(time, "From " + clock(from), TEAL, PALE, 0, () -> {});
        Button end = v.action(time, "Until " + clock(to), TEAL, PALE, 0, () -> {});
        start.setOnClickListener(x -> pickTime(true, start));
        end.setOnClickListener(x -> pickTime(false, end));
        String[] names = {"Mon","Tue","Wed","Thu","Fri","Sat","Sun"};
        LinearLayout row = null;
        for (int i = 0; i < 7; i++) {
            if (i % 3 == 0) row = v.row(schedule, 1);
            weekdays[i] = check(row, names[i], (plan.days() & (1 << i)) != 0);
        }
        v.detail(schedule, "Choose the days the window starts. An end earlier than the start continues into the next day.");
        password = v.panel(PAPER, 14);
        v.caption(password, "EDITING PASSWORD", TEAL, 0);
        v.detail(password, "Use at least 8 characters. This is separate from SettingsGate. Sessions last five minutes or until screen off. Changing a protected plan also requires the password.");
        if (!plan.verifier().isEmpty()) v.detail(password, "Leave both fields blank to keep the current password.");
        pass = passwordField(v, password, "New password");
        again = passwordField(v, password, "Repeat password");
        sections();
        v.detail(v.page, "An editing window or password can open the entire AnkiDroid app. Only the daily goal opens your selected apps. Changing an active plan requires both kinds of access.");
        save = v.primary("Save rules", this::save);
        v.secondary("Cancel", this::finish);
    }

    @Override protected void onResume() {
        super.onResume();
        if (!plan.canConfigure()) finish();
    }

    private CheckBox check(LinearLayout parent, String label, boolean checked) {
        CheckBox c = new CheckBox(this);
        c.setText(label);
        c.setTextSize(15);
        c.setTextColor(INK);
        c.setChecked(checked);
        c.setMinHeight(v.dp(46));
        v.add(parent, c, 1);
        return c;
    }

    private EditText field(LinearLayout parent, String hint, int type) {
        EditText e = new EditText(this);
        e.setSingleLine();
        e.setHint(hint);
        e.setInputType(type);
        v.add(parent, e, 6);
        return e;
    }

    static EditText passwordField(Views v, LinearLayout parent, String hint) {
        EditText e = new EditText(parent.getContext());
        e.setSingleLine();
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        e.setHint(hint);
        e.setSaveEnabled(false);
        e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        e.setFilterTouchesWhenObscured(true);
        v.add(parent, e, 8);
        return e;
    }

    static char[] take(EditText e) {
        char[] result = new char[e.length()];
        e.getText().getChars(0, result.length, result, 0);
        e.getText().clear();
        return result;
    }

    private int clauses() {
        int value = 0;
        for (int i = 1; i <= 7; i++) if (rules[i].isChecked()) value |= 1 << i;
        return value;
    }
    private void sections() {
        int flags = clauses();
        schedule.setVisibility(Policy.uses(flags, Policy.WINDOW) ? View.VISIBLE : View.GONE);
        password.setVisibility(Policy.uses(flags, Policy.PASSWORD) ? View.VISIBLE : View.GONE);
    }

    static String clock(int minutes) {
        return String.format(Locale.ROOT, "%02d:%02d", minutes / 60, minutes % 60);
    }
    private void pickTime(boolean start, Button b) {
        int current = start ? from : to;
        new TimePickerDialog(this, (t, h, m) -> {
            int value = h * 60 + m;
            if (start) from = value; else to = value;
            b.setText((start ? "From " : "Until ") + clock(value));
        }, current / 60, current % 60, true).show();
    }

    private void save() {
        if (!plan.canConfigure()) { finish(); return; }
        int target;
        try { target = Integer.parseInt(percent.getText().toString()); }
        catch (NumberFormatException ex) { target = -1; }
        if (target < 0 || target > 100) { error("Enter a score between 0 and 100."); return; }
        int flags = clauses();
        if (flags == 0) { error("Select a way to allow editing."); return; }
        if (Policy.redundant(flags)) { error("Remove overlapping rules. A simpler row already grants that access."); return; }
        int selected = 0;
        for (int i = 0; i < 7; i++) if (weekdays[i].isChecked()) selected |= 1 << i;
        if (Policy.uses(flags, Policy.WINDOW) && (selected == 0 || from == to)) {
            error("Choose at least one day and two different times."); return;
        }
        final int score = target, days = selected, start = from, end = to;
        final boolean auto = typed.isChecked();
        java.util.function.Consumer<String> apply = hash -> {
            if (isFinishing() || isDestroyed()) return;
            if (!plan.saveRules(score, auto, flags, days, start, end, hash)) error("Editing permission expired. No changes saved.");
            finish();
        };
        if (!Policy.uses(flags, Policy.PASSWORD) ||
                (!plan.verifier().isEmpty() && pass.length() == 0 && again.length() == 0)) {
            apply.accept(plan.verifier());
            return;
        }
        char[] a = take(pass), b = take(again);
        boolean valid = a.length >= 8 && Arrays.equals(a, b);
        Arrays.fill(b, (char)0);
        if (!valid) {
            Arrays.fill(a, (char)0);
            error("Enter the same password twice, at least 8 characters.");
            return;
        }
        save.setEnabled(false);
        save.setText("Securing password…");
        HASH.execute(() -> {
            try {
                String hash = Password.create(a);
                runOnUiThread(() -> apply.accept(hash));
            } catch (Exception e) {
                runOnUiThread(() -> { error("Unable to save password."); save.setText("Save rules"); save.setEnabled(true); });
            }
        });
    }
    private void error(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
}
