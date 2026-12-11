#!/usr/bin/env bash
set -euo pipefail
cd anki-blocker
mkdir -p reports
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || { echo "Use a fresh, disposable Android emulator"; exit 1; }
record() {
    for s in setup question answer complete; do adb pull "/sdcard/studyfirst-$s.png" "reports/$s.png" || true; done
    adb exec-out screencap -p > reports/last.png || true
    adb logcat -d -t 1800 > reports/logcat.txt || true
    grep -E 'StudyTest|StudyFirst|AndroidRuntime|answerCard -|INSTRUMENTATION' reports/logcat.txt | tail -90 || true
}
trap record EXIT
adb shell wm dismiss-keyguard
adb install /tmp/anki.apk
adb install app/build/outputs/apk/debug/*.apk
adb install app/build/outputs/apk/androidTest/debug/*.apk
adb shell pm list packages | grep -i anki
adb shell pm grant dev.studyfirst com.ichi2.anki.permission.READ_WRITE_DATABASE
adb shell am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n com.ichi2.anki/.IntentHandler
adb shell am instrument -w dev.studyfirst.test/dev.studyfirst.DeviceTest | tee reports/test.txt
grep -qF 'INSTRUMENTATION_CODE: -1' reports/test.txt
