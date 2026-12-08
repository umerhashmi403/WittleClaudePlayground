package app.idlekick;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.AppOpsManager;
import android.app.Application;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Intent;
import android.os.PowerManager;
import android.os.Process;
import android.view.View;
import android.view.WindowManager;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSettings;

import java.util.List;

/** Always-on service: status/heartbeat, and the backup enforcer that needs no accessibility. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class GuardServiceTest {

    private static final String T = "jp.target";
    private GuardService svc;
    private Application app;

    @Before
    public void setUp() {
        TestEnv.reset();
        TestEnv.install(T, "Target");
        app = (Application) TestEnv.ctx();
        grantBackupPermissions(true);
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(true);
        shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        svc = Robolectric.buildService(GuardService.class).create().get();
        shadowOf(app).clearStartedServices();
    }

    private void grantBackupPermissions(boolean on) {
        shadowOf(app.getSystemService(AppOpsManager.class)).setMode(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.getPackageName(),
                on ? AppOpsManager.MODE_ALLOWED : AppOpsManager.MODE_IGNORED);
        ShadowSettings.setCanDrawOverlays(on);
    }

    private void usage(String pkg, int type) {
        shadowOf(app.getSystemService(UsageStatsManager.class))
                .addEvent(pkg, System.currentTimeMillis() - 500, type);
    }

    private boolean wentHome() {
        Intent i;
        while ((i = shadowOf(app).getNextStartedActivity()) != null) {
            if (i.hasCategory(Intent.CATEGORY_HOME)) return true;
        }
        return false;
    }

    private void at(long ms) {
        TestEnv.advance(ms);
        svc.step();
    }

    private Intent lastHeartbeat() {
        List<Intent> b = shadowOf(app).getBroadcastIntents();
        for (int i = b.size() - 1; i >= 0; i--) {
            if (GuardService.ACTION_HEARTBEAT.equals(b.get(i).getAction())) return b.get(i);
        }
        return null;
    }

    private View backupWatcher() {
        for (View v : TestEnv.overlays(app)) {
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) v.getLayoutParams();
            if (lp.type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    && (lp.flags & WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH) != 0) return v;
        }
        return null;
    }

    // ------------------------------------------------------------------ status

    @Test
    public void reportsNoRules() {
        svc.step();
        assertEquals("no-rules", GuardService.mode);
        Intent hb = lastHeartbeat();
        assertNotNull(hb);
        assertEquals("no-rules", hb.getStringExtra("enforcer"));
        assertEquals(0, hb.getIntExtra("rules", -1));
    }

    @Test
    public void reportsAccessibilityWhenPrimaryEnforcerRuns() {
        TestEnv.addRule(T, 30, 3_600_000);
        KickService.running = Robolectric.buildService(KickService.class).get();
        svc.step();
        assertEquals("accessibility", GuardService.mode);
        assertNull("backup stays off", backupWatcher());
    }

    @Test
    public void reportsNoneAndSaysSoInTheNotification() {
        grantBackupPermissions(false);
        TestEnv.addRule(T, 30, 3_600_000);
        svc.step();
        assertEquals("none", GuardService.mode);
        Notification n = shadowOf(app.getSystemService(NotificationManager.class)).getNotification(1);
        assertNotNull(n);
        assertTrue(n.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("NOT enforced"));
        assertEquals("none", lastHeartbeat().getStringExtra("enforcer"));
    }

    @Test
    public void heartbeatRepeatsEvery30sAndOnChange() {
        svc.step();
        int n0 = shadowOf(app).getBroadcastIntents().size();
        at(10_000);
        assertEquals(n0, shadowOf(app).getBroadcastIntents().size());
        at(21_000);
        assertEquals(n0 + 1, shadowOf(app).getBroadcastIntents().size());
        TestEnv.addRule(T, 30, 3_600_000);  // status change → immediate beat
        svc.step();
        assertEquals("backup", lastHeartbeat().getStringExtra("enforcer"));
    }

    // ------------------------------------------------------------------ backup enforcer

    @Test
    public void backupKicksIdleLockedApp() {
        TestEnv.addRule(T, 30, 3_600_000);
        usage(T, UsageEvents.Event.ACTIVITY_RESUMED);
        svc.step();
        assertEquals("backup", GuardService.mode);
        at(29_000);
        assertFalse(wentHome());
        at(2_000);
        assertTrue(wentHome());
        assertTrue(Util.lastKickText.contains("Target"));
    }

    @Test
    public void backupCountsRealTouchesOnly() {
        TestEnv.addRule(T, 30, 3_600_000);
        usage(T, UsageEvents.Event.ACTIVITY_RESUMED);
        svc.step();
        at(15_000);
        svc.onTouchStart(TestEnv.touch(-2));
        at(10_000);
        svc.onTouchStart(TestEnv.touch(4));
        at(6_000);                  // 31s since start, 6s since real touch
        assertFalse(wentHome());
        at(25_000);
        assertTrue(wentHome());
        assertEquals(1, Util.syntheticTouches);
    }

    @Test
    public void backupCatchesAppSwitchEventsThatArriveLate() {
        // API 34 emulator: the locked app's "resumed" event was filed seconds after the switch,
        // with its original timestamp, after the backup had already polled past that moment.
        TestEnv.addRule(T, 30, 3_600_000);
        long now = System.currentTimeMillis();
        UsageStatsManager usm = app.getSystemService(UsageStatsManager.class);
        shadowOf(usm).addEvent("com.launcher", now - 20_000, UsageEvents.Event.ACTIVITY_RESUMED);
        svc.step();                                   // polls up to "now": launcher in front
        // Filed only now, but stamped 8s ago: older than the old 2s re-read window.
        shadowOf(usm).addEvent("com.launcher", now - 8_001, UsageEvents.Event.ACTIVITY_PAUSED);
        shadowOf(usm).addEvent(T, now - 8_000, UsageEvents.Event.ACTIVITY_RESUMED);
        svc.step();
        at(31_000);
        assertTrue("late event picked up and enforced", wentHome());
    }

    @Test
    public void backupIgnoresPausedApp() {
        TestEnv.addRule(T, 30, 3_600_000);
        usage(T, UsageEvents.Event.ACTIVITY_RESUMED);
        usage(T, UsageEvents.Event.ACTIVITY_PAUSED);
        usage("com.launcher", UsageEvents.Event.ACTIVITY_RESUMED);
        svc.step();
        at(60_000);
        assertFalse(wentHome());
    }

    @Test
    public void backupIgnoresScreenOff() {
        TestEnv.addRule(T, 30, 3_600_000);
        usage(T, UsageEvents.Event.ACTIVITY_RESUMED);
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(false);
        svc.step();
        at(60_000);
        assertFalse(wentHome());
    }

    @Test
    public void backupWatcherIsAnAppOverlayAndGoesAwayWhenAccessibilityReturns() {
        TestEnv.addRule(T, 30, 3_600_000);
        svc.step();
        View w = backupWatcher();
        assertNotNull(w);
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) w.getLayoutParams();
        assertEquals(1, lp.width);
        assertEquals(1, lp.height);
        w.dispatchTouchEvent(TestEnv.touch(5));
        assertEquals(1, Util.realTouches);

        KickService.running = Robolectric.buildService(KickService.class).get();
        svc.step();
        assertNull(backupWatcher());
    }

    @Test
    public void backupWarningPillLetsTouchesThrough() {
        TestEnv.addRule(T, 30, 3_600_000);
        usage(T, UsageEvents.Event.ACTIVITY_RESUMED);
        svc.step();
        at(21_000);
        WindowManager.LayoutParams pill = null;
        for (View v : TestEnv.overlays(app)) {
            if (TestEnv.allText(v).contains("leaving")) pill = (WindowManager.LayoutParams) v.getLayoutParams();
        }
        assertNotNull(pill);
        assertTrue((pill.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0);
        // Android 12+ blocks touches through other apps' overlays above 0.8 opacity.
        assertTrue(pill.alpha <= 0.8f);
    }

    @Test
    public void startCommandIsSticky() {
        assertEquals(android.app.Service.START_STICKY, svc.onStartCommand(new Intent(), 0, 1));
    }
}
