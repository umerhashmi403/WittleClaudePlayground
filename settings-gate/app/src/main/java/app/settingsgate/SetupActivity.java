package app.settingsgate;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.Toast;

import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** First run after becoming device owner: set the password, then lock. */
public class SetupActivity extends Activity {
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE);
        if (!Gate.isDeviceOwner(this) || Gate.hasPassword(this)) {
            finish(); // never lets anyone overwrite an existing password
            return;
        }
        setContentView(R.layout.activity_setup);
        ((android.widget.TextView) findViewById(R.id.checklist)).setText(checklist(this));
        EditText pw1 = findViewById(R.id.pw1);
        EditText pw2 = findViewById(R.id.pw2);
        Button save = findViewById(R.id.save);
        ProgressBar progress = findViewById(R.id.progress);

        save.setOnClickListener(v -> {
            char[] a = chars(pw1.getText());
            char[] b = chars(pw2.getText());
            String problem = PasswordRules.check(a, b);
            if (problem != null) {
                Arrays.fill(a, '\0');
                Arrays.fill(b, '\0');
                Toast.makeText(this, problem, Toast.LENGTH_LONG).show();
                return;
            }
            Arrays.fill(b, '\0');
            pw1.setText("");
            pw2.setText("");
            save.setEnabled(false);
            progress.setVisibility(View.VISIBLE);
            Context app = getApplicationContext();
            bg.execute(() -> {
                boolean ok;
                try {
                    if (Gate.hasPassword(app)) {
                        ok = false;
                    } else {
                        Gate.setPassword(app, a);
                        ok = true;
                    }
                } catch (Exception e) {
                    ok = false;
                } finally {
                    Arrays.fill(a, '\0');
                }
                boolean done = ok;
                ui.post(() -> {
                    if (done) {
                        Gate.enforce(app); // locks Settings and applies hardening
                        Toast.makeText(this, "Password set. Settings is locked.",
                                Toast.LENGTH_LONG).show();
                        finish();
                    } else {
                        progress.setVisibility(View.GONE);
                        save.setEnabled(true);
                        Toast.makeText(this, "Couldn't save the password.",
                                Toast.LENGTH_LONG).show();
                    }
                });
            });
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        bg.shutdown();
    }

    /** What still needs doing over adb before the password is set (adb is cut off after). */
    static String checklist(android.content.Context c) {
        StringBuilder sb = new StringBuilder("Before setting the password:\n");
        sb.append(Gate.isDeviceOwner(c) ? "[done] " : "[todo] ").append("Device owner\n");
        boolean perm = Gate.canWriteSecureSettings(c);
        sb.append(perm ? "[done] " : "[todo] ")
                .append("Secure-settings permission (keeps the watchdog and protected apps' "
                        + "accessibility services on)\n");
        if (!perm) {
            sb.append("   adb shell pm grant app.settingsgate android.permission.WRITE_SECURE_SETTINGS\n");
        }
        boolean pin = Gate.isPinningEnabled(c);
        sb.append(pin ? "[todo] " : "[done] ").append("App pinning off\n");
        if (pin) sb.append("   adb shell settings put system lock_to_app_enabled 0\n");
        boolean usage = BlockerLog.hasUsageAccess(c);
        sb.append(usage ? "[done] " : "[optional] ")
                .append("Usage access (Blocker status logs foreground services)\n");
        if (!usage) sb.append("   adb shell appops set app.settingsgate GET_USAGE_STATS allow\n");
        boolean exempt = Gate.batteryExempt(c, c.getPackageName());
        sb.append(exempt ? "[done] " : "[todo] ")
                .append("Battery exemption for Settings Gate (otherwise Samsung can put it to sleep)\n");
        if (!exempt) sb.append("   adb shell dumpsys deviceidle whitelist +app.settingsgate\n");
        sb.append("[optional] Battery exemption for each blocker whose Battery page you can't set to "
                + "Unrestricted (adb is cut off once the password is set)\n"
                + "   adb shell dumpsys deviceidle whitelist +<blocker's package>\n");
        return sb.toString().trim();
    }

    static char[] chars(Editable e) {
        char[] out = new char[e.length()];
        e.getChars(0, e.length(), out, 0);
        return out;
    }
}
