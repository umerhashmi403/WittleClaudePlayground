package app.settingsgate;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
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
    private Button unlock, openSettings, lockNow, admin;
    private ProgressBar progress;
    private boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // No screenshots or screen recording of the password field.
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_main);

        status = findViewById(R.id.status);
        detail = findViewById(R.id.detail);
        setupHelp = findViewById(R.id.setupHelp);
        ownerSection = findViewById(R.id.ownerSection);
        password = findViewById(R.id.password);
        duration = findViewById(R.id.duration);
        unlock = findViewById(R.id.unlock);
        openSettings = findViewById(R.id.openSettings);
        lockNow = findViewById(R.id.lockNow);
        admin = findViewById(R.id.admin);
        progress = findViewById(R.id.progress);

        duration.check(R.id.d15);
        unlock.setOnClickListener(v -> {
            if (!Gate.hasPassword(this)) {
                startActivity(new Intent(this, SetupActivity.class));
            } else {
                checkPassword(false);
            }
        });
        admin.setOnClickListener(v -> checkPassword(true));
        lockNow.setOnClickListener(v -> {
            Gate.lockNow(this);
            refresh();
        });
        openSettings.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (ActivityNotFoundException e) {
                toast("Couldn't open Settings.");
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        Gate.enforce(this);
        ui.post(ticker);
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
            setupHelp.setText(
                    "One-time setup from a computer:\n\n"
                    + "1. Remove every account from this phone (Google, Samsung and any others), "
                    + "or factory-reset it and skip account sign-in.\n\n"
                    + "2. Turn on Developer options and USB debugging, and connect the phone.\n\n"
                    + "3. On the computer run:\n\n"
                    + "adb shell dpm set-device-owner app.settingsgate/.AdminReceiver\n\n"
                    + "4. Reopen this app and set the password.\n\n"
                    + "Note: a phone supervised by Family Link can't have a device owner.");
            return;
        }
        ownerSection.setVisibility(View.VISIBLE);
        setupHelp.setVisibility(View.GONE);

        boolean hasPw = Gate.hasPassword(this);
        password.setVisibility(hasPw ? View.VISIBLE : View.GONE);
        duration.setVisibility(hasPw ? View.VISIBLE : View.GONE);
        findViewById(R.id.durationLabel).setVisibility(hasPw ? View.VISIBLE : View.GONE);
        admin.setVisibility(hasPw ? View.VISIBLE : View.GONE);
        if (!hasPw) {
            status.setText("Ready: set a password");
            status.setTextColor(getColor(R.color.ok));
            detail.setText("Settings Gate is the device owner. Nothing is locked until a password is set.");
            unlock.setText("Set password");
            unlock.setEnabled(true);
            openSettings.setVisibility(View.GONE);
            lockNow.setVisibility(View.GONE);
            progress.setVisibility(View.GONE);
            return;
        }

        boolean unlocked = Gate.isUnlocked(this);
        if (unlocked) {
            String until = DateFormat.getTimeInstance(DateFormat.SHORT)
                    .format(new Date(Gate.unlockedUntilWall(this)));
            status.setText("Settings: unlocked until " + until);
            status.setTextColor(getColor(R.color.danger));
        } else {
            status.setText("Settings: locked");
            status.setTextColor(getColor(R.color.ok));
        }

        StringBuilder d = new StringBuilder();
        List<String> refused = Gate.refusedPackages(this);
        if (!refused.isEmpty()) {
            d.append("Android refused to lock: ").append(String.join(", ", refused)).append('\n');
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

        unlock.setText(unlocked ? "Extend unlock" : "Unlock Settings");
        openSettings.setVisibility(unlocked ? View.VISIBLE : View.GONE);
        lockNow.setVisibility(unlocked ? View.VISIBLE : View.GONE);
        boolean canTry = !busy && lockout == 0;
        unlock.setEnabled(canTry);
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

    private void checkPassword(boolean forAdmin) {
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
                        if (forAdmin) {
                            Gate.markAdminAuthorized();
                            startActivity(new Intent(this, AdminActivity.class));
                        } else {
                            Gate.unlockFor(this, minutes);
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

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
