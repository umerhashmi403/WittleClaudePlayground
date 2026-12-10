package app.settingsgate;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Daily limits. Opened from the main screen, anyone can make limits stricter: add a limit or
 * lower one. Opened from Admin options (right after the password), any change is allowed.
 */
public class LimitsActivity extends Activity {
    static final String EXTRA_ADMIN = "admin";

    private boolean admin;
    private final Map<String, EditText> fields = new LinkedHashMap<>();
    private LinearLayout list;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        admin = getIntent().getBooleanExtra(EXTRA_ADMIN, false)
                && Gate.consumeAdminAuthorization();
        if (admin) {
            getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE,
                    WindowManager.LayoutParams.FLAG_SECURE);
        }
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText(admin ? "Daily limits (password)" : "Daily limits");
        title.setTextAppearance(android.R.style.TextAppearance_Large);
        root.addView(title);

        TextView help = new TextView(this);
        help.setId(R.id.limitsMode);
        help.setText((admin
                ? "Any change is allowed here. "
                : "Without the password you can add a limit or lower one. Raising or removing a "
                        + "limit needs the password (Admin options › Daily limits). ")
                + "Minutes per day; 0 blocks the app. Time counts while the app is on screen, "
                + "including split screen and pop-up view. When it's used up the app is paused "
                + "until midnight.");
        help.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(help);

        Button saveTop = new Button(this);
        saveTop.setText("Save limits");
        saveTop.setOnClickListener(v -> save());
        root.addView(saveTop);

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);

        Button save = new Button(this);
        save.setId(R.id.limitsSave);
        save.setText("Save limits");
        save.setOnClickListener(v -> save());
        root.addView(save);
        setContentView(scroll);
        build();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Like Admin options: the password-holder view doesn't outlive leaving it.
        if (admin) finish();
    }

    private void build() {
        list.removeAllViews();
        fields.clear();
        if (!Gate.isDeviceOwner(this) || !Gate.hasPassword(this)) {
            TextView t = new TextView(this);
            t.setText("Daily limits work once Settings Gate is set up and has a password.");
            list.addView(t);
            return;
        }
        Map<String, Integer> limits = Limits.limits(this);
        Map<String, Long> used = Limits.usageToday(this);
        List<String> apps = Limits.limitableApps(this);
        for (String p : limits.keySet()) if (!apps.contains(p)) apps.add(p);
        Collections.sort(apps, (a, b) -> {
            boolean la = limits.containsKey(a), lb = limits.containsKey(b);
            if (la != lb) return la ? -1 : 1;
            long ua = used.getOrDefault(a, 0L), ub = used.getOrDefault(b, 0L);
            if (ua != ub) return Long.compare(ub, ua);
            return Limits.label(this, a).compareToIgnoreCase(Limits.label(this, b));
        });
        int pad = (int) (8 * getResources().getDisplayMetrics().density);
        for (String p : apps) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, pad, 0, pad);
            TextView name = new TextView(this);
            Integer lim = limits.get(p);
            long u = used.getOrDefault(p, 0L);
            name.setText(Limits.label(this, p) + "\n" + p + "\nToday: " + Limits.minutes(u)
                    + (lim == null ? "" : " of " + lim + " min"
                    + (u >= lim * 60_000L ? " — time's up" : "")));
            name.setLayoutParams(new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(name);
            EditText f = new EditText(this);
            f.setInputType(InputType.TYPE_CLASS_NUMBER);
            f.setHint("no limit");
            f.setEms(5);
            f.setContentDescription("limit " + p);
            if (lim != null) f.setText(String.valueOf(lim));
            row.addView(f);
            list.addView(row);
            fields.put(p, f);
        }
    }

    private void save() {
        Map<String, Integer> before = Limits.limits(this);
        Map<String, Integer> wanted = new LinkedHashMap<>(before);
        for (Map.Entry<String, EditText> e : fields.entrySet()) {
            String t = e.getValue().getText().toString().trim();
            if (t.isEmpty()) {
                wanted.remove(e.getKey());
                continue;
            }
            try {
                int m = Integer.parseInt(t);
                if (m < 0 || m > Limits.MAX_MINUTES) throw new NumberFormatException();
                wanted.put(e.getKey(), m);
            } catch (NumberFormatException ex) {
                toast("Minutes must be 0 to " + Limits.MAX_MINUTES + " (" + Limits.label(this, e.getKey()) + ")");
                return;
            }
        }
        if (wanted.equals(before)) {
            toast("No changes.");
            return;
        }
        if (admin) {
            apply(wanted);
            return;
        }
        List<String> loosened = Limits.loosened(before, wanted);
        List<String> stricter = new ArrayList<>();
        for (Map.Entry<String, Integer> e : wanted.entrySet()) {
            Integer b = before.get(e.getKey());
            if (b == null || e.getValue() < b) stricter.add(Limits.label(this, e.getKey()));
        }
        StringBuilder msg = new StringBuilder();
        if (!stricter.isEmpty()) {
            msg.append("Stricter: ").append(String.join(", ", stricter))
                    .append(". Only the password holder can undo this.");
        }
        if (!loosened.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (String p : loosened) names.add(Limits.label(this, p));
            if (msg.length() > 0) msg.append("\n\n");
            msg.append("Needs the password, so it stays as it was: raising or removing the limit for ")
                    .append(String.join(", ", names)).append('.');
        }
        new AlertDialog.Builder(this)
                .setTitle("Save daily limits?")
                .setMessage(msg.toString())
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (d, w) -> apply(wanted))
                .show();
    }

    private void apply(Map<String, Integer> wanted) {
        List<String> refused = Limits.setLimits(this, wanted, admin);
        toast(refused.isEmpty() ? "Limits saved." : "Saved. Raising or removing a limit needs the password.");
        build();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
