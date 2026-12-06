package app.idlekick;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Add-only store of timed rules.
 *
 * There is deliberately no way to remove or shorten a rule: they only end by running out. The only
 * edits allowed make a rule stricter: more time, more apps, or a shorter idle limit.
 *
 * Each rule ends at a fixed time on the phone's clock. Changing the clock changes when rules end;
 * there is no protection against that (by choice). Stored in app-private storage, which file
 * manager apps can't reach.
 */
final class Rules {

    /** Time source; replaced by tests. */
    interface Clock {
        long wall();

        Clock SYSTEM = System::currentTimeMillis;
    }

    static Clock clock = Clock.SYSTEM;

    static final class Rule {
        long id;
        String[] pkgs;
        String[] labels;
        int idleSec;
        long totalMs;
        long endsAt;        // phone-clock time the rule ends
        long remainingMs;   // endsAt - now, filled in on copies
        long createdWall;
        String source;

        String appsText() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < labels.length; i++) {
                if (i > 0) sb.append(", ");
                sb.append(labels[i]);
            }
            return sb.toString();
        }
    }

    static final int MIN_IDLE = 5, MAX_IDLE = 3600;

    private static Rules inst;
    private static int seq;

    static synchronized Rules get(Context c) {
        if (inst == null) inst = new Rules(c.getApplicationContext());
        return inst;
    }

    /** Tests only: drop the singleton so the next get() reloads from storage. */
    static synchronized void resetForTest() {
        inst = null;
    }

    private final SharedPreferences sp;
    private final List<Rule> rules = new ArrayList<>();

    private Rules(Context c) {
        sp = c.getSharedPreferences("rules", Context.MODE_PRIVATE);
        load();
    }

    static Rule create(String[] pkgs, String[] labels, int idleSec, long durMs, String source) {
        long now = clock.wall();
        Rule r = new Rule();
        r.id = now * 1000 + (seq++ % 1000); // unique even for same-ms adds
        r.pkgs = pkgs;
        r.labels = labels;
        r.idleSec = Math.max(MIN_IDLE, Math.min(MAX_IDLE, idleSec));
        r.totalMs = durMs;
        r.endsAt = now + durMs;
        r.remainingMs = durMs;
        r.createdWall = now;
        r.source = source;
        return r;
    }

    synchronized void add(Rule r) {
        advance();
        rules.add(r);
        save();
        Util.log("rule added id=" + r.id + " pkgs=" + String.join(",", r.pkgs) + " idle="
                + r.idleSec + "s ms=" + r.totalMs + " src=" + r.source);
    }

    /** Drops rules whose end time has passed. Cheap; call as often as you like. */
    synchronized void advance() {
        long now = clock.wall();
        boolean changed = false;
        for (Iterator<Rule> it = rules.iterator(); it.hasNext(); ) {
            Rule r = it.next();
            if (r.endsAt <= now) {
                it.remove();
                changed = true;
                Util.log("rule ended id=" + r.id);
            }
        }
        if (changed) save();
    }

    // ---- "only stricter" edits. Each returns false if the rule has already ended.

    synchronized boolean extend(long id, long addMs) {
        advance();
        Rule r = live(id);
        if (r == null || addMs <= 0) return false;
        r.endsAt += addMs;
        r.totalMs += addMs;
        save();
        Util.log("rule extended id=" + id + " +" + addMs + "ms");
        return true;
    }

    synchronized boolean addApps(long id, String[] pkgs, String[] labels) {
        advance();
        Rule r = live(id);
        if (r == null) return false;
        List<String> p = new ArrayList<>(java.util.Arrays.asList(r.pkgs));
        List<String> l = new ArrayList<>(java.util.Arrays.asList(r.labels));
        for (int i = 0; i < pkgs.length; i++) {
            if (!p.contains(pkgs[i])) {
                p.add(pkgs[i]);
                l.add(labels[i]);
            }
        }
        r.pkgs = p.toArray(new String[0]);
        r.labels = l.toArray(new String[0]);
        save();
        Util.log("rule apps added id=" + id + " pkgs=" + String.join(",", r.pkgs));
        return true;
    }

    synchronized boolean tighten(long id, int idleSec) {
        advance();
        Rule r = live(id);
        if (r == null || idleSec >= r.idleSec || idleSec < MIN_IDLE) return false;
        r.idleSec = idleSec;
        save();
        Util.log("rule tightened id=" + id + " idle=" + idleSec + "s");
        return true;
    }

    /** Copy of one running rule, or null if it has ended. */
    synchronized Rule find(long id) {
        advance();
        Rule r = live(id);
        return r == null ? null : copy(r);
    }

    private Rule live(long id) {
        for (Rule r : rules) if (r.id == id) return r;
        return null;
    }

    private static Rule copy(Rule r) {
        Rule c = new Rule();
        c.id = r.id; c.pkgs = r.pkgs.clone(); c.labels = r.labels.clone(); c.idleSec = r.idleSec;
        c.totalMs = r.totalMs; c.endsAt = r.endsAt; c.createdWall = r.createdWall;
        c.remainingMs = r.endsAt - clock.wall();
        c.source = r.source;
        return c;
    }

    synchronized int count() {
        advance();
        return rules.size();
    }

    /** Copies of the active rules, soonest-ending first. */
    synchronized List<Rule> snapshot() {
        advance();
        List<Rule> out = new ArrayList<>();
        for (Rule r : rules) out.add(copy(r));
        out.sort((a, b) -> Long.compare(a.endsAt, b.endsAt));
        return out;
    }

    /** package → strictest (smallest) idle limit in seconds among active rules. */
    synchronized Map<String, Integer> limits() {
        advance();
        Map<String, Integer> m = new HashMap<>();
        for (Rule r : rules) {
            for (String p : r.pkgs) {
                Integer cur = m.get(p);
                if (cur == null || r.idleSec < cur) m.put(p, r.idleSec);
            }
        }
        return m;
    }

    /** Saves synchronously: a just-added or extended rule must survive an instant kill. */
    synchronized void save() {
        JSONArray arr = new JSONArray();
        try {
            for (Rule r : rules) {
                JSONObject o = new JSONObject();
                o.put("id", r.id);
                o.put("pkgs", new JSONArray(java.util.Arrays.asList(r.pkgs)));
                o.put("labels", new JSONArray(java.util.Arrays.asList(r.labels)));
                o.put("idle", r.idleSec);
                o.put("total", r.totalMs);
                o.put("end", r.endsAt);
                o.put("created", r.createdWall);
                o.put("src", r.source);
                arr.put(o);
            }
        } catch (JSONException ignored) {
        }
        sp.edit().putString("rules", arr.toString()).commit();
    }

    private void load() {
        long now = clock.wall();
        try {
            JSONArray arr = new JSONArray(sp.getString("rules", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Rule r = new Rule();
                r.id = o.getLong("id");
                r.pkgs = strings(o.getJSONArray("pkgs"));
                r.labels = strings(o.getJSONArray("labels"));
                r.idleSec = o.getInt("idle");
                r.totalMs = o.getLong("total");
                // Rules saved by 1.0-1.2 stored time remaining ("rem") instead of an end time.
                r.endsAt = o.has("end") ? o.getLong("end") : now + o.optLong("rem", 0);
                r.createdWall = o.getLong("created");
                r.source = o.optString("src", "you");
                rules.add(r);
            }
        } catch (JSONException ignored) {
        }
    }

    private static String[] strings(JSONArray a) throws JSONException {
        String[] s = new String[a.length()];
        for (int i = 0; i < s.length; i++) s[i] = a.getString(i);
        return s;
    }

    /** "2d 3h", "1h 05m", "4m 09s". */
    static String fmt(long ms) {
        long s = Math.max(0, ms / 1000);
        long d = s / 86400, h = (s % 86400) / 3600, m = (s % 3600) / 60, sec = s % 60;
        if (d > 0) return d + "d " + h + "h " + String.format(java.util.Locale.US, "%02dm", m);
        if (h > 0) return h + "h " + String.format(java.util.Locale.US, "%02dm %02ds", m, sec);
        return m + "m " + String.format(java.util.Locale.US, "%02ds", sec);
    }

    /** Parses "90m", "2h", "3d", "45s" or a bare number of minutes. Returns -1 if invalid. */
    static long parseDuration(String s) {
        if (s == null) return -1;
        s = s.trim().toLowerCase(java.util.Locale.US);
        if (s.isEmpty()) return -1;
        long mult = 60_000L;
        char last = s.charAt(s.length() - 1);
        if (Character.isLetter(last)) {
            switch (last) {
                case 's': mult = 1000L; break;
                case 'm': mult = 60_000L; break;
                case 'h': mult = 3_600_000L; break;
                case 'd': mult = 86_400_000L; break;
                default: return -1;
            }
            s = s.substring(0, s.length() - 1).trim();
        }
        try {
            double v = Double.parseDouble(s);
            if (v <= 0) return -1;
            return (long) (v * mult);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
