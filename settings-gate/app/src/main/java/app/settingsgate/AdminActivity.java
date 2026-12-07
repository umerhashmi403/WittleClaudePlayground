package app.settingsgate;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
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
    private EditText packages;
    private TextView packageStatus;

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

        // Locked apps
        packages = findViewById(R.id.packages);
        packageStatus = findViewById(R.id.packageStatus);
        packages.setText(String.join("\n", Gate.lockedPackages(this)));
        showPackageStatus();
        Button savePackages = findViewById(R.id.savePackages);
        savePackages.setOnClickListener(v -> {
            List<String> list = Gate.parsePackages(packages.getText().toString());
            String problem = Gate.validatePackages(this, list);
            if (problem != null) {
                toast(problem);
                return;
            }
            Gate.setLockedPackages(this, list);
            packages.setText(String.join("\n", list));
            showPackageStatus();
            toast("Saved.");
        });

        // Hardening switches
        LinearLayout box = findViewById(R.id.restrictions);
        for (String r : Gate.RESTRICTIONS) {
            Switch s = new Switch(this);
            s.setText(Gate.restrictionLabel(r));
            s.setChecked(Gate.isRestrictionOn(this, r));
            s.setPadding(0, 16, 0, 16);
            s.setOnCheckedChangeListener((b, on) -> Gate.setRestrictionOn(this, r, on));
            box.addView(s);
        }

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
                .setMessage("Settings and every listed app will be unlocked, all hardening "
                        + "restrictions cleared, and the password deleted. To lock again later "
                        + "you'd have to repeat the adb setup, which needs all accounts removed.")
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

    private void showPackageStatus() {
        StringBuilder sb = new StringBuilder();
        List<String> refused = Gate.refusedPackages(this);
        boolean unlocked = Gate.isUnlocked(this);
        for (String p : Gate.lockedPackages(this)) {
            String state;
            if (!Gate.isInstalled(this, p)) state = "not installed";
            else if (refused.contains(p)) state = "Android refused";
            else if (Gate.isSuspendedNow(this, p)) state = "locked";
            else state = unlocked ? "unlocked (timer)" : "not locked";
            sb.append(p).append(" — ").append(state).append('\n');
        }
        packageStatus.setText(sb.toString().trim());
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
