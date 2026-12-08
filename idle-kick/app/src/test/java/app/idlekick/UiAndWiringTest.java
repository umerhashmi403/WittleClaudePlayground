package app.idlekick;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.app.Application;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowToast;

import java.util.List;

/** Screens, boot/restart wiring, and manifest declarations. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class UiAndWiringTest {

    private static final String T = "jp.target";
    private Application app;

    @Before
    public void setUp() {
        TestEnv.reset();
        app = (Application) TestEnv.ctx();
        TestEnv.addLauncherApp(T, "Target");
        TestEnv.addLauncherApp("com.android.dialer", "Phone");
        TestEnv.addLauncherApp("jp.other", "Other");
        TestEnv.setHomeApp("com.example.launcher");
    }

    private Button button(android.view.View root, String text) {
        for (Button b : TestEnv.find(root, Button.class)) {
            if (b.getText().toString().equals(text)) return b;
        }
        throw new AssertionError("no button '" + text + "' in:\n" + TestEnv.allText(root));
    }

    private static EditText onlyEdit(AlertDialog d) {
        List<EditText> e = TestEnv.find(d.getWindow().getDecorView(), EditText.class);
        assertEquals(1, e.size());
        return e.get(0);
    }

    // ------------------------------------------------------------------ main screen

    @Test
    public void mainScreenShowsRulesKeyAndStartsTheAlwaysOnService() {
        TestEnv.addRule(T, 30, 3_600_000);
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        TestEnv.idleMain();
        String text = TestEnv.allText(a.getWindow().getDecorView());
        assertTrue(text, text.contains("Ends in"));
        assertTrue(text.contains(Util.taskerKey(app)));
        assertTrue(text.contains("Accessibility enforcer"));
        assertEquals(GuardService.class.getName(),
                shadowOf(app).getNextStartedService().getComponent().getClassName());
        assertNotNull(app.getSystemService(JobScheduler.class).getPendingJob(1));
    }

    @Test
    public void addTimeDialogExtendsTheRule() {
        Rules.Rule r = TestEnv.addRule(T, 30, 3_600_000);
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        TestEnv.idleMain();
        button(a.getWindow().getDecorView(), "+ Time").performClick();
        AlertDialog d = ShadowAlertDialog.getLatestAlertDialog();
        onlyEdit(d).setText("2");                       // unit spinner defaults to hours
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        TestEnv.idleMain(); // dialog button handlers run on the next main-loop turn
        assertEquals(3 * 3_600_000L, Rules.get(app).find(r.id).totalMs);
    }

    @Test
    public void addTimeDialogRejectsOverflowingAmounts() {
        Rules.Rule r = TestEnv.addRule(T, 30, 3_600_000);
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        TestEnv.idleMain();
        button(a.getWindow().getDecorView(), "+ Time").performClick();
        AlertDialog d = ShadowAlertDialog.getLatestAlertDialog();
        onlyEdit(d).setText("999999999999999");
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        TestEnv.idleMain(); // dialog button handlers run on the next main-loop turn
        assertEquals(3_600_000L, Rules.get(app).find(r.id).totalMs);
        assertTrue(ShadowToast.getTextOfLatestToast().contains("366 days"));
    }

    @Test
    public void shorterIdleDialogRefusesToLoosen() {
        Rules.Rule r = TestEnv.addRule(T, 30, 3_600_000);
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        TestEnv.idleMain();
        button(a.getWindow().getDecorView(), "Shorter idle").performClick();
        AlertDialog d = ShadowAlertDialog.getLatestAlertDialog();
        onlyEdit(d).setText("60");
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        TestEnv.idleMain(); // dialog button handlers run on the next main-loop turn
        assertEquals(30, Rules.get(app).find(r.id).idleSec);

        button(a.getWindow().getDecorView(), "Shorter idle").performClick();
        d = ShadowAlertDialog.getLatestAlertDialog();
        onlyEdit(d).setText("12");
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        TestEnv.idleMain(); // dialog button handlers run on the next main-loop turn
        assertEquals(12, Rules.get(app).find(r.id).idleSec);
    }

    @Test
    public void ruleCardsHaveNoRemoveOrCancelControls() {
        TestEnv.addRule(T, 30, 3_600_000);
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        TestEnv.idleMain();
        for (Button b : TestEnv.find(a.getWindow().getDecorView(), Button.class)) {
            String t = b.getText().toString().toLowerCase();
            assertFalse(t, t.contains("remove") || t.contains("cancel") || t.contains("delete")
                    || t.contains("stop") || t.contains("end"));
        }
    }

    // ------------------------------------------------------------------ rule picker

    private ListView pickerList(NewRuleActivity a) throws InterruptedException {
        ListView lv = TestEnv.find(a.getWindow().getDecorView(), ListView.class).get(0);
        for (int i = 0; i < 50 && lv.getAdapter().getCount() == 0; i++) {   // apps load off-thread
            Thread.sleep(20);
            TestEnv.idleMain();
        }
        return lv;
    }

    @Test
    public void pickerOffersOnlyLockableApps() throws Exception {
        NewRuleActivity a = Robolectric.buildActivity(NewRuleActivity.class).setup().get();
        ListView lv = pickerList(a);
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < lv.getAdapter().getCount(); i++) {
            names.append(TestEnv.allText(lv.getAdapter().getView(i, null, lv)));
        }
        assertTrue(names.toString(), names.toString().contains(T));
        assertTrue(names.toString().contains("jp.other"));
        assertFalse("phone app must not be lockable", names.toString().contains("com.android.dialer"));
    }

    @Test
    public void pickerCreatesARuleAfterConfirmation() throws Exception {
        NewRuleActivity a = Robolectric.buildActivity(NewRuleActivity.class).setup().get();
        ListView lv = pickerList(a);
        int idx = -1;
        for (int i = 0; i < lv.getAdapter().getCount(); i++) {
            if (TestEnv.allText(lv.getAdapter().getView(i, null, lv)).contains(T)) idx = i;
        }
        lv.performItemClick(lv.getAdapter().getView(idx, null, lv), idx, idx);
        button(a.getWindow().getDecorView(), "Start rule…").performClick();
        AlertDialog d = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(TestEnv.allText(d.getWindow().getDecorView()).contains("can't be cancelled"));
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        TestEnv.idleMain(); // dialog button handlers run on the next main-loop turn
        List<Rules.Rule> r = Rules.get(app).snapshot();
        assertEquals(1, r.size());
        assertEquals(T, r.get(0).pkgs[0]);
        assertEquals(3_600_000L, r.get(0).totalMs); // default: 1 hour
        assertTrue(a.isFinishing());
    }

    @Test
    public void pickerRejectsTooLongDurations() throws Exception {
        NewRuleActivity a = Robolectric.buildActivity(NewRuleActivity.class).setup().get();
        ListView lv = pickerList(a);
        lv.performItemClick(lv.getAdapter().getView(0, null, lv), 0, 0);
        List<EditText> edits = TestEnv.find(a.getWindow().getDecorView(), EditText.class);
        edits.get(1).setText("9999999999999"); // [search, amount, idle]
        button(a.getWindow().getDecorView(), "Start rule…").performClick();
        assertTrue(ShadowToast.getTextOfLatestToast().contains("366 days"));
        assertEquals(0, Rules.get(app).snapshot().size());
    }

    @Test
    public void addAppsModeAddsToExistingRuleAndHidesItsApps() throws Exception {
        Rules.Rule r = TestEnv.addRule(T, 30, 3_600_000);
        Intent i = new Intent(app, NewRuleActivity.class).putExtra(NewRuleActivity.EXTRA_RULE, r.id);
        NewRuleActivity a = Robolectric.buildActivity(NewRuleActivity.class, i).setup().get();
        ListView lv = pickerList(a);
        assertEquals(1, lv.getAdapter().getCount());  // only jp.other left
        lv.performItemClick(lv.getAdapter().getView(0, null, lv), 0, 0);
        button(a.getWindow().getDecorView(), "Add to rule…").performClick();
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        TestEnv.idleMain(); // dialog button handlers run on the next main-loop turn
        assertEquals(2, Rules.get(app).find(r.id).pkgs.length);
    }

    @Test
    public void addAppsModeClosesIfRuleAlreadyEnded() {
        Intent i = new Intent(app, NewRuleActivity.class).putExtra(NewRuleActivity.EXTRA_RULE, 12345L);
        ActivityController<NewRuleActivity> c = Robolectric.buildActivity(NewRuleActivity.class, i).create();
        assertTrue(c.get().isFinishing());
    }

    // ------------------------------------------------------------------ restart wiring

    @Test
    public void wakeActivityStartsServiceAndCloses() {
        WakeActivity a = Robolectric.buildActivity(WakeActivity.class).create().get();
        assertTrue(a.isFinishing());
        assertEquals(GuardService.class.getName(),
                shadowOf(app).getNextStartedService().getComponent().getClassName());
    }

    @Test
    public void bootStartsServiceAndSchedulesWatchdogJob() {
        new BootReceiver().onReceive(app, new Intent(Intent.ACTION_BOOT_COMPLETED));
        assertEquals(GuardService.class.getName(),
                shadowOf(app).getNextStartedService().getComponent().getClassName());
        android.app.job.JobInfo job = app.getSystemService(JobScheduler.class).getPendingJob(1);
        assertNotNull(job);
        assertTrue(job.isPeriodic());
        assertTrue(job.isPersisted());
    }

    @Test
    public void deviceAdminWarnsOnlyWhileRulesRun() {
        assertEquals(null, new AdminReceiver().onDisableRequested(app, new Intent()));
        TestEnv.addRule(T, 30, 3_600_000);
        assertNotNull(new AdminReceiver().onDisableRequested(app, new Intent()));
    }

    // ------------------------------------------------------------------ manifest

    @Test
    public void manifestDeclaresWhatTheEnforcersNeed() throws Exception {
        PackageManager pm = app.getPackageManager();
        ServiceInfo kick = pm.getServiceInfo(new ComponentName(app, KickService.class), 0);
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", kick.permission);
        ServiceInfo guard = pm.getServiceInfo(new ComponentName(app, GuardService.class), 0);
        assertFalse(guard.exported);
        ActivityInfo rr = pm.getReceiverInfo(new ComponentName(app, RuleReceiver.class), 0);
        assertTrue(rr.exported);  // Tasker needs it; protected by the key instead
        ActivityInfo admin = pm.getReceiverInfo(new ComponentName(app, AdminReceiver.class), 0);
        assertEquals("android.permission.BIND_DEVICE_ADMIN", admin.permission);
        String[] perms = pm.getPackageInfo(app.getPackageName(), PackageManager.GET_PERMISSIONS)
                .requestedPermissions;
        List<String> p = java.util.Arrays.asList(perms);
        for (String need : new String[]{"android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
                "android.permission.SYSTEM_ALERT_WINDOW", "android.permission.PACKAGE_USAGE_STATS",
                "android.permission.RECEIVE_BOOT_COMPLETED"}) {
            assertTrue(need, p.contains(need));
        }
        assertFalse("no ADB-only permissions", p.contains("android.permission.WRITE_SECURE_SETTINGS"));
    }
}
