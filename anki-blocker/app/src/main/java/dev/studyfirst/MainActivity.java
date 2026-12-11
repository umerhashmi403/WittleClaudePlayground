package dev.studyfirst;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Html;
import android.text.Spanned;
import android.util.Log;
import android.widget.Button;
import android.widget.EditText;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static dev.studyfirst.Views.*;

public final class MainActivity extends Activity {
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private Plan plan;
    private Anki anki;
    private Views v;
    private AlertDialog dialog;
    private boolean resumed, configuring, lastConnected, lastEdit, lastAuth;
    private String blocked;
    private int generation;
    private long displayedDay;
    private final Runnable checkDay = new Runnable() {
        @Override public void run() {
            if (displayedDay != Plan.today()) {
                dismiss();
                configuring = false;
                refresh();
            } else if (plan.active() && (lastEdit != plan.canEdit() || lastAuth != plan.authenticated())) {
                dismiss();
                if (!plan.canConfigure()) configuring = false;
                refresh();
            } else if (lastConnected != StudyGuard.connected && !plan.locked()
                    && (dialog == null || !dialog.isShowing())) {
                refresh();
            }
            if (resumed) main.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        plan = new Plan(this);
        anki = new Anki(getContentResolver());
        v = new Views(this);
        readBlocked(getIntent());
    }

    private void readBlocked(Intent i) {
        // A launch extra may only change the explanatory label. It grants no access.
        String label = i.getStringExtra("blocked");
        blocked = label != null && plan.blocked(label) ? label : null;
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        readBlocked(intent);
        if (resumed) refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        refresh();
        main.post(checkDay);
    }

    @Override protected void onPause() {
        resumed = false;
        generation++;
        main.removeCallbacksAndMessages(null);
        dismiss();
        super.onPause();
    }

    private void dismiss() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    private boolean granted() {
        return checkSelfPermission(Anki.PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    private void refresh() {
        generation++;
        displayedDay = Plan.today();
        lastConnected = StudyGuard.connected;
        lastAuth = plan.authenticated();
        lastEdit = plan.canEdit();
        if (!plan.canConfigure()) configuring = false;
        if (plan.locked()) {
            configuring = false;
            if (!granted()) permissionScreen();
            else load(null, 0);
        } else if (plan.active() && !configuring) complete();
        else if (!granted()) permissionScreen();
        else settings();
    }

    private void permissionScreen() {
        v.header(plan.locked() ? "PRACTICE DUE" : "SETUP");
        v.title("Connect AnkiDroid");
        LinearLayout box = v.panel(PAPER, 16);
        v.caption(box, "YOUR COLLECTION", TEAL, 0);
        v.detail(box, "Open AnkiDroid first and prepare your decks. Study First uses its database permission to show cards and save your grades.");
        v.detail(box, "Your cards stay on this device. Use AnkiDroid for your usual sync.");
        if (getPackageManager().getLaunchIntentForPackage(Anki.PACKAGE) == null) {
            v.primary("Get AnkiDroid", () -> {
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(
                        "https://play.google.com/store/apps/details?id=com.ichi2.anki"))); }
                catch (Exception error) { toast("Install AnkiDroid, then return here."); }
            });
        } else {
            v.primary("Allow AnkiDroid access", () -> requestPermissions(new String[]{Anki.PERMISSION}, 1));
            if (plan.canEdit()) v.secondary("Open AnkiDroid", this::openAnki);
            v.secondary("App permissions", () -> startActivity(new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))));
        }
        if (plan.active()) recovery();
    }

    private void settings() {
        v.header(plan.active() ? "PLAN" : "SETUP");
        v.title("Practice before play");
        v.detail(v.page, "Clear your AnkiDroid queue and reach your score to unlock your selected apps until 4 AM.");
        LinearLayout box = v.panel(PAPER, 16);
        v.caption(box, "DAILY PRACTICE", TEAL, 0);
        v.text(box, plan.name(), 21, INK, true, 5);
        v.action(box, "Choose decks", TEAL, PALE, 12, this::chooseDeck);
        v.caption(box, "PAUSED APPS", TEAL, 20);
        v.detail(box, selectedApps());
        v.action(box, "Choose apps", TEAL, PALE, 12, this::chooseApps);
        v.caption(box, "GOAL & DECK EDITING", TEAL, 20);
        v.detail(box, plan.threshold() + "% minimum  ·  " + (plan.typed() ? "Typed answers" : "Self-graded"));
        v.detail(box, ruleSummary());
        v.action(box, "Score & editing", TEAL, PALE, 12, () -> {
            if (plan.canConfigure()) startActivity(new Intent(this, RulesActivity.class));
        });
        if (!StudyGuard.connected) {
            v.detail(v.page, "Enable Study First in Accessibility. It checks window package names to redirect paused apps. It does not read your screen text.");
            v.primary("Open Accessibility", this::accessibility);
        } else {
            v.detail(v.page, "Accessibility is on. Review here to earn credit. The editing rules control access to the entire AnkiDroid app.");
            v.primary(plan.active() ? "Done" : "Start daily plan", this::activate);
        }
        if (plan.active()) v.action(v.page, "Turn off daily plan", WARN, PAPER, 12, () -> {
            if (plan.configure(false, plan.deck(), plan.name(), plan.targets())) configuring = false;
            refresh();
        });
        else v.secondary("Open AnkiDroid", this::openAnki);
        Protection.show(this, v);
    }

    private String label(String pkg) {
        PackageManager pm = getPackageManager();
        try { return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString(); }
        catch (PackageManager.NameNotFoundException e) { return pkg; }
    }

    private String selectedApps() {
        Set<String> pkgs = plan.targets();
        if (pkgs.isEmpty()) return "Choose at least one app. AnkiDroid uses separate editing rules.";
        ArrayList<String> labels = new ArrayList<>();
        for (String pkg : pkgs) labels.add(label(pkg));
        labels.sort(String.CASE_INSENSITIVE_ORDER);
        return String.join(", ", labels);
    }

    private void chooseApps() {
        if (!plan.canConfigure()) { refresh(); return; }
        dialog = AppPicker.dialog(this, v, plan.targets(), chosen -> {
            if (plan.active() && chosen.isEmpty()) toast("Keep at least one paused app.");
            else plan.configure(plan.active(), plan.deck(), plan.name(), chosen);
            refresh();
        });
        dialog.show();
    }

    private void chooseDeck() {
        if (!plan.canConfigure()) { refresh(); return; }
        work("Reading decks…", anki::decks, decks -> {
            if (!plan.canConfigure()) { refresh(); return; }
            settings();
            String[] names = new String[decks.size() + 1];
            names[0] = "All decks";
            int index = 0;
            for (int i = 0; i < decks.size(); i++) {
                Anki.Deck d = decks.get(i);
                names[i + 1] = d.name + "  ·  " + d.due() + " due";
                if (d.id == plan.deck()) index = i + 1;
            }
            dialog = new AlertDialog.Builder(this).setTitle("Daily practice")
                    .setSingleChoiceItems(names, index, (d, which) -> {
                        long id = which == 0 ? 0 : decks.get(which - 1).id;
                        String name = which == 0 ? names[0] : decks.get(which - 1).name;
                        plan.configure(plan.active(), id, name, plan.targets());
                        d.dismiss();
                        refresh();
                    }).setNegativeButton("Cancel", null).show();
        });
    }

    private void activate() {
        if (!plan.canConfigure()) { refresh(); return; }
        if (plan.targets().isEmpty()) { toast("Choose an app to pause first."); return; }
        if (plan.active()) { configuring = false; refresh(); return; }
        dialog = new AlertDialog.Builder(this).setTitle("Begin daily practice?")
                .setMessage("You’ll review " + plan.name() + " here. Until you finish, Study First will redirect "
                        + selectedApps() + ". Your target is " + plan.threshold() + "%. AnkiDroid opens under these rules — "
                        + ruleSummary() + ". Plan changes require the goal, editing access and any configured password.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Begin", (d, which) -> {
                    long deck = plan.deck();
                    long day = Plan.today();
                    work("Checking the collection…", () -> anki.load(deck), queue -> {
                        if (StudyGuard.connected && day == Plan.today() &&
                                plan.configure(true, deck, plan.name(), plan.targets())) showQueue(day, deck, queue);
                        else refresh();
                    });
                }).show();
    }

    private <T> void work(String title, Callable<T> task, Consumer<T> done) {
        int token = ++generation;
        v.header("ANKIDROID");
        v.title(title);
        WORK.execute(() -> {
            try {
                T value = task.call();
                main.post(() -> {
                    if (resumed && token == generation) done.accept(value);
                });
            } catch (Exception e) {
                Log.w("StudyFirst", "Provider operation failed: " + e.getClass().getSimpleName());
                main.post(() -> {
                    if (!resumed || token != generation) return;
                    v.header("CHECK CONNECTION");
                    v.title("Couldn’t confirm your queue");
                    v.detail(v.page, "Check that AnkiDroid is set up, the selected deck still exists, and database access is allowed. A failed check never unlocks a plan.");
                    v.primary("Try again", this::refresh);
                    if (plan.canEdit()) v.secondary("Open AnkiDroid", this::openAnki);
                    else recovery();
                });
            }
        });
    }

    private void load(Anki.Card answer, int grade) {
        long day = Plan.today();
        long deck = plan.deck();
        if (answer != null && day != displayedDay) { refresh(); return; }
        work(answer == null ? "Checking today’s cards…" : "Saving grade…", () -> {
            if (answer != null && day == Plan.today()) {
                anki.answer(answer, grade);
                plan.record(day, answer, grade >= 3, false);
            }
            return anki.load(deck);
        }, queue -> showQueue(day, deck, queue));
    }

    private void showQueue(long day, long deck, Anki.Queue queue) {
        if (day != Plan.today() || !plan.locked()) { refresh(); return; }
        if (plan.finish(day, deck, queue)) { complete(); return; }
        if (queue.clear()) {
            Plan.Score score = plan.score(day);
            if (!score.missed.isEmpty()) {
                String key = score.missed.iterator().next();
                work("Loading a correction…", () -> anki.correction(key), card -> {
                    if (day == Plan.today() && plan.locked()) review(card, 0, true, false);
                    else refresh();
                });
            } else {
                v.header("REVIEW NEEDED");
                v.title("No verified grades");
                v.detail(v.page, "Previously due cards disappeared without a Study First grade. Check the selected deck and sync before trying again.");
                v.primary("Check again", this::refresh);
                editActions();
            }
            return;
        }
        if (queue.card == null) {
            v.header("PRACTICE DUE");
            v.title("Waiting for the next card");
            v.detail(v.page, "AnkiDroid still counts " + queue.due + " due, but none is ready to review. Checking again in one minute.");
            v.primary("Check now", this::refresh);
            int token = generation;
            main.postDelayed(() -> { if (resumed && token == generation) refresh(); }, 60000);
            editActions();
        } else review(queue.card, queue.due, false, false);
    }

    private static CharSequence face(String html) {
        // Static formatting only. No WebView, script execution or network requests.
        String body = html.replaceAll("(?is)<(script|style)\\b[^>]*>.*?</\\1\\s*>", "")
                .replaceAll("(?is)<img\\b[^>]*>", " [image] ")
                .replaceAll("(?is)\\[sound:[^\\]]+\\]", " [audio] ");
        Spanned styled = Html.fromHtml(body, Html.FROM_HTML_MODE_COMPACT);
        return styled.toString().trim().isEmpty() ? "This card needs rich media." : styled;
    }


    private String ruleSummary() {
        ArrayList<String> ways = new ArrayList<>();
        for (int i = 1; i <= 7; i++)
            if ((plan.rules() & (1 << i)) != 0) ways.add(Policy.LABELS[i]);
        String summary = String.join(" or ", ways);
        if (Policy.uses(plan.rules(), Policy.WINDOW)) {
            String[] names = {"Mon","Tue","Wed","Thu","Fri","Sat","Sun"};
            ArrayList<String> days = new ArrayList<>();
            for (int i = 0; i < 7; i++) if ((plan.days() & (1 << i)) != 0) days.add(names[i]);
            summary += "\n" + (days.size() == 7 ? "Every day" : String.join(", ", days))
                    + "  " + RulesActivity.clock(plan.start()) + "–" + RulesActivity.clock(plan.end());
        }
        return summary;
    }

    private String scoreText() {
        Plan.Score s = plan.score(Plan.today());
        return (s.total() == 0 ? "No graded cards" : s.passed.size() + " of " + s.total()
                + " correct  ·  " + s.percent() + "%") + "  ·  Goal " + plan.threshold() + "%";
    }

    private void review(Anki.Card card, int due, boolean correction, boolean revealed) {
        int token = ++generation;
        v.header(correction ? "CORRECTION" : due + " DUE");
        if (blocked != null) v.detail(v.page, label(blocked) + (Anki.PACKAGE.equals(blocked)
                ? " is paused by your editing rules." : " is paused until you reach your daily goal."));
        if (!StudyGuard.connected) {
            v.detail(v.page, "Blocking is off. Reconnect Study First to pause apps.");
            v.secondary("Open Accessibility", this::accessibility);
        }
        v.text(v.page, card.deck.name, 23, INK, true, 19);
        v.detail(v.page, scoreText());
        if (correction) v.detail(v.page, "Retry a missed card to raise your score. Corrections do not reschedule cards in Anki.");
        LinearLayout box = v.panel(PAPER, 14);
        v.caption(box, "QUESTION", TEAL, 0);
        TextView question = v.text(box, face(card.front), 23, INK, false, 14);
        question.setMinHeight(v.dp(revealed ? 48 : 85));
        if (plan.typed()) {
            EditText input = new EditText(this);
            input.setHint("Your answer");
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            input.setSingleLine();
            input.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
            v.add(box, input, 10);
            v.primary("Check answer", () -> {
                if (token != generation || displayedDay != Plan.today()) { refresh(); return; }
                if (Policy.normalized(input.getText().toString()).isEmpty()) { input.setError("Enter an answer"); return; }
                boolean correct = Policy.matches(face(card.back).toString(), input.getText().toString());
                grade(card, correction, correct ? 3 : 1, true);
            });
        } else if (!revealed) {
            v.primary("Show answer", () -> {
                if (token == generation && displayedDay == Plan.today()) review(card, due, correction, true);
                else refresh();
            });
        } else {
            v.caption(box, "ANSWER", TEAL, 14);
            v.text(box, face(card.back), 22, INK, false, 10);
            LinearLayout grades = v.row(v.page, 16);
            String[] choices = {"Again", "Hard", "Good", "Easy"};
            int[] backgrounds = {0xfff9e1d7, 0xfffbebc8, PALE, 0xffdce9f7};
            int[] colors = {WARN, 0xff754e0e, TEAL, 0xff234d79};
            for (int i = 0; i < 4; i++) {
                if (correction && (i == 1 || i == 3)) continue;
                int ease = i + 1;
                Button b = v.action(grades, choices[i] + (correction ? "" : "\n" + card.intervals[i]),
                        colors[i], backgrounds[i], 0, () -> {
                            if (token == generation) grade(card, correction, ease, false);
                        });
                b.setTextSize(14);
                b.setContentDescription(choices[i]);
            }
        }
        editActions();
    }

    private void grade(Anki.Card card, boolean correction, int ease, boolean showResult) {
        if (!plan.locked() || Plan.today() != displayedDay) { refresh(); return; }
        if (!showResult && !correction) { load(card, ease); return; }
        long day = displayedDay;
        work("Saving answer…", () -> {
            if (day != Plan.today()) return false;
            if (!correction) anki.answer(card, ease);
            plan.record(day, card, ease >= 3, correction);
            return true;
        }, saved -> {
            if (!saved || day != Plan.today() || !showResult) { refresh(); return; }
            v.header("REVIEW");
            v.title(ease >= 3 ? "Correct" : "Try this one again");
            LinearLayout box = v.panel(PAPER, 15);
            v.caption(box, "ANSWER", TEAL, 0);
            v.text(box, face(card.back), 23, INK, false, 10);
            v.detail(v.page, scoreText());
            v.primary("Continue", this::refresh);
        });
    }

    private void editActions() {
        LinearLayout box = v.panel(PAPER, 15);
        v.caption(box, plan.canEdit() ? "DECK EDITING OPEN" : "DECK EDITING LOCKED", TEAL, 0);
        v.detail(box, ruleSummary());
        if (plan.canEdit()) v.secondary("Open AnkiDroid", this::openAnki);
        if (plan.needsPassword()) {
            if (plan.authenticated()) {
                v.secondary("End password session", () -> { Plan.endSession(); refresh(); });
            } else v.secondary("Enter password", this::password);
        }
    }

    private void password() {
        if (plan.waitSeconds() > 0) { toast("Try again in " + plan.waitSeconds() + " seconds."); return; }
        LinearLayout form = v.column();
        form.setPadding(v.dp(20), 0, v.dp(20), 0);
        v.detail(form, "Grants the password condition for five minutes or until the screen turns off. Your paused apps still require the daily goal.");
        EditText field = RulesActivity.passwordField(v, form, "Editing password");
        dialog = new AlertDialog.Builder(this).setTitle("Editing password").setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Verify", (d, i) -> {
                    char[] secret = RulesActivity.take(field);
                    work("Checking password…", () -> plan.authenticate(secret), ok -> {
                        if (!ok) toast("Password not accepted.");
                        refresh();
                    });
                }).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    private void complete() {
        lastEdit = plan.canEdit();
        lastAuth = plan.authenticated();
        blocked = null;
        v.header("COMPLETE");
        v.title("You’re caught up");
        LinearLayout box = v.panel(PALE, 18);
        v.caption(box, "APPS UNLOCKED UNTIL 4 AM", TEAL, 0);
        v.text(box, plan.name(), 22, INK, true, 10);
        v.detail(box, scoreText());
        editActions();
        if (plan.canConfigure()) v.secondary("Edit daily plan", () -> { configuring = true; refresh(); });
        else v.detail(v.page, "Changing your plan requires editing access and any configured password.");
        if (!StudyGuard.connected) {
            v.detail(v.page, "Reconnect Accessibility before the next study day.");
            v.secondary("Open Accessibility", this::accessibility);
        }
    }

    private void recovery() {
        v.detail(v.page, "For repairs, use an authorized SettingsGate unlock before changing monitored permissions. A missing permission may trigger its lockdown.");
        editActions();
    }

    private void openAnki() {
        if (!plan.canEdit()) { refresh(); return; }
        Intent i = getPackageManager().getLaunchIntentForPackage(Anki.PACKAGE);
        if (i != null) startActivity(i);
        else toast("Install AnkiDroid first.");
    }
    private void accessibility() { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
}
