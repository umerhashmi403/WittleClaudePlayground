package dev.studyfirst;

import android.content.Context;
import android.content.SharedPreferences;

import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

final class Plan {
    private final SharedPreferences prefs;
    Plan(Context ctx) { prefs = ctx.getSharedPreferences("study-plan", Context.MODE_PRIVATE); }
    static long today() { return Policy.day(ZonedDateTime.now()); }
    boolean active() { return prefs.getBoolean("active", false); }
    long deck() { return prefs.getLong("deck", 0); }
    String name() { return prefs.getString("name", "All decks"); }
    Set<String> targets() {
        return new HashSet<>(prefs.getStringSet("apps", Collections.emptySet()));
    }
    boolean locked() {
        return Policy.locked(active(), prefs.getLong("done", Policy.NEVER), today());
    }
    boolean blocked(String pkg) {
        return Policy.shouldBlock(locked(), prefs.getStringSet("apps", Collections.emptySet()), pkg);
    }

    // All writes are on the main thread. Re-check here even for a dialog opened yesterday.
    boolean configure(boolean enable, long deck, String name, Set<String> apps) {
        if (locked() || (enable && apps.isEmpty())) return false;
        SharedPreferences.Editor edit = prefs.edit().putBoolean("active", enable)
                .putLong("deck", deck).putString("name", name).putStringSet("apps", new HashSet<>(apps));
        if (!enable) edit.remove("done");
        edit.apply();
        return true;
    }

    boolean finish(long requestDay, long deckAtRequest, Anki.Queue queue) {
        if (!active() || deckAtRequest != deck()
                || !Policy.canFinish(requestDay, today(), queue.due, queue.card != null)) return false;
        prefs.edit().putLong("done", requestDay).apply();
        return true;
    }
}
