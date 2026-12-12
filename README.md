# AndroidPlayground

Android self-control tools, one project per folder. Each has its own README, build, and GitHub
Actions workflow that runs emulator tests when that folder changes (on `main` or on the project's
own branch). The project branches are kept as they were; `main` now holds all of them.

| Folder | Project | What it does | Workflow | CI results branch |
|---|---|---|---|---|
| [`anki-blocker/`](anki-blocker/) | Study First | Reviews AnkiDroid cards, unlocks chosen apps at a daily score, and controls deck editing by practice, schedule, password or combinations | `anki-blocker.yml` | (workflow artifacts) |
| [`settings-gate/`](settings-gate/) | Settings Gate | Device-owner app: password lock on Settings (accessibility guard on Android 15+), restart on pinning, protected blocker apps, installs and uninstalls behind the password, tamper lockdown with a no-password restore session | `settings-gate.yml` | `settings-gate-ci-results` |
| [`recents-menu-guard/`](recents-menu-guard/) | Recents Menu Guard | Accessibility service that dismisses the app-icon menu in Recents (the route to screen pinning) | `recents-menu-guard.yml` | `rmg-ci-results` |
| [`idle-kick/`](idle-kick/) | Idle Kick | Sends you home when a locked app sits in front with no real touch for the idle limit | `idle-kick.yml` | (workflow artifacts) |
| [`no-uninstall-launcher/`](no-uninstall-launcher/) | Locked Launcher | Minimal home screen with no way to uninstall apps from it | `locked-launcher.yml` | (workflow artifacts) |
| [`popup-closer/`](popup-closer/) | Pop-up Closer | Closes any app opened in a pop-up or floating window | `popup-closer.yml` | `ci-results` |

Note: Many of the aforementioned apps may be folded into settings-gate in the future. 

Signing keys are never committed. Release APKs are signed locally with keys kept outside this
repository.
