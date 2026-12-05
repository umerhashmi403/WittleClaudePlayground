package app.idlekick;

import static android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE;
import static android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.graphics.Rect;
import android.os.PowerManager;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Accessibility enforcer, driven with fake window lists. Covers the window classification
 * (front app, shade, PiP/split), touch filtering, and the kick itself.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class KickServiceTest {

    private static final String T = "jp.target";
    private static final String OTHER = "com.other";
    private static final int REAL = 3, INJECTED_ADB = -1, INJECTED_A11Y = -2;

    private KickService svc;
    private Rect screen;
    private int nextId = 1;

    @Before
    public void setUp() {
        TestEnv.reset();
        TestEnv.install(T, "Target");
        TestEnv.install(OTHER, "Other");
        svc = Robolectric.buildService(KickService.class).create().get();
        svc.onServiceConnected();
        shadowOf(svc.getSystemService(PowerManager.class)).setIsInteractive(true);
        shadowOf(svc.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        screen = svc.getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
    }

    // ------------------------------------------------------------------ window helpers

    private AccessibilityWindowInfo win(int type, String pkg, Rect bounds, int layer,
                                        boolean focused, boolean pip) {
        AccessibilityWindowInfo w = AccessibilityWindowInfo.obtain();
        ShadowAccessibilityWindowInfo s = shadowOf(w);
        s.setId(nextId++);
        s.setType(type);
        s.setBoundsInScreen(bounds);
        s.setLayer(layer);
        s.setFocused(focused);
        s.setActive(focused);
        s.setPictureInPicture(pip);
        if (pkg != null) {
            AccessibilityNodeInfo root = AccessibilityNodeInfo.obtain();
            root.setPackageName(pkg);
            s.setRoot(root);
        }
        return w;
    }

    private AccessibilityWindowInfo app(String pkg, int layer) {
        return win(AccessibilityWindowInfo.TYPE_APPLICATION, pkg, screen, layer, true, false);
    }

    private AccessibilityWindowInfo statusBar() {
        return win(AccessibilityWindowInfo.TYPE_SYSTEM, "com.android.systemui",
                new Rect(0, 0, screen.width(), 60), 100, false, false);
    }

    private AccessibilityWindowInfo expandedShade() {
        return win(AccessibilityWindowInfo.TYPE_SYSTEM, "com.android.systemui", screen, 101, true, false);
    }

    private void windows(AccessibilityWindowInfo... ws) {
        // Deliberately unsorted: the service must sort by layer itself.
        List<AccessibilityWindowInfo> l = new ArrayList<>(Arrays.asList(ws));
        java.util.Collections.reverse(l);
        shadowOf(svc).setWindows(l);
    }

    private List<Integer> actions() {
        return shadowOf(svc).getGlobalActionsPerformed();
    }

    private boolean kicked() {
        return actions().contains(GLOBAL_ACTION_HOME);
    }

    private void at(long ms) {
        TestEnv.advance(ms);
        svc.evaluate();
    }

    // ------------------------------------------------------------------ tests

    @Test
    public void idleLockedAppIsSentHome() {
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(T, 1), statusBar());
        svc.evaluate();
        at(29_000);
        assertFalse(kicked());
        at(2_000);
        assertTrue(kicked());
        // Shade dismissal comes first so HOME isn't swallowed by an open shade.
        assertEquals(Arrays.asList(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE, GLOBAL_ACTION_HOME), actions());
        assertEquals(1, Util.kicks);
    }

    @Test
    public void realTouchKeepsItOpen() {
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(T, 1), statusBar());
        svc.evaluate();
        at(20_000);
        svc.onTouchStart(TestEnv.touch(REAL));
        at(11_000);                 // 31s since start, 11s since touch
        assertFalse(kicked());
        at(20_000);                 // 31s since touch
        assertTrue(kicked());
        assertEquals(1, Util.realTouches);
    }

    @Test
    public void injectedTapsDoNotCount() {
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(T, 1));
        svc.evaluate();
        at(10_000);
        svc.onTouchStart(TestEnv.touch(INJECTED_ADB));
        at(10_000);
        svc.onTouchStart(TestEnv.touch(INJECTED_A11Y));
        at(11_000);
        assertTrue(kicked());
        assertEquals(2, Util.syntheticTouches);
        assertEquals(0, Util.realTouches);
    }

    @Test
    public void lockedAppBehindPulledDownShadeStillCountsAsInFront() {
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(T, 1), expandedShade());
        svc.evaluate();
        at(31_000);
        assertTrue(kicked());
        assertEquals(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE, (int) actions().get(0));
    }

    @Test
    public void lockedAppHiddenFromWindowListByTheShadeStillCountsAsInFront() {
        // What the API 35 emulator really does: once the shade is fully down, the app window
        // behind it disappears from getWindows() entirely.
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(T, 1), statusBar());
        svc.evaluate();
        at(5_000);
        windows(expandedShade());
        at(10_000);
        assertFalse(kicked());
        svc.onTouchStart(TestEnv.touch(REAL));        // touching the shade buys nothing
        at(16_000);
        assertTrue(kicked());
        assertEquals(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE, (int) actions().get(0));
        assertEquals(1, Util.coveredTouches);
    }

    @Test
    public void shadeOverAnUnlockedAppDoesNotLockAnything() {
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(OTHER, 1));
        svc.evaluate();
        windows(expandedShade());
        at(60_000);
        assertFalse(kicked());
    }

    @Test
    public void touchesOnTheShadeDoNotCount() {
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(T, 1), expandedShade());
        svc.evaluate();
        at(15_000);
        svc.onTouchStart(TestEnv.touch(REAL));
        at(16_000);
        assertTrue(kicked());
        assertEquals(1, Util.coveredTouches);
        assertEquals(0, Util.realTouches);
    }

    @Test
    public void thinStatusBarDoesNotCountAsCovering() {
        AccessibilityWindowInfo focusedBar = win(AccessibilityWindowInfo.TYPE_SYSTEM, "com.android.systemui",
                new Rect(0, 0, screen.width(), 60), 100, true, false);
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(T, 1), focusedBar);
        svc.evaluate();
        svc.onTouchStart(TestEnv.touch(REAL));
        assertEquals(1, Util.realTouches);
    }

    @Test
    public void bigSystemWindowBelowAnUnreadableAppWindowIsNotCovering() {
        // Regression: an app window whose package can't be read used to be skipped, making the
        // system window under it look like it was on top.
        AccessibilityWindowInfo unknown = win(AccessibilityWindowInfo.TYPE_APPLICATION, null, screen, 50, false, false);
        AccessibilityWindowInfo sys = win(AccessibilityWindowInfo.TYPE_SYSTEM, "x", screen, 20, true, false);
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(T, 1), sys, unknown);
        svc.evaluate();
        svc.onTouchStart(TestEnv.touch(REAL));
        assertEquals(1, Util.realTouches);
        assertEquals(0, Util.coveredTouches);
    }

    @Test
    public void otherAppPictureInPictureOverLockedAppIsKickedEvenWhileTouching() {
        Rect small = new Rect(0, 0, screen.width() / 4, screen.height() / 8);
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(T, 1), win(AccessibilityWindowInfo.TYPE_APPLICATION, OTHER, small, 5, false, true));
        svc.evaluate();
        for (int i = 0; i < 2; i++) {
            svc.onTouchStart(TestEnv.touch(REAL));
            at(1_000);
        }
        assertFalse(kicked());
        svc.onTouchStart(TestEnv.touch(REAL));
        at(1_100);
        assertTrue(kicked());
        assertTrue(Util.lastKickText.contains("share the screen"));
    }

    @Test
    public void splitScreenWithAnotherAppIsKicked() {
        Rect top = new Rect(0, 0, screen.width(), screen.height() / 2);
        Rect bottom = new Rect(0, screen.height() / 2, screen.width(), screen.height());
        TestEnv.addRule(T, 30, 3_600_000);
        windows(win(AccessibilityWindowInfo.TYPE_APPLICATION, T, bottom, 1, false, false),
                win(AccessibilityWindowInfo.TYPE_APPLICATION, OTHER, top, 2, true, false));
        svc.evaluate();
        svc.onTouchStart(TestEnv.touch(REAL));
        at(3_100);
        assertTrue(kicked());
    }

    @Test
    public void tinyOtherAppWindowAndSystemDialogsAreIgnored() {
        Rect tiny = new Rect(0, 0, 10, 10);
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(T, 1),
                win(AccessibilityWindowInfo.TYPE_APPLICATION, OTHER, tiny, 3, false, false),
                win(AccessibilityWindowInfo.TYPE_APPLICATION, "com.google.android.permissioncontroller",
                        new Rect(0, 0, screen.width(), screen.height() / 2), 4, false, false));
        svc.evaluate();
        for (int i = 0; i < 10; i++) {
            svc.onTouchStart(TestEnv.touch(REAL));
            at(1_000);
        }
        assertFalse(kicked());
    }

    @Test
    public void unlockedAppIsLeftAlone() {
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(OTHER, 1));
        svc.evaluate();
        at(120_000);
        assertFalse(kicked());
    }

    @Test
    public void nothingHappensWithScreenOffOrLocked() {
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(T, 1));
        shadowOf(svc.getSystemService(PowerManager.class)).setIsInteractive(false);
        svc.evaluate();
        at(60_000);
        assertFalse(kicked());
        shadowOf(svc.getSystemService(PowerManager.class)).setIsInteractive(true);
        shadowOf(svc.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        at(60_000);
        assertFalse(kicked());
        // Unlocking gives a fresh idle window rather than an instant kick.
        shadowOf(svc.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        at(1_000);
        assertFalse(kicked());
        at(30_000);
        assertTrue(kicked());
    }

    @Test
    public void ruleEndingStopsEnforcement() {
        TestEnv.addRule(T, 30, 20_000);
        windows(app(T, 1));
        svc.evaluate();
        at(25_000);
        at(30_000);
        assertFalse(kicked());
    }

    @Test
    public void warningPillShowsForLastTenSeconds() {
        TestEnv.addRule(T, 30, 3_600_000);
        windows(app(T, 1));
        svc.evaluate();
        WindowManager wm = svc.getSystemService(WindowManager.class);
        int before = TestEnv.overlays(svc).size();
        at(19_000);
        assertEquals(before, TestEnv.overlays(svc).size());
        at(2_000);
        assertEquals(before + 1, TestEnv.overlays(svc).size());
        assertTrue(TestEnv.allText(TestEnv.overlays(svc).get(before)).contains("leaving Target in 9s"));
        svc.onTouchStart(TestEnv.touch(REAL));
        at(1_000);
        assertEquals(before, TestEnv.overlays(svc).size());
    }

    @Test
    public void touchWatcherIsAOnePixelAccessibilityOverlayThatSeesOutsideTouches() {
        WindowManager wm = svc.getSystemService(WindowManager.class);
        View watcher = null;
        for (View v : TestEnv.overlays(svc)) {
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) v.getLayoutParams();
            if (lp.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                    && (lp.flags & WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH) != 0) {
                assertEquals(1, lp.width);
                assertEquals(1, lp.height);
                assertTrue((lp.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0);
                watcher = v;
            }
        }
        assertNotNull("watcher overlay added", watcher);
        MotionEvent e = TestEnv.touch(REAL);
        watcher.dispatchTouchEvent(e);
        assertEquals(1, Util.realTouches);
    }

    @Test
    public void connectingStartsTheAlwaysOnService() {
        android.content.Intent started =
                shadowOf((android.app.Application) TestEnv.ctx()).getNextStartedService();
        assertNotNull(started);
        assertEquals(GuardService.class.getName(), started.getComponent().getClassName());
    }
}
