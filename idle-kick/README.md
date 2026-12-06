# Idle Kick (v1.3)

While a rule is running, if a locked app is in front (including behind the pulled-down
notification shade) and the screen gets no real touch for the idle limit (default 30 s),
Idle Kick sends you to the home screen.

Rules last minutes, hours or days. They can't be cancelled or shortened, only made stricter:
**+ Time**, **+ Apps**, or **Shorter idle**.

**No ADB is needed anywhere.** Every permission is a normal toggle in Settings.

Package: `app.idlekick` · min Android 10, targets 14.

## Two enforcers

| | Accessibility enforcer (best) | Backup enforcer |
|---|---|---|
| Runs when | Turned on in Accessibility | A rule is running and accessibility is off |
| Needs | Accessibility toggle | *Usage access* + *Display over other apps* |
| Knows what's in front | Window list (top full-screen app window) | Activity resumed/paused events |
| Locked app behind the pulled-down shade | Still counts as in front | Still counts as in front |
| Touches on the shade, status bar, nav bar | Shade: don't count. Others: count | Don't count (Android doesn't report them to an app overlay) |
| Typing on the keyboard | Counts | **Doesn't count**; tap the app itself now and then |
| Split screen / pop-up / PiP next to a locked app | Kicked after 3 s | Not checked |
| Fake taps (auto-clicker, AutoInput, `adb input`) | Ignored | Ignored |
| Kick | Close shade + HOME | Open home screen |

Both enforcers share the same idle logic. The idle clock runs from the later of the last real
touch and the moment the locked app came to the front. Android only reports when a touch starts,
so holding a finger down or resting something on the screen counts once and then times out.

**Always-on service.** A foreground service with a quiet status notification runs all the
time, the same way StayFocused and Tasker stay alive. It:

- broadcasts a heartbeat,
- runs the backup enforcer when needed,
- restarts itself after a reboot, an app update, or every ~15 min if it was killed.

**Countdown.** Within a boot it uses a clock you can't change. Across a reboot it counts the
time the phone was off only if three things hold:

- automatic network time was on before the reboot,
- it's on after the reboot,
- the clock wasn't moved by hand during the previous boot.

So changing the clock can't end a rule early.

**Storage.** Rules live in app-private storage, which file manager apps can't reach. Device admin
makes Settings grey out Clear storage and Force stop.

## Setup (while Settings is unlocked; once)

1. Install `IdleKick.apk`. It installs over earlier versions and keeps your rules.
2. **Android 13+ sideload restriction:** try turning on Idle Kick in Accessibility once. It'll be
   blocked. Then go to Settings › Apps › Idle Kick › ⋮ › **Allow restricted settings**.
3. In Idle Kick's *Setup* section, make every row green:
   - Accessibility enforcer
   - Usage access
   - Display over other apps
   - Device admin
   - Battery: unrestricted
   - (optional) Status notification
4. **Self-test:** tap around the main screen; *Touches counted* should go up. Then make a
   5-minute rule on a harmless app with a 10 s idle limit, open that app, and don't touch it.
   It should close in about 10 s.
5. **Optional backup-enforcer test:** turn accessibility off. The top status line should switch
   to "Enforced by: backup enforcer". Repeat the test, then turn accessibility back on.
6. Add Idle Kick to your StayFocused/AppLocker protections, as you do for Tasker.

## Tasker watchdog (no ADB)

The heartbeat is `app.idlekick.HEARTBEAT`, sent every 30 s and on every status change. Extras:

- `rules`: the number of running rules
- `enforcer`: `accessibility`, `backup`, `none` or `no-rules`

**Profile "IK beat":** Event › System › *Intent Received*, Action `app.idlekick.HEARTBEAT`
→ Task:

- *Variable Set* `%IkBeat` = `%TIMES`
- *Variable Set* `%IkEnforcer` = `%enforcer`

(Tasker exposes intent extras as local variables. If `%enforcer` stays empty on your version,
skip that line and the fail-closed profile.)

**Profile "IK watchdog":** *Time* from 00:00 to 23:59, every 2 min → Task:

1. *Variable Set* `%ikgap` = `%TIMES - %IkBeat` (Do Maths on)
2. *If* `%ikgap > 90` or `%IkBeat` is not set:
   *Send Intent*: Action `app.idlekick.WAKE`, Package `app.idlekick`, Target **Activity**.
   (This is an invisible activity that restarts the service. *Launch App › Idle Kick* also works
   but shows the app.)
3. *End If*

**Optional fail-closed profile "IK fail-closed":** combine *App* (your locked apps) with
*Variable Value* `%IkEnforcer` ~ `none`
→ Task: *Go Home*.

## Starting rules from Tasker

*Send Intent*:

- Action `app.idlekick.ADD_RULE`
- Extra `key:<your key>`: required. It's shown (with a Copy button) on Idle Kick's main screen,
  so no other app on the phone can add rules.
- Extra `packages:<pkg1>,<pkg2>`
- Extra `duration:2h` (`45m`, `2h`, `3d`)
- Extra `idle_seconds:30`
- Package `app.idlekick`
- Target **Broadcast Receiver**

It can only add rules, and each call is capped at 7 days. The rule picker shows each app's
package name.

**Never lockable, by design:** Idle Kick itself, your home screen, and the phone, in-call and
emergency apps.

## Known gaps

- **Safe mode** stops every third-party enforcer, including StayFocused, AppLocker and Tasker.
- **Real taps every <30 s** keep the app open. That's the intended minimum.
- **Backup enforcer:** keyboard typing doesn't count as a touch, and split screen isn't
  checked. Keep the accessibility enforcer on and treat the backup as a safety net.
- **Shade detection** (accessibility enforcer) is a heuristic: a big, focused system window
  above the app. If *Touches on the pulled-down shade ignored* rises while you aren't touching
  the shade, a phone-specific overlay is tripping it.

## Testing

See `AUDIT.md` for findings and the full test inventory.

- **Local:** `./gradlew :app:testDebugUnitTest`. That's 94 JUnit/Robolectric tests, no device
  needed.
- **Emulator:** `ci/e2e.sh` runs 13 end-to-end scenarios on a booted emulator. It installs
  `apks/app-debug.apk`, `apks/testtarget.apk` and `apks/testother.apk`.
- **GitHub Actions:** `.github/workflows/idle-kick.yml` (at the repo root) runs build, unit tests
  and lint, then the emulator suite on Android 15 and 16 (API 35 and 36). It runs on every push
  that touches `idle-kick/`, or manually via *Run workflow* (you can list other API levels).
  Older versions should work (min Android 10) but aren't the target.

The signing key is **not** in git (`.gitignore`). CI signs with a throwaway debug key, so
CI-built APKs can't be installed over your phone's copy. Build release APKs for the phone
locally, with the key.

## Updating

Every update must be signed with `idlekick-release.p12` (password `idlekick`, alias
`idlekick`). With uninstall blocked, losing this key means you can never update.

Build: `gradle assembleRelease` (AGP 8.13, compileSdk 35, JDK 17+). The output is
`app/build/outputs/apk/release/app-release.apk`.
