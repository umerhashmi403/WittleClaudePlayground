package app.settingsgate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

/** The pure parts of daily limits, expected-item names and reset-protection IDs. */
public class LimitsAndItemsTest {
    private static Map<String, Integer> m(Object... kv) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) out.put((String) kv[i], (Integer) kv[i + 1]);
        return out;
    }

    @Test
    public void limitsRoundTrip() {
        Map<String, Integer> l = m("com.a", 30, "com.b", 0, "com.c", 1440);
        assertEquals(l, Limits.parseLimits(Limits.formatLimits(l)));
    }

    @Test
    public void limitsParsingSkipsJunk() {
        assertEquals(m("com.a", 30),
                Limits.parseLimits("com.a 30\ncom.b -1\ncom.c 1441\ncom.d x\n\n  \ncom.e"));
        assertTrue(Limits.parseLimits(null).isEmpty());
    }

    @Test
    public void stricterChangesNeedNoPassword() {
        Map<String, Integer> before = m("com.a", 30, "com.b", 60);
        // lower one, keep one, add a new one, block one entirely
        assertTrue(Limits.loosened(before, m("com.a", 10, "com.b", 60, "com.c", 5)).isEmpty());
        assertTrue(Limits.loosened(before, m("com.a", 0, "com.b", 59)).isEmpty());
        assertTrue(Limits.loosened(Collections.emptyMap(), m("com.x", 1)).isEmpty());
    }

    @Test
    public void raisingOrRemovingNeedsThePassword() {
        Map<String, Integer> before = m("com.a", 30, "com.b", 60);
        assertEquals(Arrays.asList("com.a"), Limits.loosened(before, m("com.a", 31, "com.b", 60)));
        assertEquals(Arrays.asList("com.b"), Limits.loosened(before, m("com.a", 30)));
        assertEquals(Arrays.asList("com.a", "com.b"), Limits.loosened(before, m()));
    }

    @Test
    public void countingDayNeverGoesBack() {
        assertEquals("2026-12-08", Limits.countingDay(null, "2026-12-08"));
        assertEquals("2026-12-09", Limits.countingDay("2026-12-08", "2026-12-09"));
        // time zone or clock moved backward: keep counting toward the day already started
        assertEquals("2026-12-08", Limits.countingDay("2026-12-08", "2026-12-07"));
        assertEquals("2027-01-01", Limits.countingDay("2026-12-31", "2027-01-01"));
    }

    @Test
    public void itemPackages() {
        assertEquals("app.x", Gate.itemPackage("accessibility service app.x/app.x.A11y"));
        assertEquals("app.x", Gate.itemPackage("device admin app.x/.Admin"));
        assertEquals("app.x", Gate.itemPackage("permission app.x android.permission.CAMERA"));
        assertEquals("app.x", Gate.itemPackage("not paused app.x"));
        assertEquals("app.x", Gate.itemPackage("keeps permissions if unused app.x"));
    }

    @Test
    public void itemLabels() {
        assertEquals("Not paused (Focus mode, app timers, Pause app)", Gate.itemLabel("not paused app.x"));
        assertTrue(Gate.itemLabel("unrestricted battery app.x").startsWith("Battery: exempt from optimisation"));
        assertTrue(Gate.itemLabel("keeps permissions if unused app.x").startsWith("Keeps its permissions when unused"));
        assertEquals("Permission CAMERA", Gate.itemLabel("permission app.x android.permission.CAMERA"));
        assertEquals("Display over other apps", Gate.itemLabel("display over other apps app.x"));
    }

    @Test
    public void resetProtectionAccountIds() {
        assertTrue(Gate.ACCOUNT_ID.matcher("123456789012345678901").matches());
        assertFalse(Gate.ACCOUNT_ID.matcher("people/123456789").matches());
        assertFalse(Gate.ACCOUNT_ID.matcher("12345").matches());
        assertFalse(Gate.ACCOUNT_ID.matcher("someone@gmail.com").matches());
    }
}
