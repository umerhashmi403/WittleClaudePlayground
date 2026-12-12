#!/usr/bin/env bash
set -euo pipefail
cd anki-blocker
mkdir -p reports
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || { echo "Use a fresh, disposable Android emulator"; exit 1; }
record() {
    for s in setup question answer complete; do adb pull "/sdcard/studyfirst-$s.png" "reports/$s.png" || true; done
    if [[ ${STUDY_LOCKED_LAUNCHER:-false} == true ]]; then
        for s in launcher launcher-redirect; do adb pull "/sdcard/studyfirst-$s.png" "reports/$s.png" || true; done
        adb shell dumpsys accessibility > reports/accessibility.txt || true
        adb logcat -d -s LockedLauncher:I > reports/launcher.log || true
    fi
    adb exec-out screencap -p > reports/last.png || true
    adb logcat -d -t 8000 > reports/logcat.txt || true
    grep -E 'StudyTest|StudyFirst|AndroidRuntime|answerCard -|INSTRUMENTATION|ActivityTaskManager.*dev.studyfirst' reports/logcat.txt | tail -95 || true
}
trap record EXIT
adb shell wm dismiss-keyguard
# The official GitHub build of AnkiDroid uses shared storage on this disposable emulator.
adb install -g /tmp/anki.apk
adb shell appops set --uid com.ichi2.anki MANAGE_EXTERNAL_STORAGE allow
adb install app/build/outputs/apk/debug/*.apk
adb install app/build/outputs/apk/androidTest/debug/*.apk
adb shell pm list packages | grep -i anki
adb shell pm grant dev.studyfirst com.ichi2.anki.permission.READ_WRITE_DATABASE
if [[ ${STUDY_LOCKED_LAUNCHER:-false} == true ]]; then
    source test/locked-launcher.sh
    install_home
fi
adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n com.ichi2.anki/.IntentHandler
adb logcat -s StudyTest:I > reports/assertions.txt &
logpid=$!
adb shell am instrument -w -e lockedLauncher "${STUDY_LOCKED_LAUNCHER:-false}" dev.studyfirst.test/dev.studyfirst.DeviceTest | tee reports/test.txt
kill "$logpid" || true
cat reports/assertions.txt
grep -qF 'INSTRUMENTATION_CODE: -1' reports/test.txt
if [[ ${STUDY_LOCKED_LAUNCHER:-false} == true ]]; then
    check_home_after_reboot
fi
