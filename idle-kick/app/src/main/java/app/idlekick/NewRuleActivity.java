package app.idlekick;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class NewRuleActivity extends Activity {

    /** If set, the picker adds apps to this running rule instead of creating a new one. */
    static final String EXTRA_RULE = "rule_id";

    private Rules.Rule target;
    private final Set<String> exclude = new HashSet<>();

    private static final class App {
        String pkg, label;
    }

    private final List<App> all = new ArrayList<>();
    private final List<App> shown = new ArrayList<>();
    private final Set<String> picked = new LinkedHashSet<>();
    private final Map<String, Drawable> icons = new HashMap<>();
    private BaseAdapter adapter;
    private EditText search, amount, idle;
    private Spinner unit;
    private TextView pickedText;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        long ruleId = getIntent().getLongExtra(EXTRA_RULE, -1);
        if (ruleId != -1) {
            target = Rules.get(this).find(ruleId);
            if (target == null) {
                toast("That rule has already ended.");
                finish();
                return;
            }
            exclude.addAll(java.util.Arrays.asList(target.pkgs));
            setTitle("Add apps to rule");
        }
        int pad = Ui.dp(this, 16);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, Ui.dp(this, 4), pad, pad);

        search = new EditText(this);
        search.setHint("Search apps");
        search.setSingleLine(true);
        root.addView(search);

        ListView list = new ListView(this);
        adapter = new AppAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> {
            App a = shown.get(pos);
            if (!picked.remove(a.pkg)) picked.add(a.pkg);
            adapter.notifyDataSetChanged();
            updatePicked();
        });
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        pickedText = Ui.text(this, "", 13);
        pickedText.setTextColor(Ui.MUTED);
        pickedText.setPadding(0, Ui.dp(this, 8), 0, 0);
        root.addView(pickedText);

        // Duration row
        LinearLayout durRow = row();
        durRow.addView(label("Lasts"));
        amount = number("1");
        durRow.addView(amount, new LinearLayout.LayoutParams(Ui.dp(this, 90),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        unit = new Spinner(this);
        ArrayAdapter<String> units = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
                new String[]{"minutes", "hours", "days"});
        units.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        unit.setAdapter(units);
        unit.setSelection(1);
        durRow.addView(unit);
        root.addView(durRow);

        // Idle limit row
        LinearLayout idleRow = row();
        idleRow.addView(label("Idle limit"));
        idle = number("30");
        idleRow.addView(idle, new LinearLayout.LayoutParams(Ui.dp(this, 90),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        idleRow.addView(Ui.text(this, "seconds without a touch", 14));
        root.addView(idleRow);

        if (target != null) {
            durRow.setVisibility(View.GONE);
            idleRow.setVisibility(View.GONE);
        }

        Button start = new Button(this);
        start.setText(target != null ? "Add to rule…" : "Start rule…");
        start.setOnClickListener(v -> {
            if (target != null) confirmAdd();
            else confirm();
        });
        root.addView(start, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);

        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b2, int c) { }
            public void onTextChanged(CharSequence s, int a, int b2, int c) { }
            public void afterTextChanged(Editable e) { filter(); }
        });

        updatePicked();
        new Thread(this::loadApps).start();
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, Ui.dp(this, 6), 0, 0);
        return r;
    }

    private TextView label(String s) {
        TextView t = Ui.text(this, s, 15);
        t.setMinWidth(Ui.dp(this, 84));
        return t;
    }

    private EditText number(String def) {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setText(def);
        e.setSingleLine(true);
        e.setGravity(Gravity.CENTER);
        return e;
    }

    private void loadApps() {
        PackageManager pm = getPackageManager();
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> ris = pm.queryIntentActivities(i, 0);
        Set<String> seen = new HashSet<>();
        Set<String> home = Util.homePackages(this);
        List<App> out = new ArrayList<>();
        for (ResolveInfo ri : ris) {
            String p = ri.activityInfo.packageName;
            // Home screen, phone/emergency apps and Idle Kick itself can't be locked.
            if (exclude.contains(p) || home.contains(p) || !Util.isLockable(this, p)
                    || !seen.add(p)) continue;
            App a = new App();
            a.pkg = p;
            a.label = String.valueOf(ri.activityInfo.applicationInfo.loadLabel(pm));
            out.add(a);
        }
        out.sort((x, y) -> x.label.compareToIgnoreCase(y.label));
        runOnUiThread(() -> {
            all.clear();
            all.addAll(out);
            filter();
        });
    }

    private void filter() {
        String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        shown.clear();
        for (App a : all) {
            if (q.isEmpty() || a.label.toLowerCase(Locale.ROOT).contains(q)
                    || a.pkg.toLowerCase(Locale.ROOT).contains(q)) shown.add(a);
        }
        adapter.notifyDataSetChanged();
    }

    private String labelOf(String pkg) {
        for (App a : all) if (a.pkg.equals(pkg)) return a.label;
        return pkg;
    }

    private void updatePicked() {
        if (picked.isEmpty()) {
            pickedText.setText("Tap apps to select them.");
            return;
        }
        StringBuilder sb = new StringBuilder("Selected: ");
        boolean first = true;
        for (String p : picked) {
            if (!first) sb.append(", ");
            sb.append(labelOf(p));
            first = false;
        }
        pickedText.setText(sb);
    }

    private void confirm() {
        if (picked.isEmpty()) {
            toast("Pick at least one app.");
            return;
        }
        long n;
        int idleSec;
        try {
            n = Long.parseLong(amount.getText().toString().trim());
            idleSec = Integer.parseInt(idle.getText().toString().trim());
        } catch (NumberFormatException e) {
            toast("Enter whole numbers for the duration and idle limit.");
            return;
        }
        if (n <= 0) {
            toast("Duration must be at least 1.");
            return;
        }
        if (n > 366L * 24 * 60) { // also guards the multiplication below against overflow
            toast("Maximum is 366 days per rule (add more time later to extend).");
            return;
        }
        if (idleSec < Rules.MIN_IDLE || idleSec > Rules.MAX_IDLE) {
            toast("Idle limit must be between " + Rules.MIN_IDLE + " and " + Rules.MAX_IDLE + " seconds.");
            return;
        }
        long unitMs = new long[]{60_000L, 3_600_000L, 86_400_000L}[unit.getSelectedItemPosition()];
        long ms = n * unitMs;
        if (ms > 366L * 86_400_000L) {
            toast("Maximum is 366 days per rule (add another later to extend).");
            return;
        }
        String[] pkgs = picked.toArray(new String[0]);
        String[] labels = new String[pkgs.length];
        for (int i = 0; i < pkgs.length; i++) labels[i] = labelOf(pkgs[i]);
        Rules.Rule r = Rules.create(pkgs, labels, idleSec, ms, "you");

        new AlertDialog.Builder(this)
                .setTitle("Start this rule?")
                .setMessage("Apps: " + r.appsText()
                        + "\nLasts: " + Rules.fmt(ms)
                        + "\nIdle limit: " + idleSec + " seconds"
                        + "\n\nOnce started it can't be cancelled, shortened or edited.")
                .setPositiveButton("Start", (d, w) -> {
                    Rules.get(this).add(r);
                    toast("Rule started.");
                    finish();
                })
                .setNegativeButton("Back", null)
                .show();
    }

    private void confirmAdd() {
        if (picked.isEmpty()) {
            toast("Pick at least one app.");
            return;
        }
        String[] pkgs = picked.toArray(new String[0]);
        String[] labels = new String[pkgs.length];
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < pkgs.length; i++) {
            labels[i] = labelOf(pkgs[i]);
            if (i > 0) names.append(", ");
            names.append(labels[i]);
        }
        new AlertDialog.Builder(this)
                .setTitle("Add to this rule?")
                .setMessage("Adding: " + names
                        + "\nTo the rule for: " + target.appsText()
                        + "\n\nAdded apps can't be removed. They stay locked until the rule ends.")
                .setPositiveButton("Add", (d, w) -> {
                    if (Rules.get(this).addApps(target.id, pkgs, labels)) toast("Added.");
                    else toast("That rule already ended. Start a new one instead.");
                    finish();
                })
                .setNegativeButton("Back", null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private final class AppAdapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int pos, View cv, ViewGroup parent) {
            Holder hd;
            if (cv == null) {
                LinearLayout row = new LinearLayout(NewRuleActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                int p = Ui.dp(NewRuleActivity.this, 8);
                row.setPadding(0, p, 0, p);
                hd = new Holder();
                hd.icon = new ImageView(NewRuleActivity.this);
                int s = Ui.dp(NewRuleActivity.this, 40);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(s, s);
                ilp.rightMargin = Ui.dp(NewRuleActivity.this, 12);
                row.addView(hd.icon, ilp);
                LinearLayout texts = new LinearLayout(NewRuleActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                hd.label = Ui.text(NewRuleActivity.this, "", 16);
                hd.pkg = Ui.text(NewRuleActivity.this, "", 12);
                hd.pkg.setTextColor(Ui.MUTED);
                texts.addView(hd.label);
                texts.addView(hd.pkg);
                row.addView(texts, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                hd.check = new CheckBox(NewRuleActivity.this);
                hd.check.setClickable(false);
                hd.check.setFocusable(false);
                row.addView(hd.check);
                row.setTag(hd);
                cv = row;
            } else {
                hd = (Holder) cv.getTag();
            }
            App a = shown.get(pos);
            hd.label.setText(a.label);
            hd.pkg.setText(a.pkg);
            hd.check.setChecked(picked.contains(a.pkg));
            Drawable d = icons.get(a.pkg);
            if (d == null) {
                try {
                    d = getPackageManager().getApplicationIcon(a.pkg);
                } catch (PackageManager.NameNotFoundException e) {
                    d = null;
                }
                if (d != null) icons.put(a.pkg, d);
            }
            hd.icon.setImageDrawable(d);
            return cv;
        }
    }

    private static final class Holder {
        ImageView icon;
        TextView label, pkg;
        CheckBox check;
    }
}
