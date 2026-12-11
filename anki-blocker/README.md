# Study First

Study First is a small Android companion for the standard AnkiDroid package (`com.ichi2.anki`). It uses AnkiDroid's own review schedule, then unlocks the apps you selected and the regular AnkiDroid interface. It does not create a separate flashcard collection.

## First use

1. Install [AnkiDroid](https://play.google.com/store/apps/details?id=com.ichi2.anki) and complete its first launch. Sync or create a deck. Try a small text deck first. Grading here changes your real AnkiDroid history.
2. Install Study First on Android 8.0 or newer. Allow the requested AnkiDroid database permission. Choose all decks or a single listed deck, then select the apps to pause.
3. Use **Open Accessibility** to enable **Study First** in Android's Accessibility settings. Review the system disclosure. Some devices restrict services installed from APK files. If you cannot enable the service, the daily plan cannot start.
4. Return and press **Start daily plan**, then **Begin**. The first check happens immediately. No cards due means the day is complete.
5. Use **Show answer**, then grade each answer. The reviewer has no add, edit, delete, suspend, bury or deck-management commands. **Again** can leave learning cards pending. When the queue clears, open AnkiDroid for editing or sync. Use **Edit daily plan** to change apps or decks, or turn off the plan.

## Daily rule

- Study First resets at **4 AM local time**. Keep the AnkiDroid day boundary aligned. The receipt applies to a single local study date, including across app restarts. A new date locks access until the next successful check.
- Practice covers the new, learning and review counts AnkiDroid reports under the current deck limits. With all decks selected, only top-level decks contribute to totals so child cards are counted once. Study First may change which deck is selected in AnkiDroid.
- It unlocks when the selected queue has zero due cards. A later sync or new card does not cancel that day's completion. Future learning steps outside the reported due count are not an extra requirement. If counts remain positive while nothing is ready, it rechecks after one minute on the waiting screen.
- Missing decks, inaccessible collections and failed provider calls do not create completion receipts. Grades are checked against the card ID and repetition count. Plan changes recheck the lock at save time, even if an old dialog stays open.

## Scope and recovery

This is an opt-in self-control tool. Android Accessibility redirects selected app windows and the regular AnkiDroid UI to Study First. It cannot enforce database permissions against other clients, another device, or AnkiWeb. Settings, the launcher, the default dialer and Study First are excluded from the picker. A brief view of a blocked app is possible before Android sends a window event. Split-screen, pop-up, pinned, and vendor-specific windows need physical-device testing. Changes to system time, clearing data, removing permission or uninstalling can defeat this type of block.

To recover from an unavailable collection, turn off **Study First** under Android Accessibility, repair AnkiDroid, then re-enable the service. For a permanently missing deck, clearing Study First's own storage resets the plan. Do not clear AnkiDroid's data.

Text, basic Android HTML formatting and AnkiDroid-rendered cloze text are supported. The reviewer does not run JavaScript or typeset MathJax and cannot play media or display collection images. It shows placeholders for images and sound. Use text-based decks. Do not grade a card you cannot interpret.

The app has no Internet permission, network service or analytics. Accessibility checks package names from events and window roots. It does not traverse the contents of other applications. Card text is read through the [AnkiDroid provider](https://github.com/ankidroid/Anki-Android/blob/v2.25.3/AnkiDroid/src/main/java/com/ichi2/anki/provider/CardContentProvider.kt). Production provider writes are limited to selecting a deck and submitting a grade. The separate device test inserts disposable fixture cards only on an emulator.

## Build and verify

The directory is its own Gradle project. Run these commands at the repository root using JDK 17, Gradle 8.9, and Android SDK platform 35.

```sh
bash anki-blocker/test/policy.sh
gradle -p anki-blocker :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
```

The first command runs 52 policy checks and 27 checks with a simulated content provider and preference store. These test doubles live outside the Android source sets. The second builds the app and its separate instrumentation APK. The app output is `anki-blocker/app/build/outputs/apk/debug/app-debug.apk`. A locally signed APK and an Actions debug build use different keys, so Android may require uninstalling the first before installing the other. This resets the Study First plan.

### Android instrumentation

The workflow `.github/workflows/anki-blocker.yml` is scoped to this app. It verifies the hash and signing certificate of AnkiDroid 2.25.3 for x86_64, then runs the device test on an Android 14 (API 34) Google APIs emulator. A fresh disposable emulator is required. Never point this test at a personal collection. The test creates sample notes, enables the service in the emulator, exercises the app picker, opens a sample timer and AnkiDroid while locked, confirms unselected Settings remains usable, grades through the reviewer, and checks access again. It simulates yesterday's receipt for the second session. The calendar boundary itself is tested separately with explicit times.

On Linux with the matching SDK, ADB and a fresh x86_64 API 34 emulator already running, use the following after the Gradle build.

```sh
bash anki-blocker/test/ankidroid.sh
bash anki-blocker/test/device.sh
```

Check for `INSTRUMENTATION_CODE: -1` and the assertions in the log. The scripts save screenshots and logs under `anki-blocker/reports/`. A successful compile or a passing host test does not establish that these device checks passed.
