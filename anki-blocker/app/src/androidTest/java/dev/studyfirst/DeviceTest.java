package dev.studyfirst;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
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
    @Override public void onCreate(Bundle arguments) { super.onCreate(arguments); start(); }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            ui = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            db = getTargetContext().getContentResolver();
            check(android.os.Build.FINGERPRINT.contains("generic")
                    || android.os.Build.MODEL.contains("sdk_gphone")
                    || android.os.Build.MODEL.contains("sdk_phone"), "Emulator required");
            startCollection();
            Anki anki = new Anki(db);
            check(anki.load(0).clear(), "Expected a fresh collection");
            seed("Capital of Peru?", "Lima");
            Anki.Queue q = anki.load(0);
            check(q.card != null && q.card.front.contains("Peru") && q.card.back.contains("Lima"),
                    "Read the scheduled front and back");
            anki.answer(q.card, 4);
            check(anki.load(0).clear(), "Verified grade in real AnkiDroid");
            exercisePlan(anki);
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
        shell("settings put secure enabled_accessibility_services dev.studyfirst/dev.studyfirst.StudyGuard");
        shell("settings put secure accessibility_enabled 1");
        await(() -> StudyGuard.connected, "Accessibility connected");
        shell(MAIN);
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
        shell(TIMER);
        await(() -> tree().contains("Timer is available"), "Selected app unlocked");
        SystemClock.sleep(900);
        check(tree().contains("Timer is available"), "Selected app stays available");
        shell(ANKI);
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
        tap("Turn off daily plan");
        await(() -> tree().contains("Chile"), "Stale settings cannot deactivate plan");
        redirect(TIMER, "A sample timer");
        tap("Show answer");
        tap("Easy");
        await(() -> tree().contains("caught up"), "Second session unlocked");
        tap("Edit daily plan");
        tap("Turn off daily plan");
        await(() -> !plan.active(), "Daily plan can be disabled after review");
    }

    private void redirect(String intent, String label) throws Exception {
        SystemClock.sleep(850);
        shell(intent);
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
