# Study First 1.1.1

Study First (`dev.studyfirst`) works alongside the standard [AnkiDroid](https://play.google.com/store/apps/details?id=com.ichi2.anki) app (`com.ichi2.anki`). Review in Study First to earn access to selected Android apps. Set a separate rule for opening AnkiDroid to add, edit, import, suspend or delete cards.

## Set up

1. With SettingsGate's settings and install controls unlocked, install AnkiDroid first. Finish its welcome screens and sync or create a small text deck. Grades submitted through Study First change the real collection, so start with a test deck.
2. Install Study First on Android 8 or later. Allow its AnkiDroid database permission. Pick all decks or an individual deck, then choose the apps to pause. The picker omits Study First, AnkiDroid, SettingsGate, Settings, recognizable phone apps and launchers.
3. Open **Score & editing**. Choose the minimum percentage, grading mode and one or more editing rules. Press **Save rules**.
4. Enable **Study First** in Accessibility. This is the required enforcement permission. If Android restricts a trusted sideload, check whether its App info menu offers **Allow restricted settings**. The setup page also offers battery exemption and optional device admin. Those choices are explained below.
5. Tap **Start daily plan**, then **Begin**. Check one paused app, an unselected app and AnkiDroid. Complete the queue and check again before making the permissions mandatory in SettingsGate.

## What counts

| Control | Behavior |
|---|---|
| Daily goal | Clear AnkiDroid's reported new, learning and review queue for the selected decks and reach the minimum score. The default is 80%. Use 0% for completion only. |
| Score | Each distinct card contributes once. Good and Easy count as correct. Hard and Again count as misses. Repeated scheduled attempts do not pad the score. Four correct out of five passes 80%. Two out of three falls short of 67%. |
| Typed answers | Enter the complete short text from the card back before seeing it. Case, whitespace and canonical Unicode differences are ignored. A match submits Good, a miss submits Again. This is literal comparison, so spelling, punctuation and any extra back text matter. |
| Corrections | Below target after clearing the queue, retry missed cards. A correct retry converts a miss to a success without adding a new card or writing another grade to AnkiDroid. |
| Study day | Resets at 4 AM local time. Keep the AnkiDroid day boundary aligned. Completion persists through restarts and later syncs for that study day. An initially empty queue counts as complete. A pending learning count keeps the block on and the waiting screen rechecks every minute. |
| Plan changes | Changing or turning off an active plan requires meeting the goal, having editing access, and verifying the password if one was set. Rules are rechecked on save. |

Use the default self-graded mode for open-ended answers. It trusts the grade you tap. Use typed mode on plain short-answer decks for stronger verification. There is no free-form answer evaluator. Collection images, audio, JavaScript and MathJax are unsupported.

## Editing rules

Select any combination of rows. **One matching row grants access. Every condition within that row must hold.** A more permissive row that makes another redundant is rejected to avoid accidental overrides.

| Desired access to AnkiDroid | Rows to check |
|---|---|
| Only after practice and score | Daily goal |
| Only during selected hours | Schedule |
| Password only | Password |
| Practice or password | Daily goal, Password |
| Practice during scheduled hours, or password at any time | Daily goal + schedule, Password |
| Always require the password, plus practice or scheduled hours | Daily goal + password, Schedule + password |
| All conditions together | All three |

The start is inclusive and the end exclusive. An overnight window belongs to its starting weekday. A Friday window of 22:00–02:00 includes early Saturday. Password sessions last five minutes at most, ending on screen off, service shutdown, app process loss, day change or **End password session**. The app stores a random salt and a PBKDF2-HMAC-SHA256 verifier with 600,000 iterations. Failed attempts have an increasing cooldown. Use a separate password from SettingsGate and keep a recovery copy.

**AnkiDroid access opens its entire interface.** An editor window or password never directly grants access to other apps. Outside reviews and edits can change what AnkiDroid reports as due. Study First cannot score those external answers. Review here before editing. Disappearing previously seen work with no verified grade prevents automatic completion. Database errors or a missing deck also keep the plan locked.

## SettingsGate integration

Study First does not need a second device owner, special ADB grants or a background overlay. It has no Internet permission. The Accessibility service reads package names from window events and window roots, then redirects blocked windows to the reviewer. It does not read other apps' screen text. The only production writes through the [AnkiDroid provider](https://github.com/ankidroid/Anki-Android/blob/v2.25.3/AnkiDroid/src/main/java/com/ichi2/anki/provider/CardContentProvider.kt) are deck selection and answer grading. It stores the plan, score and card identifiers privately.

In [SettingsGate 2.9.3](../settings-gate/README.md), use **Admin options → Protected apps** and add `dev.studyfirst`. Verify the entries under **Expected to stay on** before relocking. The following are configuration recommendations, not actions automatically taken by Study First.

- Protect the Study First Accessibility service (`dev.studyfirst/.StudyGuard`). Verify it is connected under **Blocker status**. Consider **Running** after confirming stable operation on the actual phone.
- Verify the AnkiDroid database permission (`com.ichi2.anki.permission.READ_WRITE_DATABASE`) is granted. Check that SettingsGate lists it before relying on monitoring for this custom permission. Keep the app unpaused, with permissions retained when unused.
- Use **Battery settings** if needed and verify the exemption in Blocker status. With SettingsGate already managing the package, use its exemption flow if Android greys out the battery screen.
- The optional **Request device admin** button uses Android's normal prompt with an empty policy list. It adds an uninstall step without requesting wipe, password or lock powers. SettingsGate already protects against uninstall, force stop and clearing data. Only mark admin as expected after confirming you want its tripwire.
- Keep SettingsGate's date and time controls active if needed. Consider protecting AnkiDroid itself against removal or data clearing. Study First does not alter SettingsGate or its configuration.

**Recovery.** Use an authorized SettingsGate unlock before disabling protected permissions. Removing an expected permission while SettingsGate is locked can cause its device-wide lockdown or restart. Use SettingsGate's documented recovery flow if that happens. If an Anki deck was deleted, restore it from sync or backup. Clearing Study First storage resets the plan and password when permitted. Do not clear AnkiDroid storage.

This is an Accessibility-based self-control tool. An app may appear briefly before Android delivers its window event. Floating, split-screen and pinned windows, manufacturer battery policies, other devices and AnkiWeb remain limitations. Test on the intended Samsung device before relying on protection.

## Build and test

### Locked Launcher

[Locked Launcher](../no-uninstall-launcher) can remain the default Home app. Enable its uninstall blocker and the Study First Accessibility service together. Its initial touch lock can last a minute after startup. After the countdown, use the Study First icon for reviews. Paused icons stay visible and redirect to the review screen when tapped. Version 1.1.1 checks foreground windows before redirecting so late AnkiDroid events do not reopen the reviewer when returning Home.

The **Study First · AnkiDroid** workflow offers a **Test with Locked Launcher as Home** option. This also runs on the `anki-blocker` branch. It uses a checksum-verified launcher workflow APK if the full launcher source tree matches, or builds it from source. It installs Locked Launcher as Home on the disposable Android 15 emulator, and taps icons before and after review. It also reboots with a pending card, waits for the startup lock to expire and tests access without instrumentation. For the same test on a local emulator, build `gradle -p no-uninstall-launcher :app:assembleDebug` as well and set `STUDY_LOCKED_LAUNCHER=true` for the emulator script. This run does not provision SettingsGate.

### Development

Use JDK 17, Gradle 8.9 and Android SDK platform 35. The project is isolated under this directory. From the repository root run

```sh
bash anki-blocker/test/policy.sh
gradle -p anki-blocker :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
```

The host checks cover time boundaries, scores, combinations, provider failures, stale cards, correction behavior and password separation. The fakes are excluded from the Android builds. The debug APK is under `anki-blocker/app/build/outputs/apk/debug/`. Debug artifacts and separately signed installs may have different keys. Keep your own signing key outside the repository for upgrades.

[The workflow](../.github/workflows/anki-blocker.yml) verifies the release digest and signing certificate of AnkiDroid 2.25.3 and runs the device suite on an Android 15 Google APIs x86_64 emulator. It uses disposable notes and a separate sample timer application in the instrumentation package. A simulated prior-day receipt tests rollover. The score recovery case injects a missed outcome against a real card to avoid waiting for scheduled learning steps. The test does not provision SettingsGate, change a physical device or read a personal collection. Screenshots, assertions and logs are workflow artifacts.

For local instrumentation use only a fresh disposable emulator, with no other devices connected. The scripts install test applications, change Accessibility settings and add fixture notes. Run the two build commands above first, then on Linux use

```sh
bash anki-blocker/test/ankidroid.sh
bash anki-blocker/test/emulator.sh 35
```
