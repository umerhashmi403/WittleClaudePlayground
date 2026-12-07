# Recents Menu Guard

Install the debug APK and enable **Recents Menu Guard** in **Settings → Accessibility → Installed apps**. It asks Android to dismiss the English app-icon menu in Recents with screen pinning on or off. It recognizes the stock launcher’s task-menu container, or combinations of English One UI actions such as **Open in split screen view**, **Open in pop-up view**, and **Keep open**. It targets One UI Home, System UI, and two stock Android launchers. The APK contains no boot receiver or shell commands. Android manages the enabled service.

On your Galaxy, open Recents and tap the icon above the Settings card. If the menu disappears, open Recents Menu Guard and check whether the Back request count increased. Repeat after reboot and first unlock. With AppLock and StayFocused active, an unchanged count can also mean another blocker acted first. An accepted Back request records Android accepting the request. Verify the visible result separately.

## Active apps panel (1.2)

When the **Active apps** panel opens (the list of running apps with **Stop** buttons, reached from the quick panel or the Recents shortcut), the guard presses **Done**. If it cannot find Done, it requests Back. If the same panel is still open shortly after a request, the next attempt uses Back. On stock Android 13+ it recognizes the dialog by System UI's Stop-button view id; the stock Android 14 dialog has no Done button, so Back closes it there; on One UI it needs the English title **Active apps** (a count such as "2 active apps" is accepted) together with a visible **Done** label. It checks the active window on System UI and launcher events, and every window on window changes and on the 750 ms poll, because the panel can open over the shade without becoming the active window. Window-change events carry no package name, so 1.2 drops the service's package filter; events from other apps are discarded on arrival without being read. The status screen shows the dismissal count, time, method (Done click or Back), and the time from the latest window change to the guard's request.

Handset check: open Recents Menu Guard and note **Active apps dismissals**. Open the Active apps panel from the quick panel and pause; then from the Recents shortcut. Record whether it closed, whether the count rose, and the method shown. If the count does not rise, the One UI labels differ from the ones above: a screenshot of the panel is enough to adjust them.

## Timing and limits

Detection depends on the menu appearing in the accessibility tree in time. A tap can beat dismissal. For an already pinned app, the guard samples the Android pin state approximately every 750 ms while running. On Android 11 or newer it checks available system actions for an explicit English unpin label, requests it once if available, and checks the resulting state. The status screen shows the last detection and outcome. Stock Android documents no standard unpin action. One UI availability needs a handset test. To disable pinning itself on a Galaxy, turn off **Allow apps to be pinned** under **Security and privacy → More security settings**.

Build with JDK 17, Gradle 8.9, and Android SDK 35 using `gradle :anti-pin:assembleDebug`. The GitHub Actions job publishes the APK, then checks the real stock API 34 launcher before and after an emulator reboot. Stock Android results do not establish Samsung launcher behavior.

## Window reads (1.7)

Reading a window waits on the app that owns it, up to about 5 s if that app is busy or frozen. In 1.6 diagnostics on emulators, a frozen foreground app held the guard's main thread for 4-5 s, during which it could not block Recents or anything else. From 1.7 the main thread reads only launcher and System UI windows. Which app owns a window comes from accessibility events, which name both; a window no event has named yet is read once on a separate thread to learn its owner.
