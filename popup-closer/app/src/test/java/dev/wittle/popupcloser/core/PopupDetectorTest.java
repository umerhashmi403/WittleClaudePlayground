package dev.wittle.popupcloser.core;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public class PopupDetectorTest {
    // 1080x2400 phone, density 2.625 (411dp wide); status bar 63px, gesture nav bar 63px.
    private static Screen phone() {
        return new Screen(1080, 2400, 2.625f).insets(new int[]{0}, new int[]{63}, new int[]{0}, new int[]{63});
    }

    private static List<WinSnap> list(WinSnap... w) {
        return new ArrayList<>(Arrays.asList(w));
    }

    private static WinSnap fullscreen(int id, String pkg) {
        WinSnap w = WinSnap.app(id, pkg, new Box(0, 0, 1080, 2400));
        w.layer = 1;
        return w;
    }

    /** Samsung-like default pop-up: ~88% wide, centred, mid-screen. */
    private static WinSnap popup(int id, String pkg) {
        WinSnap w = WinSnap.app(id, pkg, new Box(65, 600, 1015, 1700));
        w.layer = 5;
        return w;
    }

    // ------------------------------------------------------------ geometry

    @Test public void fullscreenAppIsNotFloating() {
        assertTrue(PopupDetector.floatingWindows(list(fullscreen(1, "com.a")), phone()).isEmpty());
    }

    @Test public void legacyInsetFullscreenIsNotFloating() {
        WinSnap w = WinSnap.app(1, "com.a", new Box(0, 63, 1080, 2337));
        assertTrue(PopupDetector.floatingWindows(list(w), phone()).isEmpty());
    }

    @Test public void popupOverFullscreenIsFloating() {
        List<WinSnap> f = PopupDetector.floatingWindows(list(fullscreen(1, "com.a"), popup(2, "com.b")), phone());
        assertEquals(1, f.size());
        assertEquals(2, f.get(0).id);
    }

    @Test public void popupWithEqualSideMarginsMatchingNoInsetIsFloating() {
        // Side margins of 63px equal the status bar height, but status bar offsets apply only to the top edge.
        WinSnap p = WinSnap.app(2, "com.b", new Box(63, 700, 1017, 1600));
        assertEquals(1, PopupDetector.floatingWindows(list(fullscreen(1, "com.a"), p), phone()).size());
    }

    @Test public void portraitSplitScreenIsNotFloating() {
        WinSnap top = WinSnap.app(1, "com.a", new Box(0, 0, 1080, 1180));
        WinSnap bottom = WinSnap.app(2, "com.b", new Box(0, 1220, 1080, 2400));
        WinSnap div = WinSnap.of(3, WinSnap.TYPE_SPLIT_SCREEN_DIVIDER, "com.android.systemui", new Box(0, 1180, 1080, 1220));
        assertTrue(PopupDetector.floatingWindows(list(top, bottom, div), phone()).isEmpty());
    }

    @Test public void landscapeSplitScreenIsNotFloating() {
        Screen land = new Screen(2400, 1080, 2.625f).insets(new int[]{0}, new int[]{63}, new int[]{126}, new int[]{0});
        WinSnap left = WinSnap.app(1, "com.a", new Box(0, 0, 1180, 1080));
        WinSnap right = WinSnap.app(2, "com.b", new Box(1220, 0, 2274, 1080));
        assertTrue(PopupDetector.floatingWindows(list(left, right), land).isEmpty());
    }

    @Test public void threeWaySplitTilesAreNotFloating() {
        WinSnap top = WinSnap.app(1, "com.a", new Box(0, 0, 1080, 1180));
        WinSnap bl = WinSnap.app(2, "com.b", new Box(0, 1220, 520, 2400));
        WinSnap br = WinSnap.app(3, "com.c", new Box(560, 1220, 1080, 2400));
        assertTrue(PopupDetector.floatingWindows(list(top, bl, br), phone()).isEmpty());
    }

    @Test public void popupOverSplitScreenIsFloating() {
        WinSnap top = WinSnap.app(1, "com.a", new Box(0, 0, 1080, 1180));
        WinSnap bottom = WinSnap.app(2, "com.b", new Box(0, 1220, 1080, 2400));
        WinSnap div = WinSnap.of(3, WinSnap.TYPE_SPLIT_SCREEN_DIVIDER, "com.android.systemui", new Box(0, 1180, 1080, 1220));
        WinSnap p = WinSnap.app(4, "com.c", new Box(100, 900, 980, 1600)); // overlaps the divider
        List<WinSnap> f = PopupDetector.floatingWindows(list(top, bottom, div, p), phone());
        assertEquals(1, f.size());
        assertEquals(4, f.get(0).id);
    }

    @Test public void pipIsNotFloating() {
        WinSnap pip = WinSnap.app(2, "com.b", new Box(600, 1700, 1040, 1950));
        pip.pip = true;
        assertTrue(PopupDetector.floatingWindows(list(fullscreen(1, "com.a"), pip), phone()).isEmpty());
    }

    @Test public void bottomSheetIsNotFloating() {
        WinSnap sheet = WinSnap.app(2, "android", new Box(0, 1400, 1080, 2400));
        assertTrue(PopupDetector.floatingWindows(list(fullscreen(1, "com.a"), sheet), phone()).isEmpty());
    }

    @Test public void tinyWindowIgnored() {
        WinSnap tiny = WinSnap.app(2, "com.b", new Box(500, 500, 600, 600));
        assertTrue(PopupDetector.floatingWindows(list(fullscreen(1, "com.a"), tiny), phone()).isEmpty());
    }

    @Test public void cornerParkedPopupIsStillFloating() {
        WinSnap p = WinSnap.app(2, "com.b", new Box(-200, 1500, 500, 2400)); // dragged into a corner, partly off-screen
        assertEquals(1, PopupDetector.floatingWindows(list(fullscreen(1, "com.a"), p), phone()).size());
    }

    // ------------------------------------------------------------ analysis

    @Test public void aospDecorCaptionCloseIsFound() {
        WinSnap p = popup(2, "com.b");
        p.add(NodeSnap.of("", "B app in Pop-up window.", "", p.bounds, false));
        p.add(NodeSnap.of("android:id/maximize_window", "Maximize", "", new Box(850, 605, 930, 680), true));
        p.add(NodeSnap.of("android:id/close_window", "Close", "", new Box(935, 605, 1010, 680), true));
        List<WinSnap> all = list(fullscreen(1, "com.a"), p);
        PopupDetector.Analysis a = PopupDetector.analyze(p, all, phone());
        assertTrue(a.actionable());
        assertTrue(a.strongEvidence);
        assertNotNull(a.close);
        assertEquals("android:id/close_window", a.close.node.viewId);
    }

    @Test public void systemUiCaptionWindowCloseIsFound() {
        WinSnap p = popup(2, "com.b");
        WinSnap cap = WinSnap.of(3, WinSnap.TYPE_SYSTEM, "com.android.systemui", new Box(65, 560, 1015, 640));
        cap.add(NodeSnap.of("com.android.systemui:id/close_window", "Close", "", new Box(930, 565, 1010, 635), true));
        PopupDetector.Analysis a = PopupDetector.analyze(p, list(fullscreen(1, "com.a"), p, cap), phone());
        assertTrue(a.actionable());
        assertNotNull(a.close);
        assertEquals(3, a.close.node.windowId);
    }

    @Test public void samsungStyleHandleOnlyGivesHandleTarget() {
        WinSnap p = popup(2, "com.google.android.youtube");
        WinSnap cap = WinSnap.of(3, WinSnap.TYPE_SYSTEM, "android", new Box(440, 600, 640, 640));
        cap.add(NodeSnap.of("", "Pop-up view handle", "", new Box(440, 600, 640, 640), true));
        PopupDetector.Analysis a = PopupDetector.analyze(p, list(fullscreen(1, "com.a"), p, cap), phone());
        assertTrue(a.actionable());
        assertNull(a.close);
        assertNotNull(a.handle);
        assertEquals(540, a.handle.tapX);
        assertEquals(620, a.handle.tapY);
    }

    @Test public void closeExposedAsCustomActionOnCaption() {
        WinSnap p = popup(2, "com.b");
        p.add(NodeSnap.of("", "B app in pop-up view", "", new Box(65, 600, 1015, 650), true).withAction(0x7f0a0001, "Close"));
        PopupDetector.Analysis a = PopupDetector.analyze(p, list(fullscreen(1, "com.a"), p), phone());
        assertTrue(a.actionable());
        assertNotNull(a.close);
        assertNotNull(a.close.action);
        assertEquals(0x7f0a0001, a.close.action.id);
    }

    @Test public void permissionDialogIsNotActionable() {
        WinSnap d = WinSnap.app(2, "com.google.android.permissioncontroller", new Box(60, 900, 1020, 1600));
        d.add(NodeSnap.of("com.android.permissioncontroller:id/permission_message", "", "Allow X to take pictures?", new Box(100, 950, 980, 1050), false));
        d.add(NodeSnap.of("com.android.permissioncontroller:id/permission_deny_button", "", "Don't allow", new Box(100, 1450, 980, 1550), true));
        List<WinSnap> all = list(fullscreen(1, "com.a"), d);
        assertEquals(1, PopupDetector.floatingWindows(all, phone()).size()); // geometry alone can't tell
        PopupDetector.Analysis a = PopupDetector.analyze(d, all, phone());
        assertFalse(a.actionable());
        assertNull(a.close);
    }

    @Test public void appDialogWithTopCloseButtonIsNotActionable() {
        WinSnap main = fullscreen(1, "com.a");
        WinSnap dlg = WinSnap.app(2, "com.a", new Box(80, 800, 1000, 1500));
        dlg.add(NodeSnap.of("com.a:id/close", "Close", "", new Box(900, 810, 990, 900), true));
        PopupDetector.Analysis a = PopupDetector.analyze(dlg, list(main, dlg), phone());
        assertTrue(a.sameAppDialog);
        assertTrue(a.weakEvidence);
        assertFalse(a.actionable());
    }

    @Test public void excludedPackageWithGenericCloseIsNotActionable() {
        WinSnap d = WinSnap.app(2, "com.google.android.gms", new Box(80, 800, 1000, 1500));
        d.add(NodeSnap.of("com.google.android.gms:id/cancel", "Close", "", new Box(90, 810, 180, 900), true));
        PopupDetector.Analysis a = PopupDetector.analyze(d, list(fullscreen(1, "com.a"), d), phone());
        assertFalse(a.actionable());
    }

    @Test public void multiInstancePopupOfSameAppIsActionableWithCaptionEvidence() {
        WinSnap main = fullscreen(1, "com.sec.android.app.sbrowser");
        WinSnap p = popup(2, "com.sec.android.app.sbrowser");
        p.add(NodeSnap.of("android:id/close_window", "Close", "", new Box(935, 605, 1010, 680), true));
        PopupDetector.Analysis a = PopupDetector.analyze(p, list(main, p), phone());
        assertTrue(a.sameAppDialog);
        assertTrue(a.actionable());
    }

    @Test public void closeFarFromTopEdgeIsIgnored() {
        WinSnap p = popup(2, "com.b");
        WinSnap shade = WinSnap.of(3, WinSnap.TYPE_SYSTEM, "com.android.systemui", new Box(0, 1800, 1080, 2000));
        shade.add(NodeSnap.of("", "Close", "", new Box(900, 1850, 1000, 1950), true));
        PopupDetector.Analysis a = PopupDetector.analyze(p, list(fullscreen(1, "com.a"), p, shade), phone());
        assertNull(a.close);
        assertFalse(a.actionable());
    }

    @Test public void youtubeClosedCaptionButtonIsNotCaptionOrClose() {
        WinSnap p = popup(2, "com.google.android.youtube");
        p.add(NodeSnap.of("com.google.android.youtube:id/closed_caption_button", "Subtitles/closed captions", "", new Box(800, 610, 880, 690), true));
        PopupDetector.Analysis a = PopupDetector.analyze(p, list(fullscreen(1, "com.a"), p), phone());
        assertFalse(a.strongEvidence);
        assertNull(a.close);
        assertNull(a.handle);
    }

    @Test public void prefersSystemCloseOverAppClose() {
        WinSnap p = popup(2, "com.b");
        p.add(NodeSnap.of("com.b:id/close", "Close", "", new Box(80, 640, 160, 700), true));
        p.add(NodeSnap.of("android:id/close_window", "Close", "", new Box(935, 605, 1010, 680), true));
        PopupDetector.Analysis a = PopupDetector.analyze(p, list(fullscreen(1, "com.a"), p), phone());
        assertEquals("android:id/close_window", a.close.node.viewId);
    }

    @Test public void unlabelledSystemBarOnTopEdgeIsCaptionWindow() {
        WinSnap p = popup(2, "com.google.android.youtube");
        WinSnap bar = WinSnap.of(3, WinSnap.TYPE_SYSTEM, "com.android.systemui", new Box(65, 560, 1015, 640));
        bar.add(NodeSnap.of("", "", "", new Box(65, 560, 1015, 640), false));
        bar.add(NodeSnap.of("com.android.systemui:id/x7", "", "", new Box(480, 570, 600, 630), true));
        PopupDetector.Analysis a = PopupDetector.analyze(p, list(fullscreen(1, "com.a"), p, bar), phone());
        assertNotNull(a.captionWindow);
        assertTrue(a.actionable());
        assertNotNull(a.handle);
        assertEquals(540, a.handle.tapX);
        assertEquals(600, a.handle.tapY);
    }

    @Test public void statusBarIsNotCaptionWindow() {
        WinSnap p = WinSnap.app(2, "com.b", new Box(65, 90, 1015, 1200)); // pop-up dragged near the top
        WinSnap status = WinSnap.of(3, WinSnap.TYPE_SYSTEM, "com.android.systemui", new Box(0, 0, 1080, 63));
        PopupDetector.Analysis a = PopupDetector.analyze(p, list(fullscreen(1, "com.a"), p, status), phone());
        assertNull(a.captionWindow);
        assertFalse(a.actionable());
    }

    @Test public void captionWindowAloneDoesNotOverrideExcludedPackage() {
        WinSnap d = WinSnap.app(2, "com.google.android.permissioncontroller", new Box(60, 900, 1020, 1600));
        WinSnap toastLike = WinSnap.of(3, WinSnap.TYPE_SYSTEM, "android", new Box(300, 880, 780, 960));
        PopupDetector.Analysis a = PopupDetector.analyze(d, list(fullscreen(1, "com.a"), d, toastLike), phone());
        assertNotNull(a.captionWindow);
        assertFalse(a.actionable());
    }

    @Test public void systemCaptionWithCloseAppNameLabelIsFound() {
        WinSnap p = popup(2, "com.android.settings");
        WinSnap cap = WinSnap.app(3, "com.android.systemui", new Box(65, 600, 1015, 710));
        cap.add(NodeSnap.of("", "Close Settings", "", new Box(900, 610, 1010, 700), true));
        PopupDetector.Analysis a = PopupDetector.analyze(p, list(fullscreen(1, "com.a"), p, cap), phone());
        assertTrue(a.actionable());
        assertNotNull(a.close);
        assertEquals("Close Settings", a.close.node.desc);
    }

    @Test public void closeAppLabelInsideTheAppIsNotTrusted() {
        WinSnap p = popup(2, "com.b");
        p.add(NodeSnap.of("", "Close tab", "", new Box(900, 610, 1010, 700), true));
        PopupDetector.Analysis a = PopupDetector.analyze(p, list(fullscreen(1, "com.a"), p), phone());
        assertNull(a.close);
    }

    @Test public void appNotRespondingDialogCloseAppIsNeverPressed() {
        WinSnap p = popup(2, "com.b");
        WinSnap anr = WinSnap.app(3, "android", new Box(70, 500, 1010, 1420));
        anr.add(NodeSnap.of("android:id/aerr_close", "", "Close app", new Box(100, 560, 1000, 690), true));
        PopupDetector.Analysis a = PopupDetector.analyze(p, list(fullscreen(1, "com.a"), p, anr), phone());
        assertNull(a.close);
        assertFalse(a.actionable());
    }

    @Test public void notificationShadeMakesScreenBusy() {
        WinSnap shade = WinSnap.of(3, WinSnap.TYPE_SYSTEM, "com.android.systemui", new Box(0, 0, 1080, 2400));
        assertTrue(PopupDetector.screenBusy(list(fullscreen(1, "com.a"), shade), phone()));
        WinSnap statusBar = WinSnap.of(4, WinSnap.TYPE_SYSTEM, "com.android.systemui", new Box(0, 0, 1080, 63));
        assertFalse(PopupDetector.screenBusy(list(fullscreen(1, "com.a"), statusBar), phone()));
    }

    // ------------------------------------------------------------ labels

    @Test public void closeLabels() {
        for (String s : new String[]{"Close", "close.", "Close window", "Close app", "Close pop-up view", "閉じる", "닫기", "Schließen"}) {
            assertTrue(s, Labels.isCloseLabel(s));
        }
        for (String s : new String[]{"Closed", "Close friends", "Enclose", "Minimize", "Maximize", "Close all tabs", "", null}) {
            assertFalse(String.valueOf(s), Labels.isCloseLabel(s));
        }
    }

    @Test public void captionDescriptions() {
        assertTrue(Labels.isCaptionDesc("YouTube app in Pop-up window."));
        assertTrue(Labels.isCaptionDesc("Pop-up view handle"));
        assertTrue(Labels.isCaptionDesc("Freeform window"));
        assertFalse(Labels.isCaptionDesc("Pop-up blocked"));
        assertFalse(Labels.isCaptionDesc("Show as pop-up"));
    }
}
