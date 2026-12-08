package app.idlekick;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Locale;
import java.util.Map;

/** Rule store: countdown on the phone's clock, persistence, stricter-only edits, parsing. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class RulesTest {

    private static final long MIN = 60_000, HOUR = 60 * MIN, DAY = 24 * HOUR;

    static final class FakeClock implements Rules.Clock {
        long w = TestEnv.WALL0;
        @Override public long wall() { return w; }
        void pass(long ms) { w += ms; }
    }

    private FakeClock clk;

    @Before
    public void setUp() {
        TestEnv.reset();
        clk = new FakeClock();
        Rules.clock = clk;
    }

    @After
    public void tearDown() {
        Rules.clock = Rules.Clock.SYSTEM;
        Rules.resetForTest();
    }

    private Rules rules() {
        return Rules.get(TestEnv.ctx());
    }

    private long only() {
        assertEquals(1, rules().snapshot().size());
        return rules().snapshot().get(0).remainingMs;
    }

    // ------------------------------------------------------------------ countdown

    @Test
    public void countsDownOnThePhoneClock() {
        TestEnv.addRule("jp.t", 30, 10 * MIN);
        clk.pass(4 * MIN);
        assertEquals(6 * MIN, only());
    }

    @Test
    public void expiresAndDisappears() {
        TestEnv.addRule("jp.t", 30, MIN);
        clk.pass(MIN);
        assertEquals(0, rules().count());
        assertTrue(rules().limits().isEmpty());
    }

    @Test
    public void followsTheClockWhenItIsChanged() {
        // By choice there is no clock-tamper protection: rules end at a fixed clock time.
        TestEnv.addRule("jp.t", 30, 10 * MIN);
        clk.pass(5 * MIN);
        assertEquals(5 * MIN, only());
        clk.w -= HOUR;                       // clock set back: rule lasts longer
        assertEquals(65 * MIN, only());
        clk.w += 2 * HOUR;                   // clock set forward past the end: rule is over
        assertEquals(0, rules().count());
    }

    @Test
    public void survivesProcessRestartAndReboot() {
        TestEnv.addRule("jp.t", 30, 10 * MIN);
        clk.pass(2 * MIN);
        Rules.resetForTest();                // process killed / phone rebooted
        clk.pass(MIN);                       // time passes while it's down
        assertEquals(7 * MIN, only());
    }

    @Test
    public void justAddedRuleSurvivesAnImmediateKill() {
        TestEnv.addRule("jp.t", 30, 10 * MIN);
        Rules.resetForTest();
        assertEquals(10 * MIN, only());
    }

    @Test
    public void migratesRulesSavedByOlderVersions() {
        // 1.0-1.2 stored time remaining ("rem") instead of an end time.
        TestEnv.ctx().getSharedPreferences("rules", android.content.Context.MODE_PRIVATE).edit()
                .putString("rules", "[{\"id\":7,\"pkgs\":[\"jp.t\"],\"labels\":[\"T\"],\"idle\":30,"
                        + "\"total\":3600000,\"rem\":1800000,\"created\":1,\"src\":\"you\"}]")
                .commit();
        Rules.resetForTest();
        Rules.Rule r = rules().find(7);
        assertNotNull(r);
        assertEquals(30 * MIN, r.remainingMs);
        clk.pass(31 * MIN);
        assertEquals(0, rules().count());
    }

    // ------------------------------------------------------------------ stricter-only edits

    @Test
    public void extendAddsTime() {
        Rules.Rule r = TestEnv.addRule("jp.t", 30, 10 * MIN);
        assertTrue(rules().extend(r.id, 2 * HOUR));
        Rules.Rule got = rules().find(r.id);
        assertEquals(10 * MIN + 2 * HOUR, got.remainingMs);
        assertEquals(10 * MIN + 2 * HOUR, got.totalMs);
    }

    @Test
    public void extendRejectsNonPositiveAndEndedRules() {
        Rules.Rule r = TestEnv.addRule("jp.t", 30, MIN);
        assertFalse(rules().extend(r.id, 0));
        assertFalse(rules().extend(r.id, -5 * MIN));
        clk.pass(2 * MIN);
        assertFalse(rules().extend(r.id, HOUR));
        assertEquals(0, rules().count());
    }

    @Test
    public void idleLimitCanOnlyGoDown() {
        Rules.Rule r = TestEnv.addRule("jp.t", 30, HOUR);
        assertFalse(rules().tighten(r.id, 45));
        assertFalse(rules().tighten(r.id, 30));
        assertFalse(rules().tighten(r.id, 4));
        assertTrue(rules().tighten(r.id, 10));
        assertEquals(10, rules().find(r.id).idleSec);
        assertFalse(rules().tighten(r.id, 20));
    }

    @Test
    public void addAppsAddsWithoutDuplicates() {
        Rules.Rule r = TestEnv.addRule("jp.a", 30, HOUR);
        assertTrue(rules().addApps(r.id, new String[]{"jp.a", "jp.b"}, new String[]{"A", "B"}));
        Rules.Rule got = rules().find(r.id);
        assertEquals(2, got.pkgs.length);
        assertEquals("jp.b", got.pkgs[1]);
        assertEquals("B", got.labels[1]);
    }

    @Test
    public void findReturnsACopyNotTheLiveRule() {
        Rules.Rule r = TestEnv.addRule("jp.t", 30, HOUR);
        Rules.Rule copy = rules().find(r.id);
        copy.remainingMs = 1;
        copy.pkgs[0] = "evil";
        copy.idleSec = 9999;
        Rules.Rule again = rules().find(r.id);
        assertEquals(HOUR, again.remainingMs);
        assertEquals("jp.t", again.pkgs[0]);
        assertEquals(30, again.idleSec);
    }

    @Test
    public void unknownRuleIdIsNull() {
        assertNull(rules().find(42));
    }

    @Test
    public void strictestIdleLimitWins() {
        TestEnv.addRule("jp.t", 30, HOUR);
        TestEnv.addRule("jp.t", 12, HOUR);
        TestEnv.addRule("jp.u", 60, HOUR);
        Map<String, Integer> lim = rules().limits();
        assertEquals(Integer.valueOf(12), lim.get("jp.t"));
        assertEquals(Integer.valueOf(60), lim.get("jp.u"));
    }

    @Test
    public void createClampsIdleLimit() {
        assertEquals(Rules.MIN_IDLE, Rules.create(new String[]{"a"}, new String[]{"a"}, 1, MIN, "t").idleSec);
        assertEquals(Rules.MAX_IDLE, Rules.create(new String[]{"a"}, new String[]{"a"}, 99_999, MIN, "t").idleSec);
    }

    @Test
    public void ruleIdsAreUniqueEvenWithinOneMillisecond() {
        Rules.Rule a = TestEnv.addRule("jp.t", 30, HOUR);
        Rules.Rule b = TestEnv.addRule("jp.t", 30, HOUR);
        assertTrue(a.id != b.id);
    }

    /** Design guard: nothing in the store can remove or shorten a rule. */
    @Test
    public void storeHasNoWayToRemoveOrShorten() {
        for (Method m : Rules.class.getDeclaredMethods()) {
            if (Modifier.isPrivate(m.getModifiers())) continue;
            String n = m.getName().toLowerCase(Locale.ROOT);
            assertFalse("unexpected method " + m.getName(),
                    n.contains("remove") || n.contains("delete") || n.contains("clear")
                            || n.contains("shorten") || n.contains("cancel") || n.contains("loosen"));
        }
    }

    // ------------------------------------------------------------------ parsing / formatting

    @Test
    public void parsesDurations() {
        assertEquals(45 * 1000, Rules.parseDuration("45s"));
        assertEquals(90 * MIN, Rules.parseDuration("90m"));
        assertEquals(90 * MIN, Rules.parseDuration("90"));
        assertEquals(2 * HOUR, Rules.parseDuration(" 2H "));
        assertEquals(3 * DAY, Rules.parseDuration("3d"));
        assertEquals(HOUR + 30 * MIN, Rules.parseDuration("1.5h"));
        assertEquals(-1, Rules.parseDuration(null));
        assertEquals(-1, Rules.parseDuration(""));
        assertEquals(-1, Rules.parseDuration("0m"));
        assertEquals(-1, Rules.parseDuration("-5m"));
        assertEquals(-1, Rules.parseDuration("5w"));
        assertEquals(-1, Rules.parseDuration("abc"));
        assertEquals(-1, Rules.parseDuration("NaN"));
        assertTrue(Rules.parseDuration("1e400m") > 0); // saturates; receiver caps it
    }

    @Test
    public void formatsDurations() {
        assertEquals("0m 00s", Rules.fmt(0));
        assertEquals("0m 00s", Rules.fmt(-5000));
        assertEquals("4m 09s", Rules.fmt(4 * MIN + 9_000));
        assertEquals("1h 05m 00s", Rules.fmt(HOUR + 5 * MIN));
        assertEquals("2d 3h 00m", Rules.fmt(2 * DAY + 3 * HOUR));
    }

    @Test
    public void storedRulesRoundTrip() {
        Rules.Rule r = Rules.create(new String[]{"jp.a", "jp.b"}, new String[]{"A, with comma", "B \"q\""},
                17, 3 * HOUR, "Tasker");
        rules().add(r);
        Rules.resetForTest();
        Rules.Rule got = rules().find(r.id);
        assertNotNull(got);
        assertEquals("A, with comma", got.labels[0]);
        assertEquals("B \"q\"", got.labels[1]);
        assertEquals(17, got.idleSec);
        assertEquals("Tasker", got.source);
    }
}
