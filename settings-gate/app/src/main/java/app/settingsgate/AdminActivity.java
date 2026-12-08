package app.settingsgate;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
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
            Gate.setProtectedPackages(this, list);
            prot.setText(String.join("\n", list));
            showProtectedStatus();
            toast("Saved.");
        });

        // Guarded apps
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
                "Settings guard: close Settings and Settings search while locked");
        addOption(opts, Gate.OPT_PIN_REBOOT,
                "Restart the phone if anything is pinned while Settings is locked");
        addOption(opts, Gate.OPT_PERMIT_A11Y,
                "Only protected apps (and Android's own) may switch on accessibility services");
        addOption(opts, Gate.OPT_LOCKDOWN,
                "Tamper lockdown: if a protected app loses a watched permission while Settings is "
                + "locked, pause every other app and block calls and texts until released with the password");
        addOption(opts, Gate.OPT_ADMIN_TRIP,
                "Restart the phone if a protected app's device admin is switched off while Settings is locked");

        addRules(findViewById(R.id.hardening), Gate.HARDENING);
        addRules(findViewById(R.id.appRules), Gate.APP_RULES);
        addRules(findViewById(R.id.settingsRules), Gate.SETTINGS_RULES);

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
                .setMessage("Everything will be unlocked, every rule cleared, the guard switched "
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
        List<String> watched = Gate.watchedNow(this);
        if (!watched.isEmpty()) {
            sb.append("Watched while locked:\n");
            for (String w : watched) sb.append("  ").append(w).append('\n');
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
