# Pop-up Closer

Android app (accessibility service + plain device admin) that closes any app opened in a **pop-up view**
(Samsung) / freeform floating window by pressing the window's close (X) button.

## How it works
1. On every window change it lists windows (`AccessibilityService.getWindows()`).
2. **Geometry:** an application window that fills neither the screen's width nor its height, is not
   picture-in-picture and isn't a split-screen tile is a *candidate* (`core/PopupDetector.floatingWindows`).
3. **Caption evidence:** dialogs look the same geometrically, so a candidate is only acted on if pop-up caption
   controls are found around its top edge: a `close_window`/`maximize_window` id, a caption/handle id, or a
   description like "YouTube app in Pop-up window" (`core/PopupDetector.analyze`).
4. **Close:** click the X (accessibility click, then a real injected tap). If only the bar/handle is visible
   (One UI 3+ hides the buttons behind it), tap it first to reveal the X. If nothing works and the pop-up has
   input focus, press Back. It gives up after 5 s and retries 10 s later.
5. **Touch blocking** while closing (`TouchBlocker`): a full-screen accessibility overlay, plus on Android 15+
   a claim on touchscreen motion events. It has a gap for the app's own taps and a hard 5 s limit.

Device admin has no policies; it only means Android won't uninstall the app until the admin is deactivated.
There is no anti-tamper.

## Setup on the phone
1. Install `PopupCloser.apk`.
2. Open the app → **Turn on the accessibility service**. If the switch is greyed out (Android 13+):
   App info → ⋮ → **Allow restricted settings**, then turn it on.
3. **Activate device admin**.
4. **Open a test pop-up** (Samsung opens it as a pop-up): it should close by itself. If not, use **Record screen in 5 s** while a pop-up is
   open, then **Share diagnostics**.

## Verified
- Samsung Galaxy S24 FE (SM-S721U1), One UI 8 / Android 16: pop-up bar is a separate SystemUI window with
  `com.android.systemui:id/close_window` ("Close <app>"); test pop-up, Settings and the app itself closed in
  190–350 ms.
- Emulators API 30/35/36 (CI). Touch-blocking measurements with real touchscreen input: the overlay blocks taps
  and drags on the pop-up and the 3-button Back key but not gesture-nav Back; the Android 15+ touchscreen claim
  blocks all of them; the app's own taps get through on both.

## Build / test
```
./gradlew testDebugUnitTest assembleRelease   # needs Android SDK 36
```
GitHub Actions (`.github/workflows/popup-closer.yml`) runs unit tests, then `ci/e2e.sh` on API 30/35/36
emulators (freeform windows via `am start --windowingMode 5`), and force-pushes results to the
`ci-results` branch. The debug build contains `DebugReceiver`, a CI-only hook; the release APK does not.

The signing key in `keystore/` is committed deliberately so every build installs as an update over the last
(an active device admin can't be uninstalled until deactivated).
