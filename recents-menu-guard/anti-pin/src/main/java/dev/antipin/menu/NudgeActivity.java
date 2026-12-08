package dev.antipin.menu;

import android.app.Activity;
import android.provider.Settings;

/**
 * Opened once per boot by the guard, right after unlock, and closed at once.
 * Opening the app once after a reboot ends the guard's after-boot sluggishness,
 * so the guard does that open itself. It draws nothing.
 */
public final class NudgeActivity extends Activity {
    @Override protected void onResume() {
        super.onResume();
        MenuGuard.status(this).edit().putLong("nudgeResumed", System.currentTimeMillis())
                .putInt("nudgeOpenedBoot", Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, -1))
                .apply();
        Diag.log("nudge", "invisible screen opened");
        // A visible activity is an allowed moment to start a foreground service.
        KeepAliveService.start(this, "after-boot nudge");
        // A NoDisplay activity must finish before onResume returns.
        finish();
        overridePendingTransition(0, 0);
    }
}
