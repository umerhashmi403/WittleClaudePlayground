# Settings Gate 2.6

A device-owner app for Android 10–17 (built for a Samsung Galaxy F24). It replaces Family Link's
install approvals and adds a password lock on Settings:

- **Settings guard.** An accessibility service closes Settings, Settings search, Samsung's Device
  care and Modes and Routines, and Digital Wellbeing (2.6) the moment they open while locked. It looks
  again a few seconds later in case a slow-starting screen survived. It starts during early boot, before
  the phone is unlocked. Android 15 and later refuse to let a
  device owner suspend Settings, so on those versions the guard is the lock. On Android 10–14
  Settings is also suspended.
- **Accessibility watchdog.** The guard and your blocker apps' accessibility services are switched
  straight back on if anyone turns them off.
- **Restart on pinning.** If anything is pinned while Settings is locked, if Settings shows up while
  something is pinned, or if something is still pinned when an unlock ends, the phone restarts.
  Pinning Settings is the usual way to beat accessibility-based blockers. Pinning is also switched
  off at setup.
- **Device-admin tripwire (2.1).** Android lets no app keep another app's device admin on, so if a
  protected app's admin is switched off while Settings is locked, Settings Gate notes it on its main
  screen and restarts the phone. Changes made during a Settings unlock are accepted.
- **Protected apps.** Your blockers can't be uninstalled, force-stopped, have data cleared or have
  their permissions revoked.
- **Expected permissions (2.5).** For each protected app you tick what must stay on: accessibility
  service, device admin, notification access, display over other apps, usage access, alarms &
  reminders, modify system settings, *not paused* (2.6: Focus mode, app timers, Pause app),
  *Battery: Unrestricted*, *Pause app activity / remove permissions if unused: off*, and runtime
  permissions (which Settings Gate grants and locks on itself).
- **Tamper lockdown (2.2).** If anything expected stays off for 8 seconds while Settings is locked
  (2.6: an app update briefly looks like tampering), every other app is
  paused, calls and texts are blocked (emergency calls still work), and a call in progress is ended,
  until it's back on. It survives restarts.
- **Restore session (2.3).** During a lockdown, *Restore permissions* opens a session pinned by the
  device owner where only Settings, the protected apps and Digital Wellbeing can be used. The moment everything expected
  is back on, the lockdown ends and the phone restarts. No password needed; no time limit. Only they (and Android's own services) may switch on accessibility
  services while Settings is locked.
- **Reset protection (2.6, optional).** After a recovery-mode reset, only the Google accounts you name
  can set the phone up again.
- **App installs behind the password.** No installs or updates (Play Store included), sideloading,
  uninstalls or force stops until app installs are unlocked.

The password unlocks **Settings** and **app installs and uninstalls** separately, each for 5–60
minutes. Both relock on a timer, with *Lock now*, and on every restart. Quick-panel toggles (Wi-Fi,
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
   ```

   Expected: `Success: Device owner set to package app.settingsgate`, then no output from the last two.
   Settings Gate's setup screen shows these three steps as a checklist.
5. **Sign back in** to Google, Samsung, etc., and make sure your blocker apps are installed with their
   accessibility services and device admin switched on.
6. **Set the password.** Open Settings Gate and tap *Set password*. Hand the phone to the person who will
   hold the password. Settings locks, the guard switches itself on and USB debugging turns off.
7. **Protect your blockers.** Admin options › *Protected apps*: one package name per line (the part
   after `id=` in a Play Store link), then *Save protected apps*.

Common `dpm` errors:

| Error mentions | Fix |
|---|---|
| "already some accounts on the device" | An account is still there; check `adb shell dumpsys account`. Right after a restart Android reports this until it has finished booting: wait a minute and retry. |
| "already several users" | Secure Folder, Dual Messenger, or another user still exists. |
| "already has a profile owner" | Family Link supervision or a work profile is still active. |

## Daily use

- **Settings:** open Settings Gate, enter the password, pick 5/15/30/60 minutes, tap *Unlock Settings*,
  then *Open Settings*.
- **Installing, updating or uninstalling apps:** enter the password and tap *Allow app installs and
  uninstalls*. Settings stays locked. Play Store updates wait until this is unlocked, so unlock it now
  and then.
- A notification counts down and has a *Lock now* button, which locks both.
- While locked, opening Settings (icon, shortcut, search, a quick-panel long-press or the gear, a link
  from another app) shows it for a split second, then closes it with a short message.

## Admin options (password)

- **Protected apps.** One package name per line. A newly protected app starts with everything it has
  on now expected, plus not paused, unrestricted battery and keeping permissions when unused.
- **Expected to stay on.** A tick box per item for each protected app, showing whether it's on now.
  Saving while Settings is locked with a ticked item off asks first, since that starts a lockdown.
- **Closed while Settings is locked.** Default: `com.android.settings`,
  `com.android.settings.intelligence`, `com.google.android.settings.intelligence`,
  `com.samsung.android.lool`, `com.samsung.android.app.routines`, `com.google.android.apps.wellbeing`,
  `com.samsung.android.forest`. Packages that aren't installed are ignored. Updating from 2.5 adds the
  two Digital Wellbeing packages to a saved list once.
- **Reset protection.** Google account IDs, one per line; empty switches it off. To find an ID, the
  password holder opens Google's [People API `people.get` page](https://developers.google.com/people/api/rest/v1/people/get),
  uses *Try this method* with `resourceName` = `people/me` and `personFields` = `names`, signs in, and
  copies the digits after `people/` in the answer. Before switching it on, make sure **OEM unlocking**
  in Developer options is off: Google notes that reset protection does nothing while it's on. A new
  account can take up to 72 hours to count. If every named account is lost, a recovery-mode reset leaves
  the phone stuck at setup until the manufacturer unlocks it.
- **Protections** (all on): Settings guard; restart on pinning; accessibility allow-list;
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
  app rules forbid it), and refused to pause a blocker with an active device admin at all. So Digital
  Wellbeing's Focus mode and app timers likely can't pause anything while app installs are locked. The
  *not paused* check matters for blockers without a device admin, during an app-installs unlock; the
  test blocker has an admin, so that check is untested.
- **Archiving** (Android 15+, removes an app's code but keeps its data) was refused for the protected
  blocker because *Pause app activity if unused* is off, which is already expected.
- **Settings flashes before it closes.** Android draws it before the guard can act; in the tests it
  closed 0.4–2.1 s after being drawn.
- **Other apps' device admin can't be locked on** (Android removed that in 7.0). The guard closes the
  screens that switch it off, Settings Gate blocks uninstalling, force-stopping and clearing
  protected apps itself, and 2.1 restarts the phone if a protected admin goes off while locked. It
  can't switch a blocker's admin back on.
- **Pinning can't be forbidden outright**; Android gives device owners no switch for it. It's turned off
  at setup and answered with a restart.
- **Special access** (display over other apps, usage access, notification access) is held in app-ops,
  which a device owner can't reset. Those switches are only inside Settings, so the guard protects them.
- **During a Settings unlock, Settings is fully open** and the guard stands aside. Protected apps'
  accessibility services are still switched back on, and the always-on rules still apply.
- **Not tested on a physical Galaxy phone.** The tests ran on Google's Android 15, 16 and 17 emulators.
  Samsung pop-up screens are closed with Back, which is unverified.

## Updating the app

Updates must be signed with the same key (`settingsgate-release.jks` in the signing-key zip). Unlock
Settings and app installs, open the new APK, install it over the old one, then *Lock now*.

Anyone with the signing key could build a version without the password check. **Give the key to the
password holder, or delete it** if you never plan to update.

## Removing it

Admin options › **Remove device owner**. That unlocks everything, clears the rules, switches the guard
off and gives up device ownership. Then uninstall Settings Gate like any other app.

## Building from source

Open the folder in Android Studio, or run `./gradlew assembleRelease` with a `keystore.properties` next
to `settings.gradle`:

```
storeFile=settingsgate-release.jks
storePassword=...
keyAlias=settingsgate
keyPassword=...
```

Package: `app.settingsgate` (v2.6) · min Android 10 (API 29) · target API 35 · no third-party libraries.

## Tests

GitHub Actions (`.github/workflows/settings-gate.yml`, on `main` and the `settings-gate` branch) builds the
release APK with a throwaway CI signing key, runs the unit tests (PBKDF2 against RFC 7914 vectors), then
runs `ci/e2e.sh` on Android 15, 16 and 17 emulators. `testapp/` builds two stand-ins: a "blocker" with an
accessibility service and a device admin, and a "sideload" APK. The tests drive the screen the way a
user would.

Results for 2.6 (December 8, 2026): **Android 15: 91 of 91 checks passed. Android 16: 91 of 91.
Android 17: 90 of 92.** One miss is the stock Android 17 Wi-Fi tile, which disconnects instead of
switching Wi-Fi off. The other is one check after a restart. A "Pixel Launcher isn't responding" dialog
from the overloaded emulator sat over Settings, so the guard couldn't see Settings behind it. The same
check passed on 15 and 16 and in two other places on 17. The adb cut-off scenario passed on 17.

| Area | Result on 15, 16 and 17 |
|---|---|
| 16 ways into Settings while locked, fast repeated launches, quick-panel long-press | closed |
| Digital Wellbeing (on these images) | closed |
| Settings after a restart | closed 0.06–2 s after it was drawn (17: see above) |
| Pinning another app, or Settings itself racing the guard | phone restarted |
| Guard / blocker accessibility switched off, master switch off | back on; lockdown started |
| Battery optimisation back on; unused-app switch on; display over other apps revoked | lockdown started |
| Pausing any app with app installs locked | Android refused |
| Pausing the blocker with app installs unlocked | Android refused (the blocker has an active device admin), so the *not paused* check itself wasn't reached |
| Updating the protected blocker | no lockdown |
| Archiving the protected blocker, with uninstalls unlocked and locked | refused ("opted out of archiving", because *Pause app activity if unused* is off); an unprotected app archived as a control |
| Reset protection | "Not available on this phone" on all three emulators, which have no reset-protection storage |
| During a lockdown | other apps paused; incoming call rejected; call in progress ended (17; 15 and 16 couldn't place one) |
| Restore session | pinned; Home and other apps blocked; Settings usable; restart and release once restored |
| Password release after restoring | released, apps and calls back |
| Protected blocker's device admin switched off | restart, logged, lockdown until it's back on |
| Installs, sideloading, uninstalls while locked / with app installs unlocked | refused / worked |
| Wrong-password lockout, Admin options gating, timer relock, restart ends an unlock, removal | pass |

Not covered: Samsung's One UI (the tests use Google's Android), the recents screen's own Pin button
(the script makes the same two system calls it makes), and reset protection on a real phone.

Results are force-pushed to the `settings-gate-ci-results` branch.
