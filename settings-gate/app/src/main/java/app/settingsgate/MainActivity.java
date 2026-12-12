package app.settingsgate;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.text.DateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static volatile boolean foreground;

    /** True while this screen is showing, so a relock from here doesn't jump to the home screen. */
    static boolean isInForeground() {
        return foreground;
    }

    static final String SETUP_COMMANDS =
            "adb shell dpm set-device-owner app.settingsgate/.AdminReceiver\n"
            + "adb shell pm grant app.settingsgate android.permission.WRITE_SECURE_SETTINGS\n"
            + "adb shell settings put system lock_to_app_enabled 0";

    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refresh();
            ui.postDelayed(this, 5_000);
        }
    };

    private TextView status, detail, setupHelp;
    private View ownerSection;
    private EditText password;
    private RadioGroup duration;
    private Button unlockSettings, unlockApps, openSettings, lockNow, admin, releaseLockdown, restore;
    private ProgressBar progress;
    private boolean busy;

    private enum Action { SETTINGS, APPS, ADMIN, RELEASE }

    /** From the notification's Lock now while something expected is off: ask before locking. */
    static final String ACTION_CONFIRM_LOCK = "app.settingsgate.CONFIRM_LOCK";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_main);

        status = findViewById(R.id.status);
        detail = findViewById(R.id.detail);
        setupHelp = findViewById(R.id.setupHelp);
        ownerSection = findViewById(R.id.ownerSection);
        password = findViewById(R.id.password);
        duration = findViewById(R.id.duration);
        unlockSettings = findViewById(R.id.unlockSettings);
        unlockApps = findViewById(R.id.unlockApps);
        openSettings = findViewById(R.id.openSettings);
        lockNow = findViewById(R.id.lockNow);
        admin = findViewById(R.id.admin);
        releaseLockdown = findViewById(R.id.releaseLockdown);
        restore = findViewById(R.id.restore);
        restore.setOnClickListener(v -> {
            if (Gate.startRestoreSession(this)) {
                startActivity(new Intent(this, RestoreActivity.class));
            }
        });
        progress = findViewById(R.id.progress);

        duration.check(R.id.d15);
        unlockSettings.setOnClickListener(v -> {
            if (!Gate.hasPassword(this)) {
                startActivity(new Intent(this, SetupActivity.class));
            } else {
                checkPassword(Action.SETTINGS);
            }
        });
        unlockApps.setOnClickListener(v -> checkPassword(Action.APPS));
        admin.setOnClickListener(v -> checkPassword(Action.ADMIN));
        findViewById(R.id.limits).setOnClickListener(v ->
                startActivity(new Intent(this, LimitsActivity.class)));
        findViewById(R.id.sites).setOnClickListener(v ->
                startActivity(new Intent(this, SitesActivity.class)));
        findViewById(R.id.blockerStatus).setOnClickListener(v ->
                startActivity(new Intent(this, StatusActivity.class)));
        releaseLockdown.setOnClickListener(v -> checkPassword(Action.RELEASE));
        lockNow.setOnClickListener(v -> confirmLockNow());
        openSettings.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (ActivityNotFoundException e) {
                toast("Couldn't open Settings.");
            }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    /**
     * Lock now, asking first if relocking Settings would start the lockdown (something expected
     * is off), so a box ticked before its switch is on doesn't catch anyone out.
     */
    private void confirmLockNow() {
        List<String> warn = Gate.isUnlocked(this, Gate.Scope.SETTINGS)
                ? Gate.relockWarnings(this) : java.util.Collections.emptyList();
        if (warn.isEmpty()) {
            Gate.lockNow(this);
            refresh();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Locking now starts the lockdown")
                .setMessage("These are expected to stay on but are off:\n\n• " + String.join("\n• ", warn)
                        + "\n\nSwitch them back on, or untick them in Admin options, first.")
                .setPositiveButton("Lock anyway", (d, w) -> {
                    Gate.lockNow(this);
                    refresh();
                })
                .setNegativeButton("Not now", null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        Gate.enforce(this);
        // Start at the top, where the lockdown status and Restore permissions are.
        View scroll = findViewById(R.id.mainScroll);
        scroll.post(() -> scroll.scrollTo(0, 0));
        ui.post(ticker);
        if (ACTION_CONFIRM_LOCK.equals(getIntent().getAction())) {
            setIntent(new Intent(this, MainActivity.class));
            confirmLockNow();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        foreground = false;
        ui.removeCallbacks(ticker);
        password.setText("");
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        bg.shutdown();
    }

    private void refresh() {
        if (!Gate.isDeviceOwner(this)) {
            status.setText("Not set up yet");
            status.setTextColor(getColor(R.color.danger));
            detail.setText("Settings Gate is installed but is not the device owner, so it can't lock anything.");
            ownerSection.setVisibility(View.GONE);
            setupHelp.setVisibility(View.VISIBLE);
            setupHelp.setText("One-time setup from a computer, with every account removed from this "
                    + "phone and USB debugging on:\n\n" + SETUP_COMMANDS
                    + "\n\nThen reopen this app and set the password.\n\n"
                    + "A phone supervised by Family Link can't have a device owner.");
            return;
        }
        ownerSection.setVisibility(View.VISIBLE);
        setupHelp.setVisibility(View.GONE);

        boolean hasPw = Gate.hasPassword(this);
        for (View v : new View[] {password, duration, findViewById(R.id.durationLabel), admin,
                unlockApps}) {
            v.setVisibility(hasPw ? View.VISIBLE : View.GONE);
        }
        if (!hasPw) {
            status.setText("Ready: set a password");
            status.setTextColor(getColor(R.color.ok));
            detail.setText(SetupActivity.checklist(this));
            unlockSettings.setText("Set password");
            unlockSettings.setEnabled(true);
            openSettings.setVisibility(View.GONE);
            lockNow.setVisibility(View.GONE);
            progress.setVisibility(View.GONE);
            return;
        }

        boolean sOpen = Gate.isUnlocked(this, Gate.Scope.SETTINGS);
        boolean aOpen = Gate.isUnlocked(this, Gate.Scope.APPS);
        DateFormat f = DateFormat.getTimeInstance(DateFormat.SHORT);
        StringBuilder st = new StringBuilder();
        st.append(sOpen ? "Settings: unlocked until "
                + f.format(new Date(Gate.unlockedUntilWall(this, Gate.Scope.SETTINGS)))
                : "Settings: locked");
        st.append('\n').append(aOpen ? "Apps: installs allowed until "
                + f.format(new Date(Gate.unlockedUntilWall(this, Gate.Scope.APPS)))
                : "Apps: installs and uninstalls locked");
        boolean down = Gate.inLockdown(this);
        if (down) st.insert(0, "LOCKED DOWN: apps, calls and texts are blocked\n");
        status.setText(st);
        status.setTextColor(getColor(down || sOpen || aOpen ? R.color.danger : R.color.ok));

        StringBuilder d = new StringBuilder();
        if (down) {
            d.append("Lockdown since ").append(f.format(new Date(Gate.lockdownSince(this))))
                    .append(". Switched off while Settings was locked:\n");
            for (String i : Gate.lockdownItems(this)) d.append("  ").append(i).append('\n');
            d.append("To end it: tap Restore permissions and switch these back on (the phone "
                    + "restarts when done), or the password holder taps Release lockdown.\n");
        } else if (Gate.isDeviceOwner(this) && Gate.hasPassword(this)) {
            List<String> unmet = Gate.unmetExpectations(this);
            if (!unmet.isEmpty()) {
                d.append("Expected but off now (a lockdown starts while Settings is locked):\n");
                for (String i : unmet) {
                    d.append("  ").append(Gate.itemLabel(i)).append(" (").append(Gate.itemPackage(i)).append(")\n");
                }
            }
        }
        if (!Gate.isGuardEnabled(this)) {
            d.append("! Watchdog (accessibility service) is switched off").append(Gate.canWriteSecureSettings(this)
                    ? " (switching it back on).\n" : ".\n");
        }
        if (!Gate.canWriteSecureSettings(this)) {
            d.append("! No secure-settings permission: switched-off accessibility services "
                    + "won't come back on. Grant it over adb (see the guide).\n");
        }
        if (Gate.isPinningEnabled(this)) {
            d.append("! App pinning is on. Pinning anything while locked restarts the phone; "
                    + "turn pinning off during a Settings unlock.\n");
        }
        List<String> refused = Gate.suspensionRefused(this);
        if (!refused.isEmpty() && Build.VERSION.SDK_INT < 35) {
            d.append("Android refused to pause: ").append(String.join(", ", refused))
                    .append(" (it stays usable).\n");
        }
        String pin = Gate.lastPinEvent(this);
        if (pin != null) {
            String[] p = pin.split(" ", 2);
            d.append("Last pinning attempt: ").append(p.length > 1 ? p[1] : "?").append(", ")
                    .append(f.format(new Date(Long.parseLong(p[0])))).append(" (phone restarted)\n");
        }
        String adm = Gate.lastAdminOffEvent(this);
        if (adm != null) {
            String[] a = adm.split(" ", 2);
            d.append("Device admin switched off while locked: ").append(a.length > 1 ? a[1] : "?")
                    .append(", ").append(f.format(new Date(Long.parseLong(a[0]))))
                    .append(Gate.isOptOn(this, Gate.OPT_ADMIN_TRIP) ? " (phone restarted)\n" : "\n");
        }
        long lockout = Gate.lockoutRemainingMs(this);
        if (lockout > 0) {
            long mins = (lockout + 59_999) / 60_000;
            d.append("Too many wrong passwords. Try again in ")
                    .append(mins).append(mins == 1 ? " minute." : " minutes.").append('\n');
        } else if (Gate.failedAttempts(this) > 0) {
            d.append(Gate.failedAttempts(this)).append(" wrong attempt(s) since the last correct one.\n");
        }
        detail.setText(d.toString().trim());

        boolean lockdown = Gate.inLockdown(this);
        releaseLockdown.setVisibility(lockdown ? View.VISIBLE : View.GONE);
        restore.setVisibility(lockdown ? View.VISIBLE : View.GONE);
        releaseLockdown.setEnabled(!busy && lockout == 0);
        unlockSettings.setText(sOpen ? "Extend Settings unlock" : "Unlock Settings");
        unlockApps.setText(aOpen ? "Extend app installs" : "Allow app installs and uninstalls");
        openSettings.setVisibility(sOpen ? View.VISIBLE : View.GONE);
        lockNow.setVisibility(sOpen || aOpen ? View.VISIBLE : View.GONE);
        boolean canTry = !busy && lockout == 0;
        unlockSettings.setEnabled(canTry);
        unlockApps.setEnabled(canTry);
        admin.setEnabled(canTry);
        password.setEnabled(canTry);
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    private int selectedMinutes() {
        int id = duration.getCheckedRadioButtonId();
        if (id == R.id.d5) return 5;
        if (id == R.id.d30) return 30;
        if (id == R.id.d60) return 60;
        return 15;
    }

    private void checkPassword(Action action) {
        Editable e = password.getText();
        if (e.length() == 0) {
            toast("Enter the password.");
            return;
        }
        char[] pw = new char[e.length()];
        e.getChars(0, e.length(), pw, 0);
        password.setText("");
        int minutes = selectedMinutes();
        busy = true;
        refresh();
        Context app = getApplicationContext();
        bg.execute(() -> {
            Gate.Verdict v = Gate.verify(app, pw);
            Arrays.fill(pw, '\0');
            ui.post(() -> {
                busy = false;
                switch (v) {
                    case OK:
                        if (action == Action.RELEASE) {
                            release();
                        } else if (action == Action.ADMIN) {
                            Gate.markAdminAuthorized();
                            startActivity(new Intent(this, AdminActivity.class));
                        } else if (action == Action.APPS) {
                            Gate.unlockFor(this, Gate.Scope.APPS, minutes);
                            toast("Installs and uninstalls allowed for " + minutes + " minutes.");
                        } else {
                            Gate.unlockFor(this, Gate.Scope.SETTINGS, minutes);
                            toast("Settings unlocked for " + minutes + " minutes.");
                        }
                        break;
                    case WRONG:
                        toast("Wrong password.");
                        break;
                    case LOCKED_OUT:
                        toast("Too many wrong passwords. Wait and try again.");
                        break;
                    default:
                        toast("Something went wrong checking the password.");
                }
                refresh();
            });
        });
    }

    /** Password already checked. Releases, or asks first if something is still switched off. */
    private void release() {
        List<String> still = Gate.lockdownStillMissing(this);
        if (still.isEmpty()) {
            Gate.releaseLockdown(this);
            toast("Lockdown released.");
            refresh();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Still switched off")
                .setMessage(String.join("\n", still) + "\n\nRestore these first (unlock Settings), "
                        + "or release anyway: they will then no longer be expected.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Release anyway", (d, w) -> {
                    Gate.releaseLockdown(this);
                    toast("Lockdown released.");
                    refresh();
                })
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
