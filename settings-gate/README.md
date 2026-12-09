# Settings Gate 2.9

A device-owner app for Android 10–17 (built for a Samsung Galaxy F24). It replaces Family Link's
install approvals and punishes tampering with your blocker apps:

- **Settings stays usable (2.8).** Settings Gate no longer closes Settings. Keeping Settings closed is
  left to your other blockers (StayFocused, AppLock); Settings Gate punishes what's done in it. While
  Settings is locked, switching off anything a protected app is expected to keep starts the lockdown
  below. A short list of apps (Digital Wellbeing, Samsung's Device care and Modes and Routines, Settings
  search where it's a separate app) is paused while locked where Android allows it; Android 15 and
  later refuse to pause Settings itself.
- **Watchdog.** Settings Gate's accessibility service checks the protected apps every 3 seconds and on
  every screen change, runs daily limits, and switches its own and your blockers' accessibility
  services straight back on if anyone turns them off. It starts during early boot, before the phone
  is unlocked.
- **Restart on pinning.** If anything is pinned while Settings is locked, or something is still pinned
  when an unlock ends, the phone restarts. Pinning Settings is the usual way to beat
  accessibility-based blockers like StayFocused and AppLock. Pinning is also switched off at setup.
- **Device-admin tripwire (2.1).** Android lets no app keep another app's device admin on, so if a
  protected app's admin is switched off while Settings is locked, Settings Gate notes it on its main
  screen and restarts the phone. Changes made during a Settings unlock are accepted.
- **Running check (2.9, tick it per app).** An accessibility service that's switched on but no
  longer connected to Android (stopped, killed or disabled while asleep) is reconnected twice, then
  starts the lockdown after 3 minutes. It's offered in Admin options but not ticked by default. It reads Android's own list of connected services, so a service that stays
  connected while doing nothing (frozen, or stuck crashing) can still count as running.
- **Blocker status (2.9).** A screen on the main page, no password: each protected app's
  accessibility service running or not, its foreground services starting and stopping (needs usage
  access; information only, never a lockdown), and a log of what changed.
- **Diagnostics (2.9).** In Blocker status: *Save diagnostics report* writes one text file to
  Downloads, and *Diagnostics mode* adds a notification whose *Capture screen* button records the
  layout of whatever is on screen. Settings Gate also keeps its own log across restarts. Made for
  testing on a real phone; the report never contains the password.
- **Protected apps.** Your blockers can't be uninstalled, force-stopped, have data cleared or have
  their permissions revoked.
- **Expected permissions (2.5).** For each protected app you tick what must stay on: accessibility
  service, device admin, notification access, display over other apps, usage access, alarms &
  reminders, modify system settings, *not paused* (2.6: Focus mode, app timers, Pause app),
  *Battery: Unrestricted*, *Pause app activity / remove permissions if unused: off*, and runtime
  permissions (which Settings Gate grants and locks on itself). See *What Settings Gate can watch*
  below.
- **Tamper lockdown (2.2).** If anything expected stays off for 8 seconds while Settings is locked
  (2.6: an app update briefly looks like tampering), every other app is
  paused, calls and texts are blocked (emergency calls still work), and a call in progress is ended,
  until it's back on. It survives restarts.
- **Restore session (2.3).** During a lockdown, *Restore permissions* opens a session pinned by the
  device owner where only Settings, the protected apps and Digital Wellbeing can be used. It's how a
  lockdown ends without the password. The moment everything expected
  is back on, the lockdown ends and the phone restarts. No password needed; no time limit. Only they (and Android's own services) may switch on accessibility
  services while Settings is locked.
- **Reset protection (2.6, optional).** After a recovery-mode reset, only the Google accounts you name
  can set the phone up again.
- **App installs behind the password.** No installs or updates (Play Store included), sideloading,
  uninstalls or force stops until app installs are unlocked.
- **Daily limits (2.7).** Minutes per day for apps that aren't protected, like Family Link's app
  limits. When an app's time is used up it's paused until midnight, with a warning 5 minutes before.
  **Anyone can make limits stricter** (add one, or lower one) from the main screen; **raising or
  removing a limit needs the password**.

The password unlocks **Settings** (the tamper checks, the date and default-apps rules and the paused
list) and **app installs and uninstalls** separately, each for 5–60 minutes. Both relock on a timer, with *Lock now*, and on every restart. Quick-panel toggles (Wi-Fi,
Bluetooth, airplane mode, flashlight and so on) keep working while locked.

## Family Link: pick one

**Family Link and Settings Gate can't both be active on the same phone.** Family Link's supervision
component makes itself the phone's *profile owner*, and Android allows a device owner or a profile
owner on the main user, never both:

- If Family Link is active, `dpm set-device-owner` fails with "the user already has a profile owner".
- If Settings Gate is the device owner first, Family Link can't become profile owner, so signing in a
  supervised account won't complete.

Stop supervision (from the parent's Family Link app) or remove the supervised account first. Signing in
afterwards with a normal Google account is fine.

## One-time setup (needs a computer)

**Every adb step comes before the password.** Setting the password switches USB debugging off.

1. **Back up the phone.** The easiest route is a factory reset, skipping account sign-in during setup.
2. **Remove every account and extra profile.** The device-owner command refuses if any account exists.
   - Settings › Accounts and backup › Manage accounts: remove Google, Samsung and any others.
   - Delete **Secure Folder** and turn off **Dual Messenger** if used (each counts as an extra user).
   - Turn off **Auto Blocker** (Settings › Security and privacy › Auto Blocker); it blocks adb over USB.
3. **Turn on USB debugging.** Settings › About phone › Software information › tap *Build number* 7 times,
   then Settings › Developer options › USB debugging. Connect the phone and allow the computer.
4. **Install, make it device owner, grant the permission, turn pinning off.** Install
   [Android platform-tools](https://developer.android.com/tools/releases/platform-tools), then:

   ```
   adb shell dumpsys account          # must list no accounts
   adb install SettingsGate.apk
   adb shell dpm set-device-owner app.settingsgate/.AdminReceiver
   adb shell pm grant app.settingsgate android.permission.WRITE_SECURE_SETTINGS
   adb shell settings put system lock_to_app_enabled 0
   adb shell appops set app.settingsgate GET_USAGE_STATS allow   # optional: Blocker status's foreground-service log
   ```

   Expected: `Success: Device owner set to package app.settingsgate`, then no output from the last two.
   Settings Gate's setup screen shows these three steps as a checklist.
5. **Sign back in** to Google, Samsung, etc., and make sure your blocker apps are installed with their
   accessibility services and device admin switched on.
6. **Set the password.** Open Settings Gate and tap *Set password*. Hand the phone to the person who will
   hold the password. Settings locks, the watchdog switches itself on and USB debugging turns off.
7. **Protect your blockers.** Admin options › *Protected apps*: one package name per line (the part
   after `id=` in a Play Store link), then *Save protected apps*.

Common `dpm` errors:

| Error mentions | Fix |
|---|---|
| "already some accounts on the device" | An account is still there; check `adb shell dumpsys account`. Right after a restart Android reports this until it has finished booting: wait a minute and retry. |
| "already several users" | Secure Folder, Dual Messenger, or another user still exists. |
| "already has a profile owner" | Family Link supervision or a work profile is still active. |

## Daily use

- **Settings:** works while locked. To switch off something a protected app is expected to keep, or
  to change the date, time or default apps, open Settings Gate, enter the password, pick 5/15/30/60
  minutes and tap *Unlock Settings*. Anything expected that's still off when Settings relocks starts
  the lockdown; to stop expecting it, untick it in Admin options.
- **Installing, updating or uninstalling apps:** enter the password and tap *Allow app installs and
  uninstalls*. Settings stays locked. Play Store updates wait until this is unlocked, so unlock it now
  and then.
- **Blocker status:** on the main screen, no password. Shows whether each protected app's
  accessibility service is running and its foreground services, with a log. Without usage access it
  has a button to Settings › Usage access to grant it.
- **Diagnostics:** Blocker status › *Save diagnostics report* saves
  `Download/SettingsGate-diagnostics-<date>.txt` and offers to share it. It holds:
  - device and One UI build;
  - Settings Gate's state and the rules Android is enforcing;
  - accessibility: switched on vs actually running;
  - each protected app in detail (version, installer, app-op modes, battery, every watched item);
  - 24 hours of the protected apps' usage events;
  - Samsung Device care's and Digital Wellbeing's activities and providers;
  - daily limits, the Blocker status log, the screen captures, and Settings Gate's own log (kept
    across restarts, with a state line every 10 minutes).

  *Diagnostics mode* adds a notification: open any screen, pull the notification down and tap
  *Capture screen*.
- **Daily limits:** *Daily limits (make stricter)* on the main screen lists your apps with today's time.
  Type minutes per day next to an app (0 blocks it) and tap *Save limits*. Without the password you can
  only add a limit or lower one; anything else stays as it was. With the password, Admin options ›
  *Daily limits (any change)* can raise or remove them too.
- A notification counts down and has a *Lock now* button, which locks both.

## Admin options (password)

- **Daily limits (any change).** The same list, where limits can also be raised or removed.
- **Protected apps.** One package name per line. A newly protected app starts with everything it has
  on now expected, plus not paused, unrestricted battery and keeping permissions when unused.
- **Expected to stay on.** A tick box per item for each protected app, showing whether it's on now.
  Saving while Settings is locked with a ticked item off asks first, since that starts a lockdown.
- **Paused while Settings is locked** (paused where Android allows it, never closed). Default: `com.android.settings`,
  `com.android.settings.intelligence`, `com.google.android.settings.intelligence`,
  `com.samsung.android.lool`, `com.samsung.android.app.routines`, `com.google.android.apps.wellbeing`,
  `com.samsung.android.forest`. Packages that aren't installed are ignored. Android 15 and later refuse to
  pause Settings itself, so it stays usable; on Android 14 and older it's paused too (remove it from
  the list to keep it usable). Settings search is paused where it's a separate app. Updating from 2.5 adds the two Digital Wellbeing
  packages to a saved list once.
- **Reset protection.** Google account IDs, one per line; empty switches it off. To find an ID, the
  password holder opens Google's [People API `people.get` page](https://developers.google.com/people/api/rest/v1/people/get),
  uses *Try this method* with `resourceName` = `people/me` and `personFields` = `names`, signs in, and
  copies the digits after `people/` in the answer. Before switching it on, make sure **OEM unlocking**
  in Developer options is off: Google notes that reset protection does nothing while it's on. A new
  account can take up to 72 hours to count. If every named account is lost, a recovery-mode reset leaves
  the phone stuck at setup until the manufacturer unlocks it.
- **Protections** (all on): watchdog; restart on pinning; accessibility allow-list;
  device-admin tripwire; tamper lockdown.
- **Rules** (all on, each can be switched off):

| Rule | Lifted while |
|---|---|
| No USB debugging or Developer options | never |
| No safe mode (it would switch off accessibility apps) | never |
| No factory reset from Settings | never |
| No new users or guests | never |
| No work profiles or Secure Folder | never |
| No app clones (Android 14+) | never |
| No Private space (Android 15+) | never |
| No installing or updating apps, Play Store included | app installs unlocked |
| No sideloading APKs | app installs unlocked |
| No uninstalling apps | app installs unlocked |
| No force stop, disable or clear data | app installs unlocked |
| No changing date, time or time zone | Settings unlocked |
| No changing default apps (Android 14+) | Settings unlocked |

- **Change password**, **Remove device owner**.

Settings Gate also stops itself from being force-stopped, having its data cleared, or being uninstalled.

## What Settings Gate can watch

For each protected app, Admin options offers only what the app declares or asks for. If one goes off
while Settings is locked, the lockdown starts (after 8 seconds).

| Item | Offered when | Also |
|---|---|---|
| Accessibility service | the app has one | switched straight back on |
| Running (2.9, unticked by default): the service is connected to Android, not stopped or disabled | the app has an accessibility service | reconnected at 30 s and 100 s; the lockdown starts at 3 minutes, not 8 seconds |
| Device admin | the app has one | the phone restarts first; it can't be switched back on for the app |
| Notification access | the app has a notification listener | |
| Display over other apps | the app asks for it | |
| Usage access | the app asks for it | |
| Alarms & reminders | the app asks for it | |
| Modify system settings | the app asks for it | |
| Not paused (Focus mode, app timers, Pause app) | always | Android refuses to pause a protected app |
| Battery: Unrestricted | always | the tests' Android greys the switch out |
| Pause app activity / remove permissions if unused: off | always | greyed out in the tests too |
| Each runtime permission it holds (notifications, location, …) | always | locked on: the switch is greyed out |

Uninstalling, archiving, force stop, clearing data and disabling are refused outright.

Not visible to Settings Gate, so not watched:

- The app's notification settings and categories. Only the app itself can read them.
- Samsung's *Sleeping apps* and *Deep sleeping apps* lists. They're in Device care, which is on the
  paused list, so they can't be edited while locked if Android lets Settings Gate pause it. If deep
  sleep stops a blocker's accessibility service, *Running* catches the effect; whether Samsung does
  that is untested.
- Whether a foreground service is running is logged in *Blocker status* (with usage access) but
  never starts a lockdown.
- Per-app mobile-data and background-data limits.

## How the password is stored

- Never stored. Only a random 16-byte salt and a PBKDF2-HMAC-SHA256 hash are kept. The iteration count
  is calibrated so one check takes about 0.8 s on the phone (minimum 200,000).
- Kept in the app's private storage, excluded from cloud backup and device-to-device transfer. Reading it
  needs root, and with USB debugging blocked there's no adb route either.
- The password screens block screenshots and screen recording, and tell the keyboard not to learn
  what's typed.
- After 5 wrong attempts in a row there's a 1-minute lockout; each further wrong attempt doubles it
  (2, 4, 8 … minutes, capped at 60).
- If the password is lost, the only way back into Settings is a factory reset from recovery mode.

## Limits

- **Recovery-mode factory reset** (power + volume keys at boot) can't be blocked by any app. It wipes
  the phone, which removes Settings Gate. With reset protection on, the wiped phone can only be set up
  again with a named account. That part is untested: the emulators have no reset-protection storage.
- **Pausing apps.** In the tests Android refused to pause any app while app installs were locked (the
  app rules forbid it), and never paused a protected app at all ("protected package"). Protecting an app
  that was already paused unpaused it. So *not paused* is a backstop. Digital Wellbeing's Focus mode and
  app timers likely pause nothing while app installs are locked; daily limits replace them.
- **Archiving** (Android 15+, removes an app's code but keeps its data) was refused for the protected
  blocker because *Pause app activity if unused* is off, which is already expected.
- **Daily limits count screen time only.** Time counts while an app has a window on screen and the
  phone is unlocked, sampled by the watchdog every 3 seconds (split screen, pop-up view and
  picture-in-picture count). Audio playing with the screen off doesn't count. The home screen app,
  the phone app, protected apps and apps on the paused list can't be limited. Moving the clock or
  time zone back doesn't start a new day early. An app Android won't pause is closed by the watchdog
  instead.
- **Settings Gate doesn't keep Settings closed** (2.8). Something switched off in Settings stays off
  until someone puts it back; Settings Gate answers with the lockdown, it doesn't undo the change
  (accessibility services are the exception).
- **Other apps' device admin can't be locked on** (Android removed that in 7.0). Settings Gate blocks
  uninstalling, force-stopping and clearing protected apps itself, and restarts the phone if a
  protected admin goes off while locked. It can't switch a blocker's admin back on.
- **Pinning can't be forbidden outright**; Android gives device owners no switch for it. It's turned off
  at setup and answered with a restart.
- **Special access** (display over other apps, usage access, notification access) is held in app-ops,
  which a device owner can't lock on, so switching it off starts the lockdown instead.
- **During a Settings unlock nothing is punished.** Protected apps' accessibility services are still
  switched back on, and the always-on rules still apply.
- **Not tested on a physical Galaxy phone.** The tests ran on Google's Android 15, 16 and 17 emulators.

## Updating the app

Updates must be signed with the same key (`settingsgate-release.jks` in the signing-key zip). Unlock
Settings and app installs, open the new APK, install it over the old one, then *Lock now*.

Anyone with the signing key could build a version without the password check. **Give the key to the
password holder, or delete it** if you never plan to update.

## Removing it

Admin options › **Remove device owner**. That unlocks everything, clears the rules, switches the
watchdog off and gives up device ownership. Then uninstall Settings Gate like any other app.

## Building from source

Open the folder in Android Studio, or run `./gradlew assembleRelease` with a `keystore.properties` next
to `settings.gradle`:

```
storeFile=settingsgate-release.jks
storePassword=...
keyAlias=settingsgate
keyPassword=...
```

Package: `app.settingsgate` (v2.9) · min Android 10 (API 29) · target API 35 · no third-party libraries.

## Tests

GitHub Actions (`.github/workflows/settings-gate.yml`, on `main` and the `settings-gate` branch) builds the
release APK with a throwaway CI signing key, runs the unit tests (PBKDF2 against RFC 7914 vectors), then
runs `ci/e2e.sh` on Android 15, 16 and 17 emulators. `testapp/` builds two stand-ins: a "blocker" with an
accessibility service and a device admin, and a "sideload" APK. The tests drive the screen the way a
user would.

Results for 2.9 (December 8, 2026), from the last full runs on Android 15, 16 and 17. Each run did
the main suite twice per version, plus the extended, upgrade and adb cut-off tests.

**Main suite (85 checks):**

- Android 15 and 16 passed every check.
- Android 17 passed every check except the stock Wi-Fi tile, which disconnects instead of switching Wi-Fi off. In one run the emulator's adb connection dropped during the pinning restart, which failed two checks.
- What they cover:
  - Settings opens and stays open while locked; switching display over other apps off with Settings' own switch started the lockdown.
  - Notification access, alarms and modify system settings switched off each started the lockdown.
  - A Settings unlock allowed changes; relocking with one still off started the lockdown; a restart ended the unlock.
  - Pinning Settings restarted the phone.
  - Both install rules switched off in Admin options allowed an APK to install with everything else locked.

**Upgrade from 2.5 to 2.9, in place on a set-up phone:** all 30 checks on 15, 16 and 17.

**adb cut-off on 17:** setting the password cut adb off.

**Extended tests (15, 16 and 17):**

| Area | Result |
|---|---|
| Tampering on the blocker's Settings pages, at a person's pace | Usage access switched off: lockdown. Battery and "Manage app if unused": nothing to switch, Android greys both out for a protected app. Display over other apps, accessibility and device admin: the learned taps didn't work from adb (the main suite covers those). |
| Running (ticked by hand) | Ticked and saved in Admin options. Stopping the blocker's service made Android switch it off in Settings itself, so the ordinary lockdown started within seconds; Blocker status showed it, and the restore session ended it. |
| Blocker switched on but not running | Found by the tests, not staged: after the accessibility tamper tests, Android's own accessibility dump listed the blocker's service as switched on but not bound (not binding, not crashed). This is what *Running* is for. Reconnecting it fixed it in one run and not in another, which is why Running isn't ticked by default. |
| Foreground-service log | The blocker's foreground service starting and stopping showed in Blocker status; no lockdown. |
| Diagnostics | The report (155–190 KB) had every section; the notification's *Capture screen* recorded the Accessibility page's views; the password wasn't in it. The usage events in it include Android's standby-bucket changes for each protected app, which may show Samsung's sleeping on the F24. |
| Restore session buttons | Each opened its page inside the pinned session; once everything was back on, the lockdown ended and the phone restarted. |
| Daily limits | A 0-minute limit set without the password paused the app at once; raising or removing it needed the password; a 1-minute limit paused the app 61–62 s after it opened. |
| Pausing a protected app | Android refused ("protected package") even with app installs unlocked. |
| Idle CPU | 0.08–0.18% with the screen on (50–110 ms per minute), 45–80 ms per minute with it off |

**Fixed along the way:**

- A false lockdown right after a restart on Android 17. Android writes the accessibility master value as 0 while services bind, and that had counted as both services switched off.
- The accessibility allow-list was set on every check, making Android re-check every accessibility service over and over; it's now set only when it changes.
- Diagnostics first read the whole log on the watchdog's own thread right after a restart, which held up the device-admin tripwire in 3 of 6 runs; they now run on their own thread, starting 5 minutes after the app does.

Not covered: Samsung's One UI (the tests use Google's Android), Samsung's sleeping-app lists, the
recents screen's own Pin button (the script makes the same two system calls), and reset protection on
a real phone.

Results are force-pushed to the `settings-gate-ci-results` branch.
