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

    static char[] chars(Editable e) {
        char[] out = new char[e.length()];
        e.getChars(0, e.length(), out, 0);
        return out;
    }
}
