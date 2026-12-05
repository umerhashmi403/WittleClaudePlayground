package app.idlekick;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.ContentResolver;
import android.provider.Settings;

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

/**
 * Rule store: countdown, persistence, reboot/clock-tamper handling, stricter-only edits.
 * Uses a fully fake clock so reboots can be simulated exactly.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class RulesTest {

    private static final long MIN = 60_000, HOUR = 60 * MIN, DAY = 24 * HOUR;

    /** elapsed and wall advance together, like a running phone. */
    static final class FakeClock implements Rules.Clock {
        long e = 500_000, w = TestEnv.WALL0;
        @Override public long elapsed() { return e; }
        @Override public long wall() { return w; }
        void pass(long ms) { e += ms; w += ms; }
    }

    private FakeClock clk;
    private ContentResolver cr;
    private int boot = 7;

    @Before
    public void setUp() {
        TestEnv.reset();
        clk = new FakeClock();
        Rules.clock = clk;
        cr = TestEnv.ctx().getContentResolver();
        Settings.Global.putInt(cr, Settings.Global.BOOT_COUNT, boot);
        autoTime(true);
    }

    @After
    public void tearDown() {
        Rules.clock = Rules.Clock.SYSTEM;
        Rules.resetForTest();
    }

    private void autoTime(boolean on) {
        Settings.Global.putInt(cr, Settings.Global.AUTO_TIME, on ? 1 : 0);
    }

    private Rules rules() {
        return Rules.get(TestEnv.ctx());
    }

    /** Process dies (state already saved), phone is off for offMs, then boots. */
    private void reboot(long offMs) {
        Rules.resetForTest();
        clk.w += offMs;
        clk.e = 12_000; // elapsedRealtime restarts near zero
        Settings.Global.putInt(cr, Settings.Global.BOOT_COUNT, ++boot);
    }

    /** What the running services do every second. */
    private void tick() {
        rules().count();
    }

    private long only() {
        assertEquals(1, rules().snapshot().size());
        return rules().snapshot().get(0).remainingMs;
    }

    // ------------------------------------------------------------------ countdown

    @Test
    public void countsDownWithElapsedTime() {
        TestEnv.addRule("jp.t", 30, 10 * MIN);
        clk.pass(4 * MIN);
        assertEquals(6 * MIN, only());
    }

    @Test
    public void expiresAndDisappears() {
        TestEnv.addRule("jp.t", 30, MIN);
        clk.pass(MIN + 1);
        assertEquals(0, rules().count());
        assertTrue(rules().limits().isEmpty());
    }

    @Test
    public void changingWallClockWithinABootChangesNothing() {
        TestEnv.addRule("jp.t", 30, 10 * MIN);
        clk.w += 30 * DAY;          // clock set a month forward
        clk.pass(MIN);
        assertEquals(9 * MIN, only());
        clk.w -= 60 * DAY;          // and two months back
        clk.pass(MIN);
        assertEquals(8 * MIN, only());
    }

    @Test
    public void survivesProcessRestartWithinTheSameBoot() {
        TestEnv.addRule("jp.t", 30, 10 * MIN);
        clk.pass(2 * MIN);
        rules().save();
        Rules.resetForTest();       // process killed and restarted
        clk.pass(MIN);              // time passes while dead counts too
        assertEquals(7 * MIN, only());
    }

    @Test
    public void justAddedRuleSurvivesAnImmediateKill() {
        TestEnv.addRule("jp.t", 30, 10 * MIN);
        Rules.resetForTest();
        assertEquals(10 * MIN, only());
    }

    // ------------------------------------------------------------------ reboots and clock tampering

    @Test
    public void rebootWithNetworkTimeCreditsOffTime() {
        TestEnv.addRule("jp.t", 30, 60 * MIN);
        clk.pass(10 * MIN);
        tick();
        rules().save();
        reboot(20 * MIN);
        assertEquals(30 * MIN, only());
    }

    @Test
    public void rebootWithoutNetworkTimeCreditsNothing() {
        TestEnv.addRule("jp.t", 30, 60 * MIN);
        autoTime(false);
        clk.pass(10 * MIN);
        tick();
        rules().save();
        reboot(20 * MIN);
        assertEquals(50 * MIN, only());
    }

    @Test
    public void networkTimeOnlyAfterRebootCreditsNothing() {
        autoTime(false);
        TestEnv.addRule("jp.t", 30, 60 * MIN);
        clk.pass(10 * MIN);
        tick();
        rules().save();
        autoTime(true);             // turned on while phone is off / right after boot
        reboot(20 * MIN);
        assertEquals(50 * MIN, only());
    }

    @Test
    public void clockSetBackThenRebootIsNotABypass() {
        // Attack: turn off network time, set the clock a week back, let a save record it,
        // turn network time back on, and reboot before the clock resyncs. A naive wall-clock gap
        // would credit a whole week on the next boot and end the rule.
        TestEnv.addRule("jp.t", 30, 60 * MIN);
        autoTime(false);
        clk.w -= 7 * DAY;
        clk.pass(MIN);
        tick();                     // notices the jump
        rules().save();
        autoTime(true);             // network time back on, clock not resynced yet
        clk.pass(MIN);
        tick();
        rules().save();
        reboot(MIN + 7 * DAY);      // after the boot the clock is correct again
        assertEquals("off-time not credited after a hand-set clock", 58 * MIN, only());
    }

    @Test
    public void clockJumpFlagClearsAfterOneReboot() {
        TestEnv.addRule("jp.t", 30, 60 * MIN);
        clk.w -= 7 * DAY;
        clk.pass(MIN);
        tick();
        rules().save();
        reboot(MIN + 7 * DAY);      // not credited
        long afterFirst = only();
        assertEquals(59 * MIN, afterFirst);
        clk.pass(MIN);
        tick();
        rules().save();
        reboot(10 * MIN);           // clean boot: credited again
        assertEquals(afterFirst - MIN - 10 * MIN, only());
    }

    @Test
    public void smallNetworkCorrectionsAreNotTreatedAsTampering() {
        TestEnv.addRule("jp.t", 30, 60 * MIN);
        clk.w += 45_000;            // NTP nudges the clock by 45s
        clk.pass(MIN);
        tick();
        rules().save();
        reboot(10 * MIN);
        assertEquals(60 * MIN - MIN - 10 * MIN, only());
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
