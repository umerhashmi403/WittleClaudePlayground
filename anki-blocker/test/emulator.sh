#!/usr/bin/env bash
set -euo pipefail
sdk="$ANDROID_HOME/cmdline-tools/latest/bin"
export PATH="$ANDROID_HOME/emulator:$ANDROID_HOME/platform-tools:$PATH"
export ANDROID_AVD_HOME="$HOME/.android/avd"
mkdir -p "$ANDROID_AVD_HOME" anki-blocker/reports
image="system-images;android-$1;google_apis;x86_64"
install_sdk() {
    for try in 1 2 3; do
        "$sdk/sdkmanager" --install "$1" > /tmp/study-sdk.log 2>&1 && return 0
        tail -c 600 /tmp/study-sdk.log
        sleep 6
    done
    return 1
}
yes | "$sdk/sdkmanager" --licenses > /dev/null || true
if [[ ! -x "$ANDROID_HOME/emulator/emulator" ]]; then install_sdk emulator; fi
if ! ldconfig -p | grep -F "libpulse.so.0" >/dev/null; then
    sudo apt-get install -y -qq libpulse0 || { sudo apt-get update -qq && sudo apt-get install -y -qq libpulse0; }
fi
emulator -version
if [[ -f /tmp/study-sdk.pid ]]; then
    for i in $(seq 1 180); do
        if ! kill -0 "$(cat /tmp/study-sdk.pid)" 2>/dev/null || [[ -e /tmp/study-sdk.ready ]]; then break; fi
        sleep 1
    done
fi
if [[ ! -f /tmp/study-sdk.ready ]]; then install_sdk "$image"; fi
echo no | "$sdk/avdmanager" create avd --force -n study -k "$image" -d pixel_6
log=anki-blocker/reports/boot.log
emulator -avd study -no-window -gpu swiftshader_indirect -noaudio -no-snapshot -no-boot-anim -camera-back none > "$log" 2>&1 &
trap 'adb emu kill || true' EXIT
timeout 160 adb wait-for-device || { tail -50 "$log"; exit 1; }
for i in $(seq 1 100); do
    if [[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" == 1 ]]; then break; fi
    sleep 2
done
adb shell getprop ro.build.version.release
for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
    adb shell settings put global "$setting" 0
done
sleep 6
bash anki-blocker/test/device.sh
