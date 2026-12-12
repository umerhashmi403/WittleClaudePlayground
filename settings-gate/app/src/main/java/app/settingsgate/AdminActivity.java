package app.settingsgate;

import android.app.Activity;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import android.widget.CheckBox;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Only opened right after the password is verified (see Gate.consumeAdminAuthorization).
 * The manifest marks it noHistory + excludeFromRecents, so leaving it means re-entering
 * the password; configChanges keeps a rotation from counting as leaving.
 */
public class AdminActivity extends Activity {
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView protectedStatus;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!Gate.consumeAdminAuthorization() || !Gate.isDeviceOwner(this)) {
            finish();
            return;
        }
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_admin);

        // Protected apps
        EditText prot = findViewById(R.id.protectedList);
        protectedStatus = findViewById(R.id.protectedStatus);
        prot.setText(String.join("\n", Gate.protectedPackages(this)));
        showProtectedStatus();
        findViewById(R.id.saveProtected).setOnClickListener(v -> {
            List<String> list = Gate.parsePackages(prot.getText().toString());
            String problem = Gate.validatePackages(this, list, true);
            if (problem != null) {
                toast(problem);
                return;
            }
            List<String> unmet = Gate.unmetDefaults(this, list);
            if (unmet.isEmpty() || Gate.isUnlocked(this, Gate.Scope.SETTINGS)) {
                saveProtected(prot, list, false);
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("Off right now")
                    .setMessage(labels(unmet) + "\nSettings is locked, so expecting these starts a "
                            + "lockdown at once. Unlock Settings and switch them on first, or "
                            + "leave them unexpected for now.")
                    .setNegativeButton("Leave them unexpected", (d, w) -> saveProtected(prot, list, true))
                    .setPositiveButton("Expect them anyway", (d, w) -> saveProtected(prot, list, false))
                    .show();
        });

        // Expected permissions
        buildExpected();
        findViewById(R.id.saveExpected).setOnClickListener(v -> {
            Set<String> chosen = new LinkedHashSet<>();
            LinearLayout box = findViewById(R.id.expectedList);
            for (int i = 0; i < box.getChildCount(); i++) {
                View ch = box.getChildAt(i);
                if (ch instanceof CheckBox && ((CheckBox) ch).isChecked()) chosen.add((String) ch.getTag());
            }
            Set<String> cur = Gate.currentWatch(this);
            List<String> off = new ArrayList<>();
            for (String e : chosen) if (!cur.contains(e)) off.add(e);
            if (off.isEmpty() || Gate.isUnlocked(this, Gate.Scope.SETTINGS)) {
                saveExpected(chosen);
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("Off right now")
                    .setMessage(labels(off) + "\nSettings is locked, so saving starts a lockdown "
                            + "until these are on.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Save anyway", (d, w) -> saveExpected(chosen))
                    .show();
        });

        // Paused while Settings is locked
        EditText guarded = findViewById(R.id.packages);
        guarded.setText(String.join("\n", Gate.guardedPackages(this)));
        findViewById(R.id.savePackages).setOnClickListener(v -> {
            List<String> list = Gate.parsePackages(guarded.getText().toString());
            String problem = Gate.validatePackages(this, list, false);
            if (problem != null) {
                toast(problem);
                return;
            }
            Gate.setGuardedPackages(this, list);
            guarded.setText(String.join("\n", list));
            toast("Saved.");
        });

        // Protections
        LinearLayout opts = findViewById(R.id.options);
        addOption(opts, Gate.OPT_GUARD,
                "Watchdog: keep Settings Gate's accessibility service on (it checks protected apps, "
                + "switches their accessibility services back on and runs daily limits); switching "
                + "it off while Settings is locked starts the lockdown");
        addOption(opts, Gate.OPT_PIN_REBOOT,
                "Restart the phone if anything is pinned while Settings is locked");
        addOption(opts, Gate.OPT_PERMIT_A11Y,
                "Only protected apps (and Android's own) may switch on accessibility services");
        addOption(opts, Gate.OPT_LOCKDOWN,
                "Tamper lockdown: if a protected app loses a watched permission while Settings is "
                + "locked, pause every other app and block calls and texts until released with the password");
        addOption(opts, Gate.OPT_ADMIN_TRIP,
                "Restart the phone if a protected app's device admin is switched off while Settings is locked");
        addOption(opts, Gate.OPT_UPDATES,
                "Allow app updates (Play Store, Galaxy Store) while app installs are locked. Android can't "
                + "tell an update from a new install, so the installing rule is lifted and any new app is "
                + "hidden as soon as it appears, until app installs are unlocked; sideloading stays blocked");

        addRules(findViewById(R.id.hardening), Gate.HARDENING);
        addRules(findViewById(R.id.appRules), Gate.APP_RULES);
        addRules(findViewById(R.id.settingsRules), Gate.SETTINGS_RULES);

        // Daily limits with the password: raising and removing limits too.
        findViewById(R.id.adminLimits).setOnClickListener(v -> {
            Gate.markAdminAuthorized();
            startActivity(new Intent(this, LimitsActivity.class)
                    .putExtra(LimitsActivity.EXTRA_ADMIN, true));
        });
        // Blocked sites with the password: unblocking too.
        findViewById(R.id.adminSites).setOnClickListener(v -> {
            Gate.markAdminAuthorized();
            startActivity(new Intent(this, SitesActivity.class)
                    .putExtra(SitesActivity.EXTRA_ADMIN, true));
        });

        // Reset protection
        EditText frp = findViewById(R.id.frpAccounts);
        frp.setText(String.join("\n", Gate.resetProtectionAccounts(this)));
        showResetProtection();
        findViewById(R.id.saveFrp).setOnClickListener(v -> {
            if (!Gate.resetProtectionSupported(this)) {
                toast("This phone doesn't let apps set reset protection.");
                return;
            }
            List<String> ids = new ArrayList<>();
            for (String part : frp.getText().toString().split("[\\s,;]+")) {
                if (part.isEmpty()) continue;
                if (!Gate.ACCOUNT_ID.matcher(part).matches()) {
                    toast("Not a Google account ID: " + part + ". It's a long number (see the guide).");
                    return;
                }
                if (!ids.contains(part)) ids.add(part);
            }
            if (ids.isEmpty()) {
                saveResetProtection(ids);
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("Switch reset protection on?")
                    .setMessage("After a recovery-mode reset, the phone can only be set up again "
                            + "by signing in to one of these Google accounts. If they're lost, the "
                            + "phone stays unusable until the manufacturer unlocks it.\n\n"
                            + "Check first:\n"
                            + "\u2022 OEM unlocking is off in Developer options (if it's on, reset "
                            + "protection does nothing).\n"
                            + "\u2022 The account ID is right. An account made in the last 3 days "
                            + "may not count yet.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Switch on", (d, w) -> saveResetProtection(ids))
                    .show();
        });

        // Change password
        EditText pw1 = findViewById(R.id.newPw1);
        EditText pw2 = findViewById(R.id.newPw2);
        Button change = findViewById(R.id.changePw);
        ProgressBar progress = findViewById(R.id.progress);
        change.setOnClickListener(v -> {
            char[] a = SetupActivity.chars(pw1.getText());
            char[] b = SetupActivity.chars(pw2.getText());
            String problem = PasswordRules.check(a, b);
            Arrays.fill(b, '\0');
            if (problem != null) {
                Arrays.fill(a, '\0');
                toast(problem);
                return;
            }
            pw1.setText("");
            pw2.setText("");
            change.setEnabled(false);
            progress.setVisibility(View.VISIBLE);
            Context app = getApplicationContext();
            bg.execute(() -> {
                boolean ok;
                try {
                    Gate.setPassword(app, a);
                    ok = true;
                } catch (Exception e) {
                    ok = false;
                } finally {
                    Arrays.fill(a, '\0');
                }
                boolean done = ok;
                ui.post(() -> {
                    progress.setVisibility(View.GONE);
                    change.setEnabled(true);
                    toast(done ? "Password changed." : "Couldn't change the password.");
                });
            });
        });

        // Remove device owner
        findViewById(R.id.release).setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("Remove device owner?")
                .setMessage("Everything will be unlocked, every rule cleared, the watchdog switched "
                        + "off and the password deleted. Locking again later means repeating the "
                        + "adb setup, which needs all accounts removed.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove", (d, w) -> {
                    Gate.releaseDeviceOwner(this);
                    new AlertDialog.Builder(this)
                            .setMessage("Done. Settings Gate is no longer the device owner. "
                                    + "You can uninstall it from the app drawer.")
                            .setPositiveButton("OK", (d2, w2) -> finishAffinity())
                            .setCancelable(false)
                            .show();
                })
                .show());
    }

    private void saveResetProtection(List<String> ids) {
        String err = Gate.setResetProtection(this, ids);
        if (err != null) toast(err);
        else toast(ids.isEmpty() ? "Reset protection is off." : "Reset protection is on.");
        ((EditText) findViewById(R.id.frpAccounts)).setText(String.join("\n", Gate.resetProtectionAccounts(this)));
        showResetProtection();
    }

    private void showResetProtection() {
        TextView st = findViewById(R.id.frpStatus);
        if (!Gate.resetProtectionSupported(this)) {
            st.setText("Not available on this phone.");
            return;
        }
        int n = Gate.resetProtectionAccounts(this).size();
        st.setText(n == 0 ? "Off." : "On for " + n + (n == 1 ? " account." : " accounts."));
    }

    private void addOption(LinearLayout box, String opt, String label) {
        Switch s = new Switch(this);
        s.setText(label);
        s.setChecked(Gate.isOptOn(this, opt));
        s.setPadding(0, 16, 0, 16);
        s.setOnCheckedChangeListener((b, on) -> Gate.setOptOn(this, opt, on));
        box.addView(s);
    }

    private void addRules(LinearLayout box, String[] rules) {
        for (String r : rules) {
            if (Build.VERSION.SDK_INT < Gate.ruleMinSdk(r)) continue;
            Switch s = new Switch(this);
            s.setText(Gate.ruleLabel(r));
            s.setChecked(Gate.isRuleOn(this, r));
            s.setPadding(0, 16, 0, 16);
            s.setOnCheckedChangeListener((b, on) -> Gate.setRuleOn(this, r, on));
            box.addView(s);
        }
    }

    private void saveProtected(EditText prot, List<String> list, boolean onlyMet) {
        List<String> before = Gate.protectedPackages(this);
        Gate.setProtectedPackages(this, list, onlyMet);
        prot.setText(String.join("\n", list));
        showProtectedStatus();
        buildExpected();
        // 2.9.2: protecting an app greys out its Battery page, so say which new ones aren't exempt.
        List<String> notExempt = new ArrayList<>();
        for (String p : list) {
            if (!before.contains(p) && Gate.isInstalled(this, p) && !Gate.batteryExempt(this, p)) {
                notExempt.add(Limits.label(this, p));
            }
        }
        if (notExempt.isEmpty()) {
            toast("Saved.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Not exempt from battery optimisation")
                .setMessage(String.join(", ", notExempt) + ": Samsung's Device care can put "
                        + (notExempt.size() == 1 ? "it" : "them") + " to sleep, and being protected greys "
                        + "out the Battery page. To exempt one, unlock Settings, then use its Exempt button "
                        + "in Blocker status.")
                .setPositiveButton("OK", null)
                .show();
    }

    private void saveExpected(Set<String> chosen) {
        Gate.setExpected(this, chosen);
        showProtectedStatus();
        buildExpected();
        toast("Saved.");
    }

    private static String labels(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String i : items) {
            sb.append("\u2022 ").append(Gate.itemLabel(i)).append(" (").append(Gate.itemPackage(i)).append(")\n");
        }
        return sb.toString();
    }

    /** One tick box per thing each protected app could be expected to keep on. */
    private void buildExpected() {
        LinearLayout box = findViewById(R.id.expectedList);
        box.removeAllViews();
        Set<String> exp = new LinkedHashSet<>(Gate.expected(this));
        Set<String> cur = Gate.currentWatch(this);
        // Settings Gate's own battery exemption (2.9.2): ticked by itself once it's exempt.
        TextView selfHead = new TextView(this);
        selfHead.setText(getPackageName() + " (Settings Gate)");
        selfHead.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        selfHead.setPadding(0, 16, 0, 4);
        box.addView(selfHead);
        String selfItem = "unrestricted battery " + getPackageName();
        CheckBox selfCb = new CheckBox(this);
        selfCb.setTag(selfItem);
        selfCb.setText(Gate.itemLabel(selfItem) + (cur.contains(selfItem) ? "  (on now)" : "  (OFF now)"));
        selfCb.setChecked(exp.contains(selfItem));
        box.addView(selfCb);
        for (String p : Gate.protectedPackages(this)) {
            if (!Gate.isInstalled(this, p)) continue;
            TextView head = new TextView(this);
            head.setText(p);
            head.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            head.setPadding(0, 16, 0, 4);
            box.addView(head);
            for (String item : Gate.candidates(this, p)) {
                CheckBox cb = new CheckBox(this);
                cb.setTag(item);
                cb.setText(Gate.itemLabel(item) + (cur.contains(item) ? "  (on now)" : "  (OFF now)"));
                cb.setChecked(exp.contains(item));
                box.addView(cb);
            }
        }
    }

    private void showProtectedStatus() {
        StringBuilder sb = new StringBuilder();
        for (String p : Gate.protectedPackages(this)) {
            sb.append(p).append(Gate.isInstalled(this, p) ? "" : " (not installed)").append('\n');
        }
        List<String> kept = Gate.keptAccessibility(this);
        if (!kept.isEmpty()) {
            sb.append("Accessibility kept on:\n");
            for (String k : kept) {
                ComponentName cn = ComponentName.unflattenFromString(k);
                sb.append("  ").append(cn == null ? k : cn.flattenToShortString()).append('\n');
            }
        }
        List<String> admins = Gate.keptAdmins(this);
        if (!admins.isEmpty()) {
            sb.append("Device admin watched:\n");
            for (String k : admins) {
                ComponentName cn = ComponentName.unflattenFromString(k);
                sb.append("  ").append(cn == null ? k : cn.flattenToShortString()).append('\n');
            }
        }
        List<String> exp = Gate.expected(this);
        if (!exp.isEmpty()) {
            sb.append("Expected to stay on:\n");
            for (String w : exp) sb.append("  ").append(w).append('\n');
        }
        List<String> unmet = Gate.unmetExpectations(this);
        if (!unmet.isEmpty()) {
            sb.append("Off right now:\n");
            for (String w : unmet) sb.append("  ").append(w).append('\n');
        }
        protectedStatus.setText(sb.toString().trim());
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        bg.shutdown();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
