package dev.studyfirst;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

final class Plan {
    private final SharedPreferences prefs;
    private static volatile long passwordUntil, passwordDay, sessionGeneration;
    static final long SESSION_MS = 5 * 60_000L;
    static final String SETTINGS_GATE = "app.settingsgate";

    Plan(Context ctx) { prefs = ctx.getSharedPreferences("study-plan", Context.MODE_PRIVATE); }
    static long today() { return Policy.day(ZonedDateTime.now()); }
    boolean active() { return prefs.getBoolean("active", false); }
    long deck() { return prefs.getLong("deck", 0); }
    String name() { return prefs.getString("name", "All decks"); }
    Set<String> targets() { return new HashSet<>(prefs.getStringSet("apps", Collections.emptySet())); }
    int threshold() { return (int)prefs.getLong("percent", 80); }
    boolean typed() { return prefs.getBoolean("typed", false); }
    int rules() { return (int)prefs.getLong("rules", Policy.DEFAULT_RULES); }
    int days() { return (int)prefs.getLong("days", 127); }
    int start() { return (int)prefs.getLong("start", 18 * 60); }
    int end() { return (int)prefs.getLong("end", 20 * 60); }
    boolean needsPassword() { return Policy.uses(rules(), Policy.PASSWORD); }
    String verifier() { return prefs.getString("verifier", ""); }
    boolean locked() { return Policy.locked(active(), prefs.getLong("done", Policy.NEVER), today()); }
    boolean authenticated() {
        return passwordUntil > SystemClock.elapsedRealtime() && passwordDay == today();
    }
    static synchronized void endSession() { sessionGeneration++; passwordUntil = 0; }
    static long sessionRemaining() {
        long left = passwordUntil - SystemClock.elapsedRealtime();
        return left > 0 ? left : Long.MAX_VALUE;
    }
    long waitSeconds() {
        return Math.max(0, (prefs.getLong("retryAt", 0) - System.currentTimeMillis() + 999) / 1000);
    }
    boolean authenticate(char[] pass) throws java.security.GeneralSecurityException {
        if (waitSeconds() > 0) { java.util.Arrays.fill(pass, (char)0); return false; }
        long generation = sessionGeneration;
        long started = today();
        String hash = verifier();
        if (!Password.verify(hash, pass)) {
            long attempts = Math.min(10, prefs.getLong("failures", 0) + 1);
            long delay = attempts < 3 ? 0 : Math.min(300, 5L << (attempts - 3));
            prefs.edit().putLong("failures", attempts)
                    .putLong("retryAt", System.currentTimeMillis() + delay * 1000).apply();
            return false;
        }
        synchronized (Plan.class) {
            if (!hash.equals(verifier()) || generation != sessionGeneration || started != today()) return false;
            prefs.edit().remove("failures").remove("retryAt").apply();
            passwordDay = started;
            passwordUntil = SystemClock.elapsedRealtime() + SESSION_MS;
        }
        return true;
    }
    boolean windowOpen() { return Policy.inWindow(days(), start(), end(), ZonedDateTime.now()); }
    boolean canEdit() {
        return !active() || Policy.allows(rules(), !locked(), windowOpen(), authenticated());
    }
    boolean canConfigure() {
        return !active() || (!locked() && canEdit() && (!needsPassword() || authenticated()));
    }
    boolean blocked(String pkg) {
        if (!active() || pkg.equals(SETTINGS_GATE)) return false;
        if (pkg.equals(Anki.PACKAGE)) return !canEdit();
        return locked() && prefs.getStringSet("apps", Collections.emptySet()).contains(pkg);
    }

    // Every write rechecks eligibility, including stale dialogs across a day or window boundary.
    boolean configure(boolean enable, long deck, String name, Set<String> apps) {
        if (!canConfigure() || (enable && apps.isEmpty()) || apps.contains(SETTINGS_GATE)
                || apps.contains(Anki.PACKAGE) || apps.contains("dev.studyfirst")) return false;
        SharedPreferences.Editor edit = prefs.edit().putBoolean("active", enable)
                .putLong("deck", deck).putString("name", name).putStringSet("apps", new HashSet<>(apps));
        if (!enable) edit.remove("done");
        edit.apply();
        if (!enable) endSession();
        return true;
    }

    boolean saveRules(int percent, boolean typed, int clauses, int days, int start, int end, String hash) {
        if (!canConfigure() || percent < 0 || percent > 100 || clauses == 0
                || (clauses & ~254) != 0 || Policy.redundant(clauses)) return false;
        if (Policy.uses(clauses, Policy.WINDOW) && (days < 1 || days > 127 || start == end
                || start < 0 || end < 0 || start >= 1440 || end >= 1440)) return false;
        if (Policy.uses(clauses, Policy.PASSWORD) && hash.isEmpty()) return false;
        if (!Policy.uses(clauses, Policy.PASSWORD)) hash = "";
        boolean changed = !verifier().equals(hash);
        prefs.edit().putLong("percent", percent).putBoolean("typed", typed).putLong("rules", clauses)
                .putLong("days", days).putLong("start", start).putLong("end", end)
                .putString("verifier", hash).apply();
        if (changed) endSession();
        return true;
    }

    // Store identifiers and outcomes only. A repeated answer cannot pad the denominator.
    static final class Score {
        final Set<String> passed, missed;
        Score(Set<String> passed, Set<String> missed) {
            this.passed = new HashSet<>(passed);
            this.missed = new HashSet<>(missed);
        }
        int total() { return passed.size() + missed.size(); }
        int percent() { return total() == 0 ? 0 : (int)(100L * passed.size() / total()); }
        boolean enough(int goal) { return Policy.meets(passed.size(), total(), goal); }
    }
    Score score(long day) {
        Set<String> empty = Collections.emptySet();
        if (prefs.getLong("scoreDay", Policy.NEVER) != day) return new Score(empty, empty);
        return new Score(prefs.getStringSet("passed", empty), prefs.getStringSet("missed", empty));
    }
    void record(long day, Anki.Card card, boolean correct, boolean correction) {
        if (day != today() || !locked()) return;
        Score score = score(day);
        String key = card.key();
        if (correction) {
            if (!correct || !score.missed.remove(key)) return;
            score.passed.add(key);
        } else {
            if (score.passed.contains(key) || score.missed.contains(key)) return;
            (correct ? score.passed : score.missed).add(key);
        }
        prefs.edit().putLong("scoreDay", day).putStringSet("passed", score.passed)
                .putStringSet("missed", score.missed).apply();
    }

    boolean finish(long requestDay, long deckAtRequest, Anki.Queue queue) {
        if (!active() || deckAtRequest != deck() || requestDay != today()) return false;
        if (!Policy.canFinish(requestDay, today(), queue.due, queue.card != null)) {
            if (prefs.getLong("seen", Policy.NEVER) != requestDay)
                prefs.edit().putLong("seen", requestDay).apply();
            return false;
        }
        Score score = score(requestDay);
        if (!score.enough(threshold()) ||
                (score.total() == 0 && prefs.getLong("seen", Policy.NEVER) == requestDay)) return false;
        prefs.edit().putLong("done", requestDay).apply();
        return true;
    }
}
