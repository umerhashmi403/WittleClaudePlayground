package dev.studyfirst;

import android.app.Activity;
import android.app.admin.DeviceAdminReceiver;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.LinearLayout;
import android.widget.Toast;

import static dev.studyfirst.Views.*;

/** No device-owner privileges and no policy actions. Android presents its normal opt-in screen. */
public final class Protection extends DeviceAdminReceiver {
    static void show(Activity host, Views views) {
        DevicePolicyManager manager = host.getSystemService(DevicePolicyManager.class);
        ComponentName admin = new ComponentName(host, Protection.class);
        boolean enabled = manager != null && manager.isAdminActive(admin);
        boolean exempt = host.getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(host.getPackageName());
        boolean gate = manager != null && manager.isDeviceOwnerApp(Plan.SETTINGS_GATE);
        LinearLayout box = views.panel(PAPER, 15);
        views.caption(box, "TAMPER PROTECTION", TEAL, 0);
        views.detail(box, gate ? "SettingsGate is device owner. Add dev.studyfirst to Protected apps and check its expected permissions."
                : "For managed protection, add dev.studyfirst in SettingsGate after setup. Keep SettingsGate available for recovery.");
        views.detail(box, "Accessibility " + (StudyGuard.connected ? "connected" : "off")
                + "   ·   Battery " + (exempt ? "exempt" : "optimized"));
        if (!exempt) {
            views.detail(box, "Optional. Select Study First in battery optimization settings and allow it to keep running.");
            views.action(box, "Battery settings", TEAL, PALE, 8,
                    () -> open(host, new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)));
        }
        if (enabled) views.detail(box, "Device admin is on. Use a SettingsGate unlock before making permission changes.");
        else if (manager != null) {
            views.detail(box, "Optional device admin adds a step to uninstall. No wipe, screen lock or password policies. SettingsGate can already protect against uninstall.");
            views.action(box, "Request device admin", TEAL, PALE, 8, () -> open(host,
                    new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                        .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
                        .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                                "An optional extra step before uninstall. Study First requests no admin policies.")));
        }
    }
    private static void open(Context host, Intent intent) {
        try { host.startActivity(intent); }
        catch (RuntimeException e) { Toast.makeText(host, "This setting is unavailable on your device.", Toast.LENGTH_LONG).show(); }
    }
}
