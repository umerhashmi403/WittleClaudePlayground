# Locked Launcher

A minimal Android home screen with **no way to uninstall apps from it**. It shows
every app that has an icon, sorted A to Z, with a search box. Tapping opens the app.
That's all it does.

What's deliberately missing:

- No long-press menu anywhere, so no "Uninstall", no "App info", no app shortcuts.
  Long presses are caught and ignored (`HomeActivity.kt`).
- No drag and drop, so no "drop here to uninstall" target.
- No link to any app's App info page and no settings screen of its own.
- No libraries beyond the Android framework, so nothing can add those back by accident.

## Build it

**Option A: Android Studio (easiest on a PC)**
1. Open this folder in Android Studio (File > Open).
2. Let it sync, then Build > Build App Bundle(s) / APK(s) > Build APK(s).
3. The APK is at `app/build/outputs/apk/debug/app-debug.apk`.

**Option B: GitHub, without installing anything**
1. In the WittleClaudePlayground repo, the `locked-launcher` workflow
   (`.github/workflows/locked-launcher.yml`) builds the APK and runs the emulator
   tests on every push that changes this folder.
2. Open the repo's Actions tab, pick the latest run, and download
   `locked-launcher-apk`.

## Install and make it the default

1. Copy the APK to the phone and open it. Allow "Install unknown apps" for the file
   manager when asked. If Family Link blocks the install, approve it from the parent
   side.
2. Press Home. If Android asks which home app to use, pick **Locked Launcher** and
   choose **Always**. Otherwise go to Settings > Apps > Choose default apps >
   Home app and pick it there.

## Turn on uninstall protection (device admin)

While device admin is off, a red banner at the top of the launcher says so. Tap it
and Android shows its own "Activate device admin app?" screen. Tap Activate and the
banner goes away.

While admin is on, the launcher itself can't be uninstalled. Settings offers only
"Deactivate & uninstall", and `adb uninstall` is refused [5]. To remove it, turn
admin off first in Settings > Security and privacy > Other security settings >
Device admin apps (the menu path may vary by One UI version). Block that screen in
StayFocused to make this stick. The launcher asks for no admin policies: it can't
lock, wipe, or change anything on the phone.

This only protects the launcher. Legacy device admin can't protect other apps.

## Turn on the uninstall blocker (protects every app)

`UninstallGuardService` is an accessibility service. When the system's
"Do you want to uninstall this app?" screen opens, from Settings, App info, another
launcher or anything else that uses Android's package installer, it:

1. covers the whole screen with a black "Uninstalling apps is blocked" layer that
   swallows every tap, and
2. presses Back to cancel the dialog. It keeps pressing Back every 0.3 s until the
   dialog is gone, then switches to Home if Back hasn't worked after 5 s. Then the
   layer disappears. As a safety net, the layer always drops after 20 s, even if
   the dialog somehow survives Back and Home. That way a stuck layer can never
   lock you out of the phone.

It blocks **all** uninstalls through that screen, including ones you want. To
uninstall something on purpose, turn the blocker off first.

**Setup.** A second red banner shows while the blocker is off. Tap it, find
"Locked Launcher uninstall blocker" in Accessibility (on Samsung it's usually under
Installed apps), and turn it on. On Android 13 and later, a sideloaded app's
accessibility switch may be greyed out as a "restricted setting". If so, open
Settings > Apps > Locked Launcher, tap the ⋮ menu, choose **Allow restricted
settings**, and try again [6]. Then block the Accessibility settings screen in
StayFocused, because turning the service off there disables the blocker. Also add
Locked Launcher to Settings > Battery > Background usage limits > **Never sleeping
apps**.

### How fast is it? What's confirmed vs. what you need to test

Confirmed from Android's source code (AOSP) [7]:
- The uninstall screen deliberately hides "draw over other apps" overlays
  (`SYSTEM_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS`). That hiding only applies to
  system-alert and toast window types. This blocker uses an **accessibility
  overlay**, a different type, so in stock Android it isn't hidden.
- The uninstall screen's activity class names contain "Uninstall"
  (`UninstallerActivity`, and `UninstallLaunch` in the newer installer). That's what
  the blocker matches on, with a fallback on the dialog's text.
- The blocking window is created when the service starts. At block time it only
  becomes visible and touchable, so no new window has to be built.
- Accessibility events are delivered with no batching delay (`notificationTimeout=0`).

**Not instant, though.** The service only hears about the dialog after Android has
put it on screen, and the layer takes about a frame or so to draw after that. The
dialog's OK button is created at the same time as the screen ([source][7]), so the
blocker gets no head start. I expect that gap to be tens of milliseconds, during
the dialog's fade-in animation. That's far faster than anyone can see the dialog and
react, but a blind tap timed for exactly where OK will appear could in theory land
inside it. I couldn't measure this, because there's no phone or emulator here.

Test these on the F24:
1. **Does the layer show on the uninstall screen at all?** Samsung modifies the
   package installer, so check for Samsung-specific overlay hiding. Install any small
   throwaway app, then try to uninstall it from Settings > Apps.
2. **Race test.** Start the uninstall and hammer the spot where OK appears as fast
   as you can, 20 to 30 times. The throwaway app should survive every time.
3. **Other entry points.** Try uninstalling the throwaway app from Galaxy Store and
   Play Store. Their own confirm dialogs aren't the package installer, so the blocker
   probably won't catch them. StayFocused/Family Link need to cover those.
4. **Language.** If the phone isn't in English, the text fallback won't match. The
   class-name check should still work.

## After a reboot: 60-second touch lock (for Tasker)

After the phone restarts, the uninstall blocker service also puts up a black
"Starting up… Apps unlock in N s" screen that swallows every touch, so Tasker can
finish its boot tasks before any app can be opened (`BootLock.kt`).

- **When it starts:** the moment the phone is first unlocked after the reboot. It
  never covers the lock screen, so the PIN can always be entered. When Android
  sends `BOOT_COMPLETED` (the broadcast Tasker's *Device Boot* event runs on), the
  minute restarts from then, so Tasker always gets a full 60 s. The lock can be
  longer than 60 s, never shorter.
- **What it blocks:** taps anywhere, including the status bar (so the notification
  shade can't be pulled down) and the 3-button navigation keys. On Android 15+ it
  also claims touchscreen input before the system sees it, which stops gesture
  navigation (swipe home, back, recents) too. It closes the notification shade
  every 0.5 s in case anything opens it. Power and volume buttons still work.
- **Can't be cut short:** the countdown uses `elapsedRealtime` (time since boot,
  including sleep), so changing the clock or sleeping the phone doesn't shorten it.
  It's saved in device-protected storage, so if the service crashes or is
  restarted, it comes back with the same end time.
- **Backup:** if the accessibility service isn't running, the home screen itself
  refuses to open apps for the same minute (it shows a "Starting up" toast).
- **Not a reboot:** turning the service on, or updating the app, more than 10
  minutes after boot doesn't start a lock. (On first install within 10 minutes of a
  reboot, you'll get one 60 s lock.)
- **Trade-off:** during that minute touches can't answer an incoming call either.

The accessibility service needs to be on for the full-screen lock, so the setup
in the section above still applies. The service is now *direct-boot aware*, so
Android starts it on the lock screen and the lock is ready the instant you unlock.

Tested on Android emulators (API 30, 35, 36) by `ci/e2e.sh`, which reboots with
and without a PIN, taps with real touchscreen events, kills the service mid-lock,
and checks the lock comes off no earlier than 60 s. Test on the F24 too: reboot,
unlock, and try to open an app, pull down the shade and swipe home during the
minute.

## Optional: hide store/cleaner icons

`hiddenPackages` near the top of `HomeActivity.kt` removes apps from the grid.
Settings (`com.android.settings`) is hidden by default; open it from the gear
icon in the notification shade instead.
This only hides the icon, it does not block the app. Commented examples are Galaxy
Store and Files by Google, both of which can remove apps.

## What this does NOT protect against

Be clear-eyed about these. Each one is a way around a launcher-only approach.

| Gap | Why it works | What you can do |
|---|---|---|
| **Switching the home app back** | Settings > Apps > Choose default apps > Home app. One UI Home (Samsung's launcher) is always installed and does allow uninstall from long-press. | Block that Settings screen with your blocker if it supports blocking specific Settings pages. With ADB you can disable One UI Home: `adb shell pm disable-user --user 0 com.sec.android.app.launcher` (undo with `pm enable`). **Only do this once Locked Launcher has worked for a few days**, or you can end up with no home screen. |
| **Installing another launcher** | Any launcher from a store gets its own uninstall menu. | Family Link app approvals already stop new installs. Keep that on. |
| **Safe mode** | Holding the power-off button boots with all downloaded apps off, including StayFocused and this launcher, and One UI Home comes back. Only a device-owner policy (`DISALLOW_SAFE_BOOT`) can block safe mode [3]. | No good fix without device owner (see below). |
| **ADB** | `adb uninstall` / `pm uninstall` skip every app-level block [4]. | Keep Developer options off. Family Link lets a parent control this on supervised devices. Check it's set to off. |
| **Other apps that uninstall** | Galaxy Store, cleaners ("unused apps" in Files by Google or My Files), and App info pages reached from notifications or Recents. | Block or hide those apps, and make sure your blocker covers App info from every entry point, not just the Settings app. |
| **Rapid repeated uninstalls in Settings** | That's StayFocused's known weakness and a launcher can't fix it. | See device owner below. |

## The only real fix: device owner

Android has one API that blocks uninstalling an app everywhere, including in
Settings, the Play Store and ADB: `DevicePolicyManager.setUninstallBlocked()` [2].
Only a **device owner** or **profile owner** app can call it, not a normal device
admin. Making an app device owner needs ADB (`dpm set-device-owner`) on a phone with
**no accounts signed in**, which means removing the Google account and Family Link
supervision first, then setting it up again. It's a big job, and Family Link may not
coexist with another device owner. It is the only approach that actually closes the
rapid-uninstall gap. If you want to try it, it can be built on top of this launcher.

## Sources

1. Home screen intent filter (`CATEGORY_HOME`): https://developer.android.com/reference/android/content/Intent#CATEGORY_HOME
   and package visibility (`<queries>`): https://developer.android.com/training/package-visibility
2. `setUninstallBlocked` (device or profile owner only): https://developer.android.com/reference/android/app/admin/DevicePolicyManager#setUninstallBlocked(android.content.ComponentName,%20java.lang.String,%20boolean)
3. `DISALLOW_SAFE_BOOT`: https://developer.android.com/reference/android/os/UserManager#DISALLOW_SAFE_BOOT
4. ADB package manager commands: https://developer.android.com/tools/adb#pm
5. Device administration overview: https://developer.android.com/work/device-admin
6. Restricted settings on Android 13+: https://support.google.com/android/answer/12623953 (Google help page; this link couldn't be opened from my environment to double-check)
7. AOSP `UninstallerActivity` (adds the overlay-hiding flag and creates the dialog in
   `onCreate`): https://github.com/aosp-mirror/platform_frameworks_base/blob/main/packages/PackageInstaller/src/com/android/packageinstaller/UninstallerActivity.java ;
   `WindowState.setForceHideNonSystemOverlayWindowIfNeeded` (only hides system-alert
   and toast types): https://github.com/aosp-mirror/platform_frameworks_base/blob/main/services/core/java/com/android/server/wm/WindowState.java ;
   `WindowManager.LayoutParams.isSystemAlertWindowType` (doesn't include
   `TYPE_ACCESSIBILITY_OVERLAY`): https://github.com/aosp-mirror/platform_frameworks_base/blob/main/core/java/android/view/WindowManager.java

Samsung menu names and the One UI Home package name are from general knowledge of
One UI and may differ slightly by version.
