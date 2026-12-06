package app.idlekick;

import static org.junit.Assert.assertEquals;

import org.junit.Before;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/** Pure-JVM tests of the idle rule shared by both enforcers. Times are elapsedRealtime ms. */
public class IdleLogicTest {

    private static final String T = "jp.target";
    private static final String OTHER = "com.other";
    private IdleLogic l;
    private Map<String, Integer> lim;

    @Before
    public void setUp() {
        l = new IdleLogic();
        lim = new HashMap<>();
        lim.put(T, 30);
    }

    private int step(long now, String top) {
        l.step(now, lim, top, top != null && lim.containsKey(top) ? top : null, false);
        return l.action;
    }

    @Test
    public void kicksAfterIdleLimitFromWhenAppCameToFront() {
        assertEquals(IdleLogic.NONE, step(100_000, T));   // comes to front at t=100s
        assertEquals(IdleLogic.NONE, step(119_000, T));
        assertEquals(IdleLogic.WARN, step(121_000, T));   // last 10s → countdown
        assertEquals(9, l.secsLeft);
        assertEquals(IdleLogic.KICK, step(130_000, T));
        assertEquals(T, l.pkg);
    }

    @Test
    public void touchBeforeAppCameToFrontDoesNotBuyExtraTime() {
        l.touched(50_000);
        step(100_000, T);
        assertEquals(IdleLogic.KICK, step(130_000, T));
    }

    @Test
    public void touchResetsTheClock() {
        step(0, T);
        l.touched(25_000);
        assertEquals(IdleLogic.NONE, step(40_000, T));
        assertEquals(IdleLogic.KICK, step(55_000, T));
    }

    @Test
    public void heldFingerCountsOnce() {
        // Android only reports touch starts: one touch at t=5s, held "forever", still kicks at 35s.
        step(0, T);
        l.touched(5_000);
        assertEquals(IdleLogic.KICK, step(35_000, T));
    }

    @Test
    public void unlockedAppIsIgnored() {
        assertEquals(IdleLogic.NONE, step(0, OTHER));
        assertEquals(IdleLogic.NONE, step(1_000_000, OTHER));
    }

    @Test
    public void leavingAndReturningRestartsTheClock() {
        step(0, T);
        step(20_000, OTHER);
        assertEquals(IdleLogic.NONE, step(30_000, T));   // back at 30s, 10s later
        assertEquals(IdleLogic.NONE, step(49_000, T));   // 19s idle: fine
        assertEquals(IdleLogic.WARN, step(59_000, T));   // 29s idle: countdown, not kicked
        assertEquals(IdleLogic.KICK, step(60_000, T));
    }

    @Test
    public void reopeningRightAfterAKickGetsAFreshWindow() {
        // Regression (API 35 emulator): the flicker grace carried the kicked visit's clock over,
        // so an app reopened within 5s was kicked again instantly.
        step(0, T);
        assertEquals(IdleLogic.KICK, step(30_000, T));
        step(31_000, "com.launcher");
        assertEquals(IdleLogic.NONE, step(33_000, T));   // reopened 3s after the kick
        assertEquals(IdleLogic.NONE, step(52_000, T));
        assertEquals(IdleLogic.KICK, step(63_000, T));
    }

    @Test
    public void briefWindowFlickerDoesNotRestartTheClock() {
        step(0, T);
        step(20_000, null);                              // vanished from the window list...
        assertEquals(IdleLogic.WARN, step(22_000, T));   // ...back 2s later: still 22s idle
        assertEquals(IdleLogic.KICK, step(30_000, T));
    }

    @Test
    public void doesNotRekickFasterThan1500ms() {
        step(0, T);
        assertEquals(IdleLogic.KICK, step(30_000, T));
        assertEquals(IdleLogic.NONE, step(31_000, T));    // HOME still taking effect
        assertEquals(IdleLogic.KICK, step(31_600, T));    // still in front → kick again
    }

    @Test
    public void sharedScreenKicksAfter3sEvenWithTouches() {
        l.step(0, lim, T, T, true);
        l.touched(1_000);
        l.step(2_000, lim, T, T, true);
        assertEquals(IdleLogic.NONE, l.action);
        l.touched(2_500);
        l.step(3_000, lim, T, T, true);
        assertEquals(IdleLogic.KICK, l.action);
        assertEquals(T, l.pkg);
    }

    @Test
    public void sharedScreenTimerResetsWhenItEnds() {
        l.step(0, lim, T, T, true);
        l.step(2_000, lim, T, T, false);
        l.touched(2_500);
        l.step(4_000, lim, T, T, true);
        l.step(6_000, lim, T, T, true);
        assertEquals(IdleLogic.NONE, l.action);
    }

    @Test
    public void lockedAppBehindAnotherAppStillKickedForSharing() {
        // e.g. locked app in split screen bottom, other app top.
        l.step(0, lim, OTHER, T, true);
        l.step(3_000, lim, OTHER, T, true);
        assertEquals(IdleLogic.KICK, l.action);
        assertEquals(T, l.pkg);
    }

    @Test
    public void shortIdleLimitWarnsForLastThird() {
        lim.put(T, 6);
        step(0, T);
        assertEquals(IdleLogic.NONE, step(3_900, T));
        assertEquals(IdleLogic.WARN, step(4_100, T));
        assertEquals(IdleLogic.KICK, step(6_000, T));
    }

    @Test
    public void ruleEndingWhileInFrontStopsEnforcement() {
        step(0, T);
        lim.clear();
        assertEquals(IdleLogic.NONE, step(60_000, T));
    }

    @Test
    public void resetClearsFront() {
        step(0, T);
        l.reset(10_000);              // screen off
        assertEquals(IdleLogic.NONE, step(35_000, T)); // back on at 35s → fresh 30s
        assertEquals(IdleLogic.KICK, step(65_000, T));
    }
}
