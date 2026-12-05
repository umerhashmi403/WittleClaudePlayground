# Idle Kick: code audit (v1.1 → v1.2), 2026-12-04

Scope: every Java, XML and Gradle file in `app/`, reviewed line by line. The review covered
correctness, bypasses, Android-version pitfalls, data loss and security.

**Severity:**
- **High:** a way around the rules, or harm to the phone.
- **Medium:** wrong behaviour in a realistic case.
- **Low:** edge case.

## Fixed in v1.2

| # | Sev | Finding | Fix | Covered by |
|---|---|---|---|---|
| 1 | High | **Tasker API open to every app.** `ADD_RULE` was exported with no check. Any installed app could stack unremovable rules (7 days each, no limit on count) on any app. Uninstall is blocked, so they couldn't be undone. | ADD_RULE now needs a per-install secret key, shown on the main screen. The key comparison is constant-time. | `RuleReceiverTest` (6 tests), e2e *Tasker API safety* |
| 2 | High | **Home screen, phone and emergency apps were lockable.** Locking the launcher would loop the HOME kick. Locking the dialer or in-call screen would kick a call screen to home. The picker offered the dialer. | Never-lockable list: Idle Kick, systemui, phone/telecom/dialer/in-call, emergency, plus every app that answers the HOME intent. Applied in the picker and the Tasker API. | `RuleReceiverTest.neverLocksPhoneHomeOrItself`, `UiAndWiringTest.pickerOffersOnlyLockableApps`, e2e |
| 3 | Medium | **Clock-tamper bypass across a reboot.** Turn off network time, set the clock back, let a save record it, turn network time back on, then reboot before the clock resyncs. The next boot credited the whole gap (days) as off-time and ended the rules. Needs Settings or ADB access, so it was mitigated by your lock, but it was still a hole. | Off-time is credited only if network time was on before **and** after the reboot **and** the clock didn't jump (>2 min) during the previous boot. Otherwise nothing is credited, so rules only ever run longer. | `RulesTest` (6 reboot/clock tests). A mutation check confirmed these tests fail on the old code. e2e *Clock change* |
| 4 | Medium | **New or extended rules were saved asynchronously.** A kill in the next few milliseconds could lose a rule that was just started. | User edits now save synchronously (`commit`); the periodic countdown still saves asynchronously. | `RulesTest.justAddedRuleSurvivesAnImmediateKill` |
| 5 | Medium | **False "shade is covering" detection.** An app window whose package couldn't be read was skipped. A big focused system window *under* it then looked like it was on top, so real touches were ignored and you'd be kicked while using the app. | Track "passed the top app window" separately from "identified its package". | `KickServiceTest.bigSystemWindowBelowAnUnreadableAppWindowIsNotCovering`. A mutation check confirmed it fails on the old code |
| 6 | Low | Duration fields could overflow: a huge number wrapped around in `amount × unit`. | The number is bounds-checked before multiplying. | `UiAndWiringTest` (2 tests) |
| 7 | Low | The idle logic used `0` to mean "no shared-screen timer yet". That's only wrong if the clock reads exactly 0, which never happens on a phone, but the tests caught it. | Uses a proper sentinel. | `IdleLogicTest` (3 tests) |
| 9 | High | **Locked app wasn't enforced while the shade was pulled down.** Found by the first emulator run. With the shade fully down, Android removes the app behind it from the accessibility window list, so the enforcer saw no app in front. You could open Renshuu, pull the shade down and idle forever. The shade *detection* itself worked. | While the shade covers the screen, the last app seen in front still counts as in front (it stays resumed underneath). | `KickServiceTest.lockedAppHiddenFromWindowListByTheShadeStillCountsAsInFront` (reproduces the emulator's window list), e2e *Behind the notification shade* |
| 8 | Doc | **Wrong claim about the backup enforcer.** The backup's touch watcher is an app overlay, which Android layers *below* the keyboard, status bar, shade and nav bar. It never hears about touches on those. So in backup mode, **typing on the keyboard doesn't count as a touch**, and neither do shade taps. I had written that shade taps count. | Corrected in the README and code comments. A behaviour limit, not fixable without accessibility. | — |

Also added: logging (kicks, mode changes, rule changes; every touch in debug builds only), test
hooks, and the release key moved out of git.

## Known limits (accepted or can't be fixed)

- **Safe mode** stops every third-party enforcer, StayFocused included.
- **External displays / Samsung DeX:** only the phone's own screen is watched.
- **App pinning** blocks the HOME kick. Pinning has to be turned on in Settings, which is locked.
- **Samsung pop-up view:** HOME doesn't close a floating window, so the kick repeats every ~3 s
  until you close it.
- **Re-opening the app** restarts its idle window. That costs the same effort as one tap.
- **Bluetooth keyboard or physical keys** don't count as touches.
- **Backup enforcer** doesn't check split screen and doesn't count keyboard typing (see #8).
- **Shade detection is a heuristic:** a big, focused system window above the app. It's tested
  on the AOSP emulator (CI) but **not yet on Samsung One UI**. The self-test on the main
  screen shows if it misfires.
- The heartbeat broadcast is readable by other apps (rule count and mode only). The WAKE
  activity can be started by any app (it only starts the service). Both are harmless.

## Verified only on a real device or emulator (not by unit tests)

These depend on Android internals that Robolectric fakes. The emulator suite (CI) covers the
first five:

1. The 1-pixel accessibility overlay actually receives `ACTION_OUTSIDE` for touches.
2. Real finger taps have a positive device id; `input tap` and accessibility gestures don't.
3. The pulled-down shade shows up as a big focused `TYPE_SYSTEM` window.
4. The backup enforcer may open the home screen from the background (overlay permission).
5. Rules and enforcement survive a reboot.
6. Sideload "restricted settings" flow, device admin, and One UI specifics (your phone only).

## Test inventory

**Local** (`./gradlew :app:testDebugUnitTest`): **92 tests, all passing.** Robolectric 4.18.1, API 34.

| Suite | Tests | What |
|---|---|---|
| IdleLogicTest | 13 | Idle clock, warning, kick timing, shared screen, held finger, reset |
| RulesTest | 24 | Countdown, expiry, restarts, reboot credit/no credit, clock-tamper attack, stricter-only edits, no remove API, parsing |
| RuleReceiverTest | 11 | Key required, caps, unknown/never-lockable packages, bad input |
| KickServiceTest | 18 | Window classification (front/shade/PiP/split/tiny/system dialogs), real vs injected touches, screen off/lock, expiry, warning pill, overlay flags |
| GuardServiceTest | 11 | Status modes, heartbeat, notification, backup kick, touches, paused app, overlay alpha, sticky restart |
| UiAndWiringTest | 14 | Main screen, +Time/Shorter-idle dialogs (incl. refusal and overflow), picker (lockable only, create, add-apps), no remove/cancel controls, wake/boot/job, device admin, manifest |
| SmokeTest | 1 | Robolectric sanity |

**Emulator** (`ci/e2e.sh`, runs in GitHub Actions on API 34 and 35): 13 scenarios, ~30 checks.

- touch classification
- idle kick
- real taps keep it open
- fake taps ignored
- behind the shade
- shade taps ignored
- other app's PiP
- backup enforcer
- nothing enforcing
- Tasker API safety
- rule expiry
- clock change
- reboot
