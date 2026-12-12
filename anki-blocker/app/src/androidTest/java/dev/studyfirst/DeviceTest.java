package dev.studyfirst;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.InputStream;
import java.util.function.BooleanSupplier;
import android.os.ParcelFileDescriptor;
import android.content.Context;
import android.content.SharedPreferences;

/** Only run on a disposable emulator with a fresh AnkiDroid installation. */
public final class DeviceTest extends Instrumentation {
    private UiAutomation ui;
    private ContentResolver db;
    private boolean lockedLauncher;
    private static final String HOME = "com.elliot.lockedlauncher";
    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        lockedLauncher = arguments != null && "true".equals(arguments.getString("lockedLauncher"));
        start();
    }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            ui = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            db = getTargetContext().getContentResolver();
            check(android.os.Build.FINGERPRINT.contains("generic")
                    || android.os.Build.MODEL.contains("sdk_gphone")
                    || android.os.Build.MODEL.contains("sdk_phone"), "Emulator required");
            startCollection();
            SystemClock.sleep(1800);
            Anki anki = new Anki(db);
            check(anki.load(0).clear(), "Expected a fresh collection");
            seed("Capital of Peru?", "Lima");
            Anki.Queue q = anki.load(0);
            check(q.card != null && q.card.front.contains("Peru") && q.card.back.contains("Lima"),
                    "Read the scheduled front and back");
            anki.answer(q.card, 4);
            check(anki.load(0).clear(), "Verified grade in real AnkiDroid");
            exercisePlan(anki);
            exerciseRules(anki);
            if (lockedLauncher) prepareReboot();
            finish(Activity.RESULT_OK, result);
        } catch (Throwable error) {
            Log.e("StudyTest", tree(), error);
            result.putString("stream", Log.getStackTraceString(error) + "\n" + tree());
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private static final String MAIN = "am start -W -n dev.studyfirst/.MainActivity";
    private static final String TIMER = "am start -W -n dev.studyfirst.test/dev.studyfirst.SampleTimer";
    private static final String ANKI = "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n com.ichi2.anki/.IntentHandler";

    private void exercisePlan(Anki anki) throws Exception {
        Context ctx = getTargetContext();
        Plan plan = new Plan(ctx);
        check(!plan.active(), "Test app has a clean plan");
        seed("Capital of Japan?", "Tokyo");
        seed("Capital of Kenya?", "Nairobi");
        shell(MAIN);
        await(() -> tree().contains("Choose apps"), "Setup visible");
        String services = "dev.studyfirst/dev.studyfirst.StudyGuard";
        if (lockedLauncher) services += ":" + HOME + "/" + HOME + ".UninstallGuardService";
        shell("settings put secure enabled_accessibility_services " + services);
        shell("settings put secure accessibility_enabled 1");
        await(() -> StudyGuard.connected, "Accessibility connected");
        if (lockedLauncher) {
            home();
            shot("launcher");
            Rect timer = icon("A sample timer");
            // Use the same position after reboot, outside of instrumentation.
            Log.i("StudyTest", "TIMER_POSITION " + timer.centerX() + " " + timer.centerY());
            launchIcon("Study First");
            await(() -> tree().contains("Choose apps"), "Study First opens from Locked Launcher");
        } else shell(MAIN);
        tap("Choose apps");
        tap("A sample timer");
        tap("Use selection");
        await(() -> plan.targets().contains("dev.studyfirst.test"), "Picked test app");
        shot("setup");
        tap("Start daily plan");
        tap("Begin");
        await(() -> tree().contains("Show answer"), "Review only until completed");
        check(plan.locked() && !tree().contains("Edit daily plan"), "Plan cannot be edited");
        check(!plan.configure(false, 0L, "All decks", plan.targets()), "Reject stale settings save");
        if (lockedLauncher) {
            check(!plan.blocked(HOME), "Home is exempt");
            launchIcon("A sample timer");
            expectReview("A sample timer");
            shot("launcher-redirect");
            for (int i = 0; i < 3; i++) {
                launchIcon("AnkiDroid");
                expectReview("AnkiDroid");
            }
            launchIcon("Clock");
            await(() -> tree().contains(".deskclock |"), "Unselected Clock opens from Home");
            SystemClock.sleep(900);
            check(tree().contains(".deskclock |"), "Unselected Clock stays in front");
            launchIcon("Study First");
            await(() -> tree().contains("Show answer"), "Practice accessible directly while locked");
        }
        redirect(TIMER, "A sample timer");
        redirect(ANKI, "AnkiDroid");
        shot("question");
        shell("am start -W -a android.settings.SETTINGS");
        await(() -> tree().startsWith("com.android.settings |"), "Unselected Settings opens");
        shell(MAIN);
        await(() -> tree().contains("Show answer"), "Review resumed");
        for (int i = 0; i < 2; i++) {
            String expected = tree().contains("Japan") ? "Tokyo" : "Nairobi";
            check(!tree().contains(expected), "Answer hidden before reveal");
            tap("Show answer");
            await(() -> tree().contains(expected), "Revealed answer from provider");
            if (i == 0) shot("answer");
            tap("Easy");
            if (i == 0) {
                await(() -> tree().contains("Show answer"), "More cards remain");
                check(plan.locked(), "Partial practice is still locked");
            }
        }
        await(() -> tree().contains("caught up"), "Completion screen");
        check(!plan.locked() && new Plan(ctx).active() && !new Plan(ctx).locked(),
                "Completion receipt persisted");
        check(anki.load(0).clear(), "Real queue empty after both grades");
        shot("complete");
        if (lockedLauncher) launchIcon("A sample timer");
        else shell(TIMER);
        await(() -> tree().contains("Timer is available"), "Selected app unlocked");
        SystemClock.sleep(900);
        check(tree().contains("Timer is available"), "Selected app stays available");
        if (lockedLauncher) launchIcon("AnkiDroid");
        else shell(ANKI);
        await(() -> tree().startsWith("com.ichi2.anki |"), "AnkiDroid editor app unlocked");
        SystemClock.sleep(900);
        check(tree().startsWith("com.ichi2.anki |"), "AnkiDroid stays available");
        // Simulate a persisted receipt from yesterday without changing the device's clock.
        shell(MAIN);
        await(() -> tree().contains("Edit daily plan"), "Editable after completion");
        tap("Edit daily plan");
        await(() -> tree().contains("Choose apps"), "Plan settings returned");
        seed("Capital of Chile?", "Santiago");
        SharedPreferences prefs = ctx.getSharedPreferences("study-plan", Context.MODE_PRIVATE);
        prefs.edit().putLong("done", Plan.today() - 1).commit();
        check(plan.locked(), "Yesterday's receipt expired");
        clickIfPresent("Turn off daily plan");
        await(() -> tree().contains("Chile"), "Stale settings cannot deactivate plan");
        redirect(TIMER, "A sample timer");
        tap("Show answer");
        tap("Easy");
        await(() -> tree().contains("caught up"), "Second session unlocked");
        tap("Edit daily plan");
        tap("Turn off daily plan");
        await(() -> !plan.active(), "Daily plan can be disabled after review");
    }

    private void exerciseRules(Anki anki) throws Exception {
        Plan p = new Plan(getTargetContext());
        shell(MAIN);
        await(() -> tree().contains("Score & editing"), "Rule picker available");
        tap("Score & editing");
        await(() -> tree().contains("Daily goal + schedule"), "Combined conditions available");
        tap("Schedule");
        check(tree().contains("LOCAL EDITING HOURS"), "Schedule fields appear");
        tap("Schedule");
        tap("Save rules");
        await(() -> tree().contains("Choose apps"), "Rules saved");

        // A known review from a real card, with an injected missed outcome so that no
        // scheduler learning delay or clock manipulation is needed to test corrections.
        seed("Capital of France?", "Paris");
        Anki.Card card = anki.load(0).card;
        check(card != null && card.back.contains("Paris"), "Loaded correction fixture");
        anki.answer(card, 4);
        check(anki.load(0).clear(), "Scheduler cleared before score test");
        String secret = "Emulator only 4816";
        String hash = Password.create(secret.toCharArray());
        int minute = java.time.LocalTime.now().toSecondOfDay() / 60;
        int start = (minute + 1430) % 1440, end = (minute + 10) % 1440;
        check(p.saveRules(100, true, 1 << (Policy.WINDOW | Policy.PASSWORD), 127,
                start, end, hash), "Require both schedule and password");
        check(p.configure(true, 0, "All decks", p.targets()), "Activate typed mode");
        p.record(Plan.today(), card, false, false);
        shell(MAIN);
        await(() -> tree().contains("Check answer"), "Failed score opens a typed correction");
        check(p.windowOpen() && p.blocked(Anki.PACKAGE) && p.blocked("dev.studyfirst.test"),
                "Open schedule alone grants neither permission");
        tap("Enter password");
        enterText(secret);
        tap("Verify");
        await(() -> p.canEdit() && tree().contains("Open AnkiDroid"), "Password plus window opens editor");
        if (lockedLauncher) launchIcon("AnkiDroid");
        else shell(ANKI);
        await(() -> tree().startsWith("com.ichi2.anki |"), "AnkiDroid granted by editing rules");
        check(p.blocked("dev.studyfirst.test") && !p.canConfigure(), "Edit access leaves suite and plan locked");
        SystemClock.sleep(1000);
        if (lockedLauncher) launchIcon("A sample timer");
        else shell(TIMER);
        await(() -> tree().contains("Check answer"), "Low score still redirects selected app");
        tap("End password session");
        check(p.blocked(Anki.PACKAGE), "Editor relocks when password expires");
        enterText("Lyon");
        tap("Check answer");
        await(() -> tree().contains("Try this one again"), "Wrong typed answer rejected");
        tap("Continue");
        await(() -> tree().contains("Check answer"), "Correction offered again");
        enterText("  PARIS  ");
        tap("Check answer");
        await(() -> tree().contains("Correct"), "Correct typed answer accepted");
        tap("Continue");
        await(() -> tree().contains("caught up"), "Threshold met");
        check(p.score(Plan.today()).percent() == 100 && p.blocked(Anki.PACKAGE)
                && !p.blocked("dev.studyfirst.test"), "Score unlocks only chosen apps");
        check(anki.correction(card.key()).reps == card.reps + 1, "Corrections never reschedule the original");
        SystemClock.sleep(900);
        if (lockedLauncher) launchIcon("AnkiDroid");
        else shell(ANKI);
        await(() -> tree().contains("DECK EDITING LOCKED"), "Editor blocked even after practice");
    }

    private void home() throws Exception {
        shell("input keyevent KEYCODE_HOME");
        await(() -> tree().startsWith(HOME + " |") && tree().contains("A sample timer"),
                "Home displays Locked Launcher's grid");
        SystemClock.sleep(800);
        check(tree().startsWith(HOME + " |") && !tree().contains("Uninstall blocker is off"),
                "Stable Home with launcher guard enabled");
    }

    private Rect icon(String label) {
        AccessibilityNodeInfo root = ui.getRootInActiveWindow();
        if (root != null) {
            for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByText(label)) {
                if (n.isEditable() || !label.contentEquals(String.valueOf(n.getText()))
                        || !n.isVisibleToUser()) continue;
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                if (!r.isEmpty()) return r;
            }
        }
        return null;
    }

    private void launchIcon(String label) throws Exception {
        home();
        if (icon(label) == null) enterText(label);
        await(() -> icon(label) != null, "Found launcher icon for " + label);
        SystemClock.sleep(300);
        Rect r = icon(label);
        shell("input tap " + r.centerX() + " " + r.centerY());
        await(() -> !tree().isEmpty() && !tree().startsWith(HOME + " |"),
                "Left Locked Launcher by tapping " + label);
    }

    private void prepareReboot() throws Exception {
        // End with a pending review. The post-boot test uses normal Android input only.
        seed("Capital of Canada?", "Ottawa");
        Context ctx = getTargetContext();
        ctx.getSharedPreferences("study-plan", Context.MODE_PRIVATE).edit()
                .putLong("done", Plan.today() - 1).commit();
        launchIcon("A sample timer");
        await(() -> tree().contains("Canada") && tree().contains("is paused"),
                "Pending study plan enforced before reboot");
        home();
    }

    private void enterText(String text) {
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        await(() -> typeInto(ui.getRootInActiveWindow(), args), "Filled text field");
    }

    private boolean typeInto(AccessibilityNodeInfo n, Bundle args) {
        if (n == null) return false;
        if (n.isEditable()) return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        for (int i = 0; i < n.getChildCount(); i++) if (typeInto(n.getChild(i), args)) return true;
        return false;
    }

    private void redirect(String intent, String label) throws Exception {
        SystemClock.sleep(850);
        shell(intent);
        expectReview(label);
    }

    private void expectReview(String label) {
        await(() -> tree().startsWith("dev.studyfirst |") && tree().contains(label + " is paused")
                && tree().contains("Show answer"), "Redirected " + label + " to review");
    }

    private void shell(String command) throws Exception {
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))) {
            byte[] buffer = new byte[4096];
            while (in.read(buffer) != -1) { /* wait for command to exit */ }
        }
    }

    private void shot(String stage) throws Exception {
        shell("screencap -p /sdcard/studyfirst-" + stage + ".png");
    }

    private void tap(String text) {
        await(() -> clickIfPresent(text), "Tapped " + text);
        SystemClock.sleep(250);
    }

    private void await(BooleanSupplier condition, String message) {
        for (int i = 0; i < 80; i++) {
            if (condition.getAsBoolean()) {
                check(true, message);
                return;
            }
            SystemClock.sleep(150);
        }
        throw new AssertionError(message + " — " + tree());
    }

    private static void check(boolean ok, String description) {
        if (!ok) throw new AssertionError(description);
        Log.i("StudyTest", "PASS " + description);
    }

    private void startCollection() {
        for (int attempt = 0; attempt < 36; attempt++) {
            SystemClock.sleep(500);
            String screen = tree();
            if (attempt % 5 == 0) Log.i("StudyTest", screen);
            if (screen.contains("Start adding") || screen.contains("Default")) return;
            for (String s : new String[]{"Get started", "Start learning", "Continue", "Next",
                    "Not now", "No thanks", "Skip", "OK", "Don't allow", "Start using AnkiDroid"}) {
                if (clickIfPresent(s)) break;
            }
        }
    }

    private void seed(String front, String back) {
        ContentValues row = new ContentValues();
        try (Cursor models = db.query(Anki.uri("models"), new String[]{"_id", "name"}, null, null, null)) {
            while (models.moveToNext()) {
                if (models.getString(1).equals("Basic")) row.put("mid", models.getLong(0));
            }
        }
        check(row.containsKey("mid"), "Found Basic note type");
        row.put("flds", front + "\u001f" + back);
        check(db.insert(Anki.uri("notes"), row) != null, "Added fixture note");
    }

    private boolean clickIfPresent(String text) {
        AccessibilityNodeInfo root = ui.getRootInActiveWindow();
        if (root == null) return false;
        for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByText(text)) {
            if (!String.valueOf(n.getText()).trim().equalsIgnoreCase(text)
                    && !String.valueOf(n.getContentDescription()).trim().equalsIgnoreCase(text)) continue;
            while (n != null && !n.isClickable()) n = n.getParent();
            if (n != null) {
                if (!n.isVisibleToUser())
                    n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.getId());
                return n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
        }
        return false;
    }

    private String tree() {
        StringBuilder b = new StringBuilder();
        AccessibilityNodeInfo n = ui.getRootInActiveWindow();
        if (n != null) {
            b.append(n.getPackageName()).append(" | ");
            describe(n, b);
        }
        return b.toString();
    }
    private void describe(AccessibilityNodeInfo n, StringBuilder b) {
        if (n.getText() != null) b.append(n.getText()).append(" | ");
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo child = n.getChild(i);
            if (child != null) describe(child, b);
        }
    }
}
