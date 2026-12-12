package app.settingsgate;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Blocked sites (2.10). Settings Gate gives Chrome a managed setting, URLBlocklist, the way company
 * phone management does. Chrome then shows its own "blocked" page in the same tab, and only the
 * device owner can change the list. Anyone can add a site; removing one needs the password.
 *
 * Other browsers ignore Chrome's list, so while any site is blocked every other browser (anything
 * that opens any web link) is paused, including ones installed later. Chrome stays an ordinary app:
 * off the protected list, so the lockdown and daily limits can still pause it; its force stop,
 * disabling and clearing are blocked by the app rules. Since 2.11 a DNS-only always-on VPN
 * (SiteVpn) blocks the same site names in every other app too.
 */
final class Sites {
    static final String CHROME = "com.android.chrome";
    static final String K_SITES = "blocked_sites";
    static final String K_SUSPENDED = "sites_paused_browsers";
    private static final String K_CHROME_UNINSTALL = "sites_chrome_uninstall_blocked";
    private static final String KEY_BLOCKLIST = "URLBlocklist";
    /** How often the watchdog looks for a new browser and re-checks Chrome's list. */
    private static final long CHECK_EVERY_MS = 15_000;
    private static long lastCheck;

    private Sites() {}

    /** The blocked sites, in the order they were added. */
    static List<String> sites(Context c) {
        List<String> out = new ArrayList<>();
        for (String s : Gate.prefs(c).getString(K_SITES, "").split("\n")) {
            if (!s.trim().isEmpty()) out.add(s.trim());
        }
        return out;
    }

    /**
     * What the user typed, as Chrome's filter wants it: "https://www.Example.com/a/?x" becomes
     * "example.com/a". A bare host blocks the site and every subdomain (m., www.). Null when it
     * isn't a site.
     */
    static String normalize(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return null;
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        for (char ch : new char[] {'?', '#'}) {
            int cut = s.indexOf(ch);
            if (cut >= 0) s = s.substring(0, cut);
        }
        int slash = s.indexOf('/');
        String host = slash >= 0 ? s.substring(0, slash) : s;
        String path = slash >= 0 ? s.substring(slash) : "";
        int at = host.lastIndexOf('@');
        if (at >= 0) host = host.substring(at + 1);
        int colon = host.indexOf(':');
        if (colon >= 0) host = host.substring(0, colon);
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.startsWith("www.")) host = host.substring(4);
        if (!host.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+")) return null;
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return host + path;
    }

    /** Splits typed text into sites: spaces, commas and new lines separate them. */
    static List<String> parse(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String part : text.split("[\\s,]+")) {
            String n = normalize(part);
            if (n != null && !out.contains(n)) out.add(n);
        }
        return out;
    }

    /** True when the typed text holds something that isn't a site. */
    static boolean hasInvalid(String text) {
        if (text == null) return false;
        for (String part : text.split("[\\s,]+")) {
            if (!part.isEmpty() && normalize(part) == null) return true;
        }
        return false;
    }

    /** Anyone: adds sites, never removes. Returns the ones that weren't blocked yet. */
    static List<String> add(Context c, List<String> sites) {
        List<String> added = new ArrayList<>();
        synchronized (Gate.class) {
            List<String> cur = sites(c);
            for (String s : sites) {
                if (!cur.contains(s)) {
                    cur.add(s);
                    added.add(s);
                }
            }
            if (!added.isEmpty()) save(c, cur);
        }
        if (!added.isEmpty()) {
            Log.w(Gate.TAG, "blocked sites: added " + added);
            apply(c);
        }
        return added;
    }

    /** Password holder only (Admin options): unblocks one site. */
    static void remove(Context c, String site) {
        boolean changed;
        synchronized (Gate.class) {
            List<String> cur = sites(c);
            changed = cur.remove(site);
            if (changed) save(c, cur);
        }
        if (changed) {
            Log.w(Gate.TAG, "blocked sites: removed " + site + " (with the password)");
            apply(c);
        }
    }

    private static void save(Context c, List<String> sites) {
        Gate.prefs(c).edit().putString(K_SITES, String.join("\n", sites)).commit();
    }

    /** What Chrome's managed settings should hold for these sites. */
    static Bundle chromeRestrictions(List<String> sites) {
        Bundle b = new Bundle();
        if (!sites.isEmpty()) b.putString(KEY_BLOCKLIST, new JSONArray(sites).toString());
        return b;
    }

    /** Every app that opens any web link, other than Chrome and Settings Gate. */
    static Set<String> otherBrowsers(Context c) {
        Set<String> out = new LinkedHashSet<>();
        PackageManager pm = c.getPackageManager();
        for (String url : new String[] {"http://example.com/", "https://example.com/"}) {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE);
            List<ResolveInfo> found;
            try {
                found = pm.queryIntentActivities(i, PackageManager.MATCH_ALL);
            } catch (RuntimeException e) {
                continue;
            }
            for (ResolveInfo r : found) {
                if (r.activityInfo == null) continue;
                String p = r.activityInfo.packageName;
                if (p == null || p.equals(CHROME) || p.equals(c.getPackageName()) || p.equals("android")) continue;
                out.add(p);
            }
        }
        return out;
    }

    /** From the watchdog: at most every 15 seconds. */
    static void check(Context c) {
        long now = SystemClock.elapsedRealtime();
        if (lastCheck != 0 && now - lastCheck < CHECK_EVERY_MS) return;
        lastCheck = now;
        apply(c);
    }

    /**
     * Brings Chrome's list and the other browsers in line with the blocked sites. Part of every
     * enforce, and every 15 seconds from the watchdog.
     */
    static void apply(Context c) {
        if (!Gate.isDeviceOwner(c)) return;
        boolean on = Gate.hasPassword(c);
        List<String> list = on ? sites(c) : Collections.emptyList();
        boolean active = !list.isEmpty();
        DevicePolicyManager dpm = Gate.dpm(c);
        ComponentName admin = Gate.admin(c);

        if (Gate.isInstalled(c, CHROME)) {
            Gate.step("chrome block list", () -> {
                Bundle want = chromeRestrictions(list);
                Bundle have = dpm.getApplicationRestrictions(admin, CHROME);
                String w = want.getString(KEY_BLOCKLIST), h = have == null ? null : have.getString(KEY_BLOCKLIST);
                boolean same = (w == null ? h == null : w.equals(h)) && (have == null ? 0 : have.size()) == want.size();
                if (!same) {
                    dpm.setApplicationRestrictions(admin, CHROME, want);
                    Log.w(Gate.TAG, "blocked sites: Chrome's list set to " + list);
                }
            });
            // 2.10.0 blocked Chrome's uninstall; 2.11 doesn't (Chrome stays an ordinary app).
            Gate.step("chrome uninstall", () -> {
                if (Gate.prefs(c).getBoolean(K_CHROME_UNINSTALL, false)) {
                    if (!Gate.protectedPackages(c).contains(CHROME)) dpm.setUninstallBlocked(admin, CHROME, false);
                    Gate.prefs(c).edit().putBoolean(K_CHROME_UNINSTALL, false).commit();
                }
            });
        }
        Gate.step("other browsers", () -> pauseBrowsers(c, active));
        // Every other app: a DNS-only VPN for the site names (paths are Chrome's alone).
        boolean names = on && !SiteVpn.hosts(c).isEmpty();
        SiteVpn.apply(c, names);
    }

    private static void pauseBrowsers(Context c, boolean active) {
        List<String> paused = new ArrayList<>();
        List<String> unpaused = new ArrayList<>();
        List<String> refused = new ArrayList<>();
        synchronized (Gate.class) { // suspension bookkeeping is shared with the lockdown and limits
            DevicePolicyManager dpm = Gate.dpm(c);
            ComponentName admin = Gate.admin(c);
            Set<String> ours = Gate.getSet(c, K_SUSPENDED);
            Set<String> want = new LinkedHashSet<>();
            if (active) {
                want.addAll(otherBrowsers(c));
                // A paused browser is still a browser, whether or not Android still lists it.
                for (String p : ours) if (Gate.isInstalled(c, p)) want.add(p);
                want.removeAll(Gate.protectedPackages(c)); // Android won't pause those
            }
            Set<String> add = new LinkedHashSet<>();
            for (String p : want) {
                if (!ours.contains(p)) {
                    add.add(p);
                    continue;
                }
                // Already ours: still paused? (A restart straight after can lose a pause.)
                try {
                    if (!dpm.isPackageSuspended(admin, p)) add.add(p);
                } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                }
            }
            if (!add.isEmpty()) {
                try {
                    String[] failed = dpm.setPackagesSuspended(admin, add.toArray(new String[0]), true);
                    if (failed != null) Collections.addAll(refused, failed);
                } catch (RuntimeException e) {
                    Log.w(Gate.TAG, "blocked sites: pausing browsers failed", e);
                    refused.addAll(add);
                }
                for (String p : add) if (!refused.contains(p)) paused.add(p);
            }
            Set<String> drop = new LinkedHashSet<>(ours);
            drop.removeAll(want);
            Set<String> held = Gate.heldByOthers(c, K_SUSPENDED);
            Set<String> release = new LinkedHashSet<>();
            for (String p : drop) if (!held.contains(p) && Gate.isInstalled(c, p)) release.add(p);
            if (!release.isEmpty()) {
                try {
                    String[] stuck = dpm.setPackagesSuspended(admin, release.toArray(new String[0]), false);
                    List<String> stuckList = new ArrayList<>();
                    if (stuck != null) Collections.addAll(stuckList, stuck);
                    for (String p : release) if (!stuckList.contains(p)) unpaused.add(p);
                    Gate.noteUnpaused(c, unpaused);
                } catch (RuntimeException e) {
                    Log.w(Gate.TAG, "blocked sites: unpausing browsers failed", e);
                }
            }
            Set<String> now = new LinkedHashSet<>(want);
            now.removeAll(refused);
            if (!now.equals(ours)) Gate.putSet(c, K_SUSPENDED, now);
        }
        if (!paused.isEmpty()) Log.w(Gate.TAG, "blocked sites: paused other browsers " + paused);
        if (!refused.isEmpty()) Log.w(Gate.TAG, "blocked sites: Android won't pause " + refused);
        if (!unpaused.isEmpty()) Log.w(Gate.TAG, "blocked sites: unpaused " + unpaused);
    }

    /** The browsers paused because sites are blocked. */
    static List<String> pausedBrowsers(Context c) {
        return new ArrayList<>(Gate.getSet(c, K_SUSPENDED));
    }

    /** Chrome's list as Android hands it to Chrome now, for the report and status lines. */
    static String chromeListNow(Context c) {
        try {
            Bundle b = Gate.dpm(c).getApplicationRestrictions(Gate.admin(c), CHROME);
            String v = b == null ? null : b.getString(KEY_BLOCKLIST);
            return v == null ? "(none)" : v;
        } catch (RuntimeException e) {
            return "(couldn't read: " + e.getClass().getSimpleName() + ")";
        }
    }
}
