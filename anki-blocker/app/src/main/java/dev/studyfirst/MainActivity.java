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
    private boolean resumed, configuring, lastConnected;
    private String blocked;
    private int generation;
    private long displayedDay;
    private final Runnable checkDay = new Runnable() {
        @Override public void run() {
            if (displayedDay != Plan.today()) {
                dismiss();
                configuring = false;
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
            if (!plan.locked()) v.secondary("Open AnkiDroid", this::openAnki);
            v.secondary("App permissions", () -> startActivity(new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))));
        }
        if (plan.locked()) recovery();
    }

    private void settings() {
        v.header(plan.active() ? "PLAN" : "SETUP");
        v.title("Practice before play");
        v.detail(v.page, "Clear the cards AnkiDroid has scheduled for you. Your apps and deck editing will reopen until 4 AM.");
        LinearLayout box = v.panel(PAPER, 16);
        v.caption(box, "DAILY PRACTICE", TEAL, 0);
        v.text(box, plan.name(), 21, INK, true, 5);
        v.action(box, "Choose decks", TEAL, PALE, 12, this::chooseDeck);
        v.caption(box, "PAUSED APPS", TEAL, 20);
        v.detail(box, selectedApps());
        v.action(box, "Choose apps", TEAL, PALE, 12, this::chooseApps);
        if (!StudyGuard.connected) {
            v.detail(v.page, "Enable Study First in Accessibility. It checks window package names to redirect paused apps. It does not read your screen text.");
            v.primary("Open Accessibility", this::accessibility);
        } else {
            v.detail(v.page, "Accessibility is on. While cards are due, review here. Editing decks and changing this plan will be paused.");
            v.primary(plan.active() ? "Done" : "Start daily plan", this::activate);
        }
        if (plan.active()) v.action(v.page, "Turn off daily plan", WARN, PAPER, 12, () -> {
            if (plan.configure(false, plan.deck(), plan.name(), plan.targets())) configuring = false;
            refresh();
        });
        else v.secondary("Open AnkiDroid", this::openAnki);
    }

    private String label(String pkg) {
        PackageManager pm = getPackageManager();
        try { return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString(); }
        catch (PackageManager.NameNotFoundException e) { return pkg; }
    }

    private String selectedApps() {
        Set<String> pkgs = plan.targets();
        if (pkgs.isEmpty()) return "Select at least one app. AnkiDroid is included automatically.";
        ArrayList<String> labels = new ArrayList<>();
        for (String pkg : pkgs) labels.add(label(pkg));
        labels.sort(String.CASE_INSENSITIVE_ORDER);
        return String.join(", ", labels) + " and AnkiDroid";
    }

    private void chooseApps() {
        if (plan.locked()) { refresh(); return; }
        dialog = AppPicker.dialog(this, v, plan.targets(), chosen -> {
            if (plan.active() && chosen.isEmpty()) toast("Keep at least one paused app.");
            else plan.configure(plan.active(), plan.deck(), plan.name(), chosen);
            refresh();
        });
        dialog.show();
    }

    private void chooseDeck() {
        if (plan.locked()) { refresh(); return; }
        work("Reading decks…", anki::decks, decks -> {
            if (plan.locked()) { refresh(); return; }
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
        if (plan.locked()) { refresh(); return; }
        if (plan.targets().isEmpty()) { toast("Choose an app to pause first."); return; }
        if (plan.active()) { configuring = false; refresh(); return; }
        dialog = new AlertDialog.Builder(this).setTitle("Begin daily practice?")
                .setMessage("You’ll review " + plan.name() + " here. Until you finish, Study First will redirect "
                        + selectedApps() + ". Plan changes will also wait. For recovery, you can turn off the service in Android Accessibility.")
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
                    if (!plan.locked()) v.secondary("Open AnkiDroid", this::openAnki);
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
            if (answer != null && day == Plan.today()) anki.answer(answer, grade);
            return anki.load(deck);
        }, queue -> showQueue(day, deck, queue));
    }

    private void showQueue(long day, long deck, Anki.Queue queue) {
        if (day != Plan.today() || !plan.locked()) { refresh(); return; }
        if (plan.finish(day, deck, queue)) { complete(); return; }
        if (queue.card == null) {
            v.header("PRACTICE DUE");
            v.title("Waiting for the next card");
            v.detail(v.page, "AnkiDroid still counts " + queue.due + " due, but none is ready to review. Checking again in one minute.");
            v.primary("Check now", this::refresh);
            int token = generation;
            main.postDelayed(() -> { if (resumed && token == generation) refresh(); }, 60000);
            recovery();
        } else review(queue, false);
    }

    private static CharSequence face(String html) {
        // Static formatting only. No WebView, script execution or network requests.
        String body = html.replaceAll("(?is)<(script|style)\\b[^>]*>.*?</\\1\\s*>", "")
                .replaceAll("(?is)<img\\b[^>]*>", " [image] ")
                .replaceAll("(?is)\\[sound:[^\\]]+\\]", " [audio] ");
        Spanned styled = Html.fromHtml(body, Html.FROM_HTML_MODE_COMPACT);
        return styled.toString().trim().isEmpty() ? "This card needs rich media." : styled;
    }

    private void review(Anki.Queue queue, boolean revealed) {
        Anki.Card card = queue.card;
        int token = ++generation;
        v.header(queue.due + " DUE");
        if (blocked != null) v.detail(v.page, label(blocked) + " is paused until practice is complete.");
        if (!StudyGuard.connected) {
            v.detail(v.page, "Blocking is off. Reconnect Study First to pause apps.");
            v.secondary("Open Accessibility", this::accessibility);
        }
        v.text(v.page, card.deck.name, 23, INK, true, 19);
        LinearLayout box = v.panel(PAPER, 14);
        v.caption(box, "QUESTION", TEAL, 0);
        TextView question = v.text(box, face(card.front), 23, INK, false, 14);
        question.setMinHeight(v.dp(revealed ? 55 : 135));
        if (!revealed) {
            v.primary("Show answer", () -> {
                if (token == generation && displayedDay == Plan.today()) review(queue, true);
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
                int grade = i + 1;
                Button b = v.action(grades, choices[i] + "\n" + card.intervals[i],
                        colors[i], backgrounds[i], 0, () -> {
                            if (token == generation) load(card, grade);
                        });
                b.setTextSize(14);
                b.setContentDescription(choices[i]);
            }
        }
        int count = plan.targets().size();
        if (StudyGuard.connected) v.detail(v.page, "Deck editing and " + count
                + (count == 1 ? " selected app are paused." : " selected apps are paused."));
    }

    private void complete() {
        blocked = null;
        v.header("COMPLETE");
        v.title("You’re caught up");
        LinearLayout box = v.panel(PALE, 18);
        v.caption(box, "UNLOCKED UNTIL 4 AM", TEAL, 0);
        v.text(box, plan.name(), 22, INK, true, 10);
        v.detail(box, "You can use your apps and edit cards in AnkiDroid.");
        v.primary("Open AnkiDroid", this::openAnki);
        v.secondary("Edit daily plan", () -> { configuring = true; refresh(); });
        if (!StudyGuard.connected) {
            v.detail(v.page, "Reconnect Accessibility before the next study day.");
            v.secondary("Open Accessibility", this::accessibility);
        }
    }

    private void recovery() {
        v.detail(v.page, "If you need to repair the collection, turn off Study First in Android Accessibility. Restore it after the repair.");
        v.secondary("Open Accessibility", this::accessibility);
    }

    private void openAnki() {
        if (plan.locked()) { refresh(); return; }
        Intent i = getPackageManager().getLaunchIntentForPackage(Anki.PACKAGE);
        if (i != null) startActivity(i);
        else toast("Install AnkiDroid first.");
    }
    private void accessibility() { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
}
