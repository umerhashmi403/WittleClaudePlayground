# Sourced only on a fresh emulator by test/device.sh. The launcher is built unchanged.
launcher=com.elliot.lockedlauncher

wait_for_launcher() {
    for _ in $(seq 1 "$2"); do
        if adb logcat -d -s LockedLauncher:I | grep -F "$1"; then return 0; fi
        sleep 1
    done
    adb logcat -d -s LockedLauncher:I
    return 1
}

install_home() {
    adb shell svc power stayon true
    adb install "${STUDY_LAUNCHER_APK:-../no-uninstall-launcher/app/build/outputs/apk/debug/app-debug.apk}"
    adb shell cmd package set-home-activity "$launcher/.HomeActivity"
    adb shell input keyevent KEYCODE_HOME
    sleep 5
    for _ in 1 2 3; do
        adb shell settings put secure enabled_accessibility_services "$launcher/$launcher.UninstallGuardService"
        adb shell settings put secure accessibility_enabled 1
        if wait_for_launcher 'service connected' 12; then break; fi
    done
    wait_for_launcher 'service connected' 5
    # A fresh install during the first ten minutes can trigger the startup lock.
    if adb logcat -d -s LockedLauncher:I | grep -F 'BOOTLOCK start='; then
        wait_for_launcher 'BOOTLOCK off (time up)' 110
    fi
    adb shell wm dismiss-keyguard
}

focus_is() {
    # Android may print com.example/.Home or com.example/com.example.Home.
    local short=$1 full="${1%/*}/${1%/*}${1#*/}"
    for _ in $(seq 1 25); do
        if adb shell dumpsys window | grep -F mCurrentFocus | grep -F -e "$short" -e "$full"; then return 0; fi
        sleep 0.4
    done
    echo "Expected focus on $short or $full"
    adb shell dumpsys window | grep -F mCurrentFocus || true
    return 1
}

check_home_after_reboot() {
    local x y
    read -r x y < <(awk '/TIMER_POSITION / {print $(NF-1), $NF}' reports/assertions.txt | tail -1)
    [[ "$x" =~ ^[0-9]+$ && "$y" =~ ^[0-9]+$ ]]
    # Android force-stops the instrumented package at test teardown. Open it
    # normally once, then leave it alone across the real reboot.
    adb shell am start -W -n dev.studyfirst/.MainActivity
    adb shell input keyevent KEYCODE_HOME
    focus_is "$launcher/.HomeActivity"
    adb logcat -d > reports/before-reboot.log
    adb reboot
    timeout 150 adb wait-for-device
    for _ in $(seq 1 120); do
        if [[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" == 1 ]]; then break; fi
        sleep 1
    done
    adb shell wm dismiss-keyguard
    wait_for_launcher 'BOOTLOCK on' 60
    wait_for_launcher 'BOOTLOCK off (time up)' 135
    adb shell settings get secure enabled_accessibility_services | tee reports/services-after-boot.txt
    grep -F 'UninstallGuardService' reports/services-after-boot.txt
    grep -F 'StudyGuard' reports/services-after-boot.txt
    adb shell input keyevent KEYCODE_HOME
    focus_is "$launcher/.HomeActivity"
    sleep 2
    adb exec-out screencap -p > reports/home-after-boot.png
    adb shell input tap "$x" "$y"
    focus_is 'dev.studyfirst/.MainActivity'
    sleep 2
    focus_is 'dev.studyfirst/.MainActivity'
    adb exec-out screencap -p > reports/redirect-after-boot.png
    echo "PASS Locked Launcher redirects the paused timer to Study First after reboot" | tee -a reports/assertions.txt
    adb shell input keyevent KEYCODE_HOME
    focus_is "$launcher/.HomeActivity"
}
