# Settings Gate

A device-owner app for Android (built for a Samsung Galaxy F24). It locks the Settings app behind a
password. It installs on Android 10 and later, but **Android 15 and later refuse to let Settings be
locked** (see Limits). The quick panel still works, so you can turn Wi-Fi, Bluetooth,
airplane mode and so on on and off without unlocking.

## Family Link: pick one

**Family Link and Settings Gate can't both be active on the same phone.** On Android 10 and later,
Family Link's supervision component makes itself the phone's *profile owner*. Android allows a
device owner or a profile owner on the main user, never both:

- If Family Link is active, `dpm set-device-owner` fails with "the user already has a profile owner".
- If Settings Gate is the device owner first, Family Link can't become profile owner, so signing in a
  supervised account won't complete.

To use Settings Gate, supervision has to be stopped (by the parent account, in Family Link) or the
supervised account removed first. Signing in afterwards with a normal, unsupervised Google account is fine.

## One-time setup (about 15 minutes, needs a computer)

1. **Back up the phone.** The easiest route is a factory reset, skipping account sign-in during setup.
2. **Remove every account and extra profile.** The device-owner command refuses if any account exists.
   - Settings › Accounts and backup › Manage accounts: remove Google, Samsung and any others.
   - Delete **Secure Folder** and turn off **Dual Messenger** if used (each counts as an extra user).
   - Check from the computer: `adb shell dumpsys account` should list no accounts.
3. **Turn on USB debugging.** Settings › About phone › Software information › tap *Build number* 7 times,
   then Settings › Developer options › USB debugging. Connect the phone and allow the computer.
4. **Install and make it device owner.** Install
   [Android platform-tools](https://developer.android.com/tools/releases/platform-tools) on the computer, then:

   ```
   adb install SettingsGate.apk
   adb shell dpm set-device-owner app.settingsgate/.AdminReceiver
   ```

   Expected: `Success: Device owner set to package app.settingsgate`
5. **Set the password.** Open Settings Gate on the phone and tap *Set password*. Hand the phone to the
   person who will hold the password and let them type it. Settings locks immediately and USB
   debugging switches off (that's expected).
6. **Sign back in** to Google, Samsung, etc. as normal.

Common `dpm` errors:

| Error mentions | Fix |
|---|---|
| "already some accounts on the device" | An account is still there; check `adb shell dumpsys account`. |
| "already several users" | Secure Folder, Dual Messenger, or another user still exists. |
| "already has a profile owner" | Family Link supervision or a work profile is still active. |

## Daily use

- Open **Settings Gate**, enter the password, pick 5/15/30/60 minutes, tap **Unlock Settings**, then
  **Open Settings**.
- A notification counts down and has a **Lock now** button. Settings relocks on its own when the time
  is up, and always on reboot.
- **Admin options** (password) let you: choose which apps are locked (one package name per line;
  `com.android.settings` is Settings), turn each hardening rule on or off, change the password, or
  remove the device owner.

### What still works while locked
Quick-panel toggles (Wi-Fi, Bluetooth, airplane mode, flashlight, rotation, etc.) and reconnecting to
saved Wi-Fi networks and paired Bluetooth devices.

### What needs an unlock
Anything that opens the Settings app: long-pressing a quick-panel tile, the gear icon, App info pages,
and permission screens other apps send you to. Joining a new Wi-Fi network or pairing a new Bluetooth
device will probably need one too. Tapping Settings while locked shows Android's "app not available,
managed by your admin" message instead of opening it.

## Hardening (all on by default, each can be switched off in Admin options)

| Rule | Why |
|---|---|
| Block USB debugging and Developer options | adb can change system settings directly, bypassing the Settings app |
| Block safe mode | |
| Block factory reset from Settings | |
| Block installing apps from outside the Play Store | sideloaded apps and modified app versions |
| Block adding users | |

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
  the phone, which removes Settings Gate.
- **Android 15 and later refuse to lock Settings.** Emulator tests (Android 15 and 16) show
  `Cannot suspend package "com.android.settings": has OP_SYSTEM_EXEMPT_FROM_SUSPENSION set`. That
  check, added in Android 15, protects every app that runs under the system user ID, Settings included.
  Android 10–14 have no such check, so locking should work there; the Android 14 emulator run didn't get
  far enough to confirm it. The main screen shows *"Android refused to lock: com.android.settings"*
  when this happens. Check *Settings › About phone › Software information › Android version* first.
- **Not tested on a physical Galaxy phone.** A manufacturer can also exempt apps through
  `vendor_policy_exempt_apps` (`adb shell "dumpsys device_policy | grep -A4 exempt_apps"`).
- **During an unlock window Settings is fully open.** Changes made then (for example putting Settings
  Gate in Samsung's "deep sleeping apps") could delay the relock. Rebooting, opening Settings Gate, or
  the 15-minute background check also relocks Settings.

## Updating the app

Updates must be signed with the same key (`settingsgate-release.jks` in the signing-key zip). To install
one: Admin options › turn off *Block installing apps from outside the Play Store* › open the new APK ›
turn the rule back on.

Anyone with the signing key could build a version without the password check and install it while that
rule is off, or through a Play developer account. **Give the key to the password holder, or delete it**
if you never plan to update.

## Removing it

Admin options › **Remove device owner**. That unlocks everything, clears the rules and gives up
device ownership. Then uninstall Settings Gate like any other app.

## Building from source

Open the folder in Android Studio, or run `./gradlew assembleRelease` with a `keystore.properties` next
to `settings.gradle`:

```
storeFile=settingsgate-release.jks
storePassword=...
keyAlias=settingsgate
keyPassword=...
```

Package: `app.settingsgate` (v1.1) · min Android 10 (API 29) · target API 35 · no third-party libraries.

## Tests

GitHub Actions (`.github/workflows/settings-gate.yml`, on the `settings-gate` branch only) builds the
release APK with a throwaway CI signing key, runs the unit tests (PBKDF2 against RFC 7914 vectors), then
runs `ci/e2e.sh` on Android 14, 15 and 16 emulators. The tests drive the screen the way a user would:
Settings launches and deep links, quick-panel tiles, long-press, the gear button, recents, the blocked
dialog's buttons, uninstalling, wrong passwords, Admin options, unlock / Lock now / timer / Doze / reboot
relock, and removing the device owner. A second Android 15 run checks that the default hardening cuts
off adb when the password is set. Results are force-pushed to the `settings-gate-ci-results` branch.
