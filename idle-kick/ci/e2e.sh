#!/usr/bin/env bash
# End-to-end tests for Idle Kick on a booted Android emulator (google_apis image, adb on PATH).
#
# Real finger taps are injected at the kernel level with `sendevent` (they arrive with a physical
# touchscreen device id, like a real finger). `input tap` is used as the fake/auto-clicker tap
# (it arrives with a virtual device id and must be ignored).
#
# Every scenario starts from a fresh install, since rules can't be removed by design.
# Output: $E2E_OUT/results.md, logcat per scenario, screenshots on failure.

set -u
APP=app.idlekick
TGT=app.idlekick.testtarget
OTH=app.idlekick.testother
ACT=app.idlekick.testapp.MainActivity
APKS=${APKS:-apks}
OUT=${E2E_OUT:-e2e-out}
mkdir -p "$OUT"
PASS=0 FAIL=0 SKIP=0
RESULTS=()
KEY=""
TOUCH_DEV="" MAXX=0 MAXY=0
SCEN=""

log() { echo "[e2e $(date +%H:%M:%S)] $*"; }
dsh() { adb shell "$@" | tr -d '\r'; }

pass() { PASS=$((PASS + 1)); RESULTS+=("| ✅ | $SCEN | $1 |"); log "PASS $SCEN: $1"; }
skip() { SKIP=$((SKIP + 1)); RESULTS+=("| ⏭️ | $SCEN | $1 |"); log "SKIP $SCEN: $1"; }
fail() {
    FAIL=$((FAIL + 1)); RESULTS+=("| ❌ | $SCEN | $1 |"); log "FAIL $SCEN: $1"
    adb exec-out screencap -p > "$OUT/${SCEN// /_}-fail-$FAIL.png" 2>/dev/null || true
}
check() { # check <description> <command...>
    local d=$1; shift
    if "$@"; then pass "$d"; else fail "$d"; fi
}

begin() {
    SCEN=$1
    log "=== $SCEN"
    adb logcat -c
}
end() {
    adb logcat -d -v time > "$OUT/logcat-${SCEN// /_}.txt" 2>/dev/null || true
    dsh input keyevent KEYCODE_HOME >/dev/null
    dsh cmd statusbar collapse >/dev/null 2>&1 || true
}

ik_log() { adb logcat -d -s IdleKick:I | tr -d '\r'; }
has_log() { ik_log | grep -qE "$1"; }

# Wait up to $2 seconds for an IdleKick log line matching $1. Prints elapsed seconds.
wait_log() {
    local pat=$1 max=$2 t=0
    while ((t < max * 2)); do
        if has_log "$pat"; then echo $((t / 2)); return 0; fi
        sleep 0.5; t=$((t + 1))
    done
    return 1
}

home_pkg() { dsh cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME | tail -1 | cut -d/ -f1; }

top_pkg() {
    dsh dumpsys activity activities | grep -E 'topResumedActivity=|ResumedActivity:' | head -1 \
        | grep -oE '[a-z][a-z0-9_]*(\.[a-z0-9_]+)+/' | head -1 | tr -d '/'
}

boot_wait() {
    adb wait-for-device
    for _ in $(seq 1 120); do
        [ "$(dsh getprop sys.boot_completed)" = "1" ] && break
        sleep 2
    done
    sleep 5
    unlock
}

unlock() {
    dsh svc power stayon true >/dev/null 2>&1
    for _ in 1 2 3; do
        dsh input keyevent KEYCODE_WAKEUP >/dev/null
        dsh wm dismiss-keyguard >/dev/null 2>&1 || true
        dsh input keyevent 82 >/dev/null   # MENU: dismisses an insecure lock screen
        sleep 1
    done
    dsh input keyevent KEYCODE_HOME >/dev/null
}

# ------------------------------------------------------------------ device / app setup

# The emulator has several multi-touch devices (one per possible display) and getevent lists
# them in no fixed order: on API 34 the first one was event12, which isn't the main screen.
# Pick "..._multi_touch_1" by name; otherwise the lowest-numbered touch device.
touch_candidates() { # prints "dev|name|maxX|maxY" per multi-touch device
    awk '
      /^add device/ {dev=$4}
      /name:/ {n=$0; sub(/^[^"]*"/, "", n); sub(/".*$/, "", n); name[dev]=n}
      /ABS_MT_POSITION_X/ {for (i=1;i<=NF;i++) if ($i=="max") {v=$(i+1); gsub(",","",v); mx[dev]=v}}
      /ABS_MT_POSITION_Y/ {for (i=1;i<=NF;i++) if ($i=="max") {v=$(i+1); gsub(",","",v); my[dev]=v}}
      END {for (d in mx) print d "|" name[d] "|" mx[d] "|" my[d]}'
}

find_touch_device() {
    local getev list pick
    getev=$(dsh getevent -pl 2>/dev/null)
    echo "$getev" > "$OUT/getevent.txt" 2>/dev/null || true
    list=$(echo "$getev" | touch_candidates)
    pick=$(echo "$list" | grep -E '\|[^|]*multi_touch_1\|' | head -1)
    [ -n "$pick" ] || pick=$(echo "$list" | sort -t'|' -k1,1V | head -1)
    if [ -n "$pick" ]; then
        IFS='|' read -r TOUCH_DEV _ MAXX MAXY <<<"$pick"
    fi
    log "touch devices: $(echo "$list" | tr '\n' ' ')"
    log "touchscreen: dev=$TOUCH_DEV maxX=$MAXX maxY=$MAXY"
}

# Kernel-level tap at (x‰, y‰) of the screen: looks exactly like a finger to Android.
real_tap() {
    local fx=${1:-500} fy=${2:-500}
    [ -n "$TOUCH_DEV" ] || return 1
    local x=$((MAXX * fx / 1000)) y=$((MAXY * fy / 1000)) d=$TOUCH_DEV
    dsh "sendevent $d 3 47 0; sendevent $d 3 57 $RANDOM; sendevent $d 3 53 $x; sendevent $d 3 54 $y; \
sendevent $d 3 48 5; sendevent $d 3 58 50; sendevent $d 1 330 1; sendevent $d 0 0 0; \
sleep 0.06; sendevent $d 3 57 -1; sendevent $d 1 330 0; sendevent $d 0 0 0" >/dev/null
}

# Fake tap (what an auto-clicker / `input` produces).
fake_tap() { dsh input tap 540 1200 >/dev/null; }

# Reset the setting first so the freshly installed service always gets a clean bind, then wait
# for it: on a just-booted emulator the first bind can take tens of seconds.
# (Toggling accessibility_enabled off/on in quick succession made API 34 unbind the service
# half a second after it connected, so only the service list is reset, and the bind is
# re-checked a few seconds later.)
enable_a11y() {
    local attempt
    for attempt in 1 2; do
        dsh settings delete secure enabled_accessibility_services >/dev/null
        sleep 2
        adb logcat -c
        dsh settings put secure enabled_accessibility_services "$APP/$APP.KickService"
        dsh settings put secure accessibility_enabled 1
        if wait_log "accessibility enforcer connected" 60 >/dev/null; then
            sleep 3
            if ! ik_log | grep -E "accessibility enforcer (connected|stopped)" | tail -1 | grep -q stopped; then
                return 0
            fi
            log "accessibility enforcer dropped right after connecting (attempt $attempt)"
        else
            log "WARNING: accessibility enforcer did not connect within 60s (attempt $attempt)"
        fi
    done
    dsh dumpsys accessibility > "$OUT/a11y-not-connected-${SCEN// /_}.txt" 2>&1
    return 1
}

disable_a11y() {
    dsh settings delete secure enabled_accessibility_services >/dev/null
    dsh settings put secure accessibility_enabled 0
}

INSTALLED=0
fresh_install() { # fresh_install [a11y=1]
    local a11y=${1:-1}
    if [ "$INSTALLED" = 0 ]; then
        adb uninstall $APP >/dev/null 2>&1
        adb install -r -g "$APKS/app-debug.apk" >/dev/null || { fail "install app"; return 1; }
        INSTALLED=1
    else
        # Wipe the app's data instead of reinstalling. After an uninstall, a slow emulator finished
        # its package-removed cleanup ~10s late and stripped the NEW install from the enabled
        # accessibility services (API 34). Uninstall can't happen on the real phone anyway.
        dsh pm clear $APP >/dev/null
        dsh pm grant $APP android.permission.POST_NOTIFICATIONS >/dev/null 2>&1
    fi
    dsh appops set $APP SYSTEM_ALERT_WINDOW allow
    dsh appops set $APP GET_USAGE_STATS allow
    dsh dumpsys deviceidle whitelist +$APP >/dev/null
    dsh am start -W -n $APP/.MainActivity >/dev/null      # starts the always-on service, makes the key
    sleep 2
    dsh input keyevent KEYCODE_HOME >/dev/null
    KEY=$(dsh run-as $APP cat shared_prefs/settings.xml | grep -oE '[A-Z2-9]{4}-[A-Z2-9]{4}' | head -1)
    [ -n "$KEY" ] || log "WARNING: could not read Tasker key"
    if [ "$a11y" = 1 ]; then enable_a11y; else disable_a11y; fi
    adb logcat -c
}

add_rule() { # add_rule <pkgs> <duration> <idle_seconds> [key]
    dsh am broadcast -n $APP/.RuleReceiver -a app.idlekick.ADD_RULE \
        --es key "${4-$KEY}" --es packages "$1" --es duration "$2" --es idle_seconds "$3" >/dev/null
    sleep 1
}

launch() { dsh am start -W -n "$1/$ACT" "${@:2}" >/dev/null; sleep 1; }

# add_rule, then make sure the expected enforcer has actually taken it on before the test starts.
rule_engaged() { # rule_engaged <pkgs> <duration> <idle> <accessibility|backup>
    add_rule "$1" "$2" "$3"
    if ! wait_log "mode=$4 rules=" 20 >/dev/null; then
        fail "enforcer '$4' not engaged after adding the rule"
        return 1
    fi
}

# ------------------------------------------------------------------ scenarios

s_input_classification() {
    begin "Touch classification"
    fresh_install 1
    # Tap over a real app window: on a just-booted emulator the home screen may not be drawn
    # yet, and Android drops touches that land on no window at all.
    launch $TGT
    sleep 1
    # On a cold API 36 emulator the first tap can still find no touchable window (Android logs
    # "Dropping event because there is no touchable window"), so retry a few times.
    local got=0
    for _ in 1 2 3 4 5; do
        real_tap 500 500 || break
        if wait_log "touch real dev=[1-9]" 3 >/dev/null; then got=1; break; fi
    done
    if [ "$got" = 1 ]; then
        pass "kernel-level tap counted as real ($(ik_log | grep -oE 'touch real dev=[0-9]+' | head -1))"
    elif [ -z "$TOUCH_DEV" ]; then
        skip "no touchscreen device found for sendevent"
    else
        fail "kernel-level tap not counted as real"
    fi
    # A tap that lands where no window is touchable is dropped by Android altogether ("all
    # windows would just receive ACTION_OUTSIDE", API 36), so retry like the real tap.
    local fake=0
    for _ in 1 2 3; do
        fake_tap
        if wait_log "touch synthetic dev=-" 3 >/dev/null; then fake=1; break; fi
    done
    check "input tap classified as synthetic" test "$fake" = 1
    end
}

s_idle_kick() {
    begin "Idle kick (accessibility)"
    fresh_install 1
    rule_engaged $TGT 10m 8 accessibility
    launch $TGT
    check "target app in front after launch" test "$(top_pkg)" = "$TGT"
    sleep 5
    check "no kick before the idle limit" bash -c "! adb logcat -d -s IdleKick:I | grep -q 'KICK pkg=$TGT'"
    check "kicked within the idle limit + 5s" wait_log "KICK pkg=$TGT engine=accessibility" 8
    sleep 1
    check "target app no longer in front" test "$(top_pkg)" != "$TGT"
    end
}

s_real_taps_keep_open() {
    begin "Real taps keep it open"
    [ -n "$TOUCH_DEV" ] || { skip "no sendevent touchscreen"; return; }
    fresh_install 1
    rule_engaged $TGT 10m 8 accessibility
    launch $TGT
    for _ in 1 2 3 4 5; do sleep 3; real_tap 500 600; done   # 15s of use, a tap every 3s
    check "no kick while tapping every 3s for 15s" bash -c "! adb logcat -d -s IdleKick:I | grep -q 'KICK pkg=$TGT'"
    check "target still in front" test "$(top_pkg)" = "$TGT"
    check "kicked once tapping stops" wait_log "KICK pkg=$TGT" 12
    end
}

s_fake_taps_ignored() {
    begin "Fake taps ignored"
    fresh_install 1
    rule_engaged $TGT 10m 8 accessibility
    launch $TGT
    for _ in 1 2 3 4; do sleep 2; fake_tap; done
    check "kicked despite input-tap every 2s" wait_log "KICK pkg=$TGT" 8
    end
}

s_behind_shade() {
    begin "Behind the notification shade"
    fresh_install 1
    rule_engaged $TGT 10m 8 accessibility
    launch $TGT
    dsh cmd statusbar expand-notifications
    sleep 1
    check "still kicked with the shade pulled down over it" wait_log "KICK pkg=$TGT" 14
    sleep 1
    check "target not in front afterwards" test "$(top_pkg)" != "$TGT"
    end
}

s_shade_taps_ignored() {
    begin "Taps on the shade ignored"
    [ -n "$TOUCH_DEV" ] || { skip "no sendevent touchscreen"; return; }
    fresh_install 1
    rule_engaged $TGT 10m 8 accessibility
    launch $TGT
    dsh cmd statusbar expand-notifications
    sleep 2
    real_tap 500 960   # bottom of the expanded shade
    sleep 1
    if has_log "touch covered"; then pass "tap on the shade classified as covered"
    elif has_log "touch real"; then fail "tap on the shade counted as a real app touch (shade heuristic missed this shade)"
    else skip "tap produced no touch event"; fi
    check "kicked anyway" wait_log "KICK pkg=$TGT" 14
    end
}

s_pip_sharing() {
    begin "Other app's picture-in-picture"
    fresh_install 1
    rule_engaged $TGT 10m 30 accessibility
    launch $TGT
    launch $OTH --ez pip true
    sleep 2
    if [ "$(top_pkg)" != "$TGT" ]; then
        dsh am start -n "$TGT/$ACT" >/dev/null   # bring target back under the PiP window
    fi
    for _ in 1 2 3 4 5 6 7 8; do real_tap 300 700 || true; sleep 1; done
    check "kicked for sharing the screen" wait_log "KICK pkg=$TGT.*share the screen" 6
    end
}

s_backup_engine() {
    begin "Backup enforcer (accessibility off)"
    fresh_install 0
    add_rule $TGT 10m 8
    check "switches to backup enforcer" wait_log "mode=backup" 20
    launch $TGT
    check "backup kicks idle app" wait_log "KICK pkg=$TGT engine=backup" 15
    sleep 1
    check "target not in front" test "$(top_pkg)" != "$TGT"
    if [ -n "$TOUCH_DEV" ]; then
        adb logcat -c
        launch $TGT
        for _ in 1 2 3 4 5; do sleep 3; real_tap 500 600; done
        check "backup: real taps keep it open" bash -c "! adb logcat -d -s IdleKick:I | grep -q 'KICK pkg=$TGT'"
    fi
    end
}

s_no_enforcer() {
    begin "Nothing enforcing"
    fresh_install 0
    dsh appops set $APP SYSTEM_ALERT_WINDOW deny
    add_rule $TGT 10m 8
    check "reports mode=none" wait_log "mode=none" 10
    end
}

s_tasker_api() {
    begin "Tasker API safety"
    fresh_install 1
    add_rule $TGT 1h 8 ""
    check "missing key rejected" wait_log "rejected: wrong or missing key" 5
    adb logcat -c
    add_rule $TGT 1h 8 "AAAA-AAAA"
    check "wrong key rejected" wait_log "rejected: wrong or missing key" 5
    adb logcat -c
    add_rule "$(home_pkg),com.android.dialer,com.google.android.dialer,$APP" 1h 8
    check "home/phone/self never lockable" wait_log "rejected: no lockable" 5
    adb logcat -c
    add_rule $TGT 30d 8
    check "valid rule accepted, capped at 7 days" wait_log "rule added .*ms=604800000 " 5
    end
}

s_expiry() {
    begin "Rule expiry"
    fresh_install 1
    add_rule $TGT 25s 8
    sleep 28
    check "rule ended on time" wait_log "rule ended" 8
    launch $TGT
    sleep 14
    check "no kick after the rule ended" bash -c "! adb logcat -d -s IdleKick:I | grep -q 'KICK pkg=$TGT'"
    end
}

s_clock_change() {
    begin "Clock change can't end a rule"
    fresh_install 1
    add_rule $TGT 10m 8
    dsh settings put global auto_time 0
    dsh cmd alarm set-time $(( ($(date +%s) + 30 * 86400) * 1000 )) >/dev/null 2>&1 \
        || dsh su 0 date "$(date -d '+30 days' +%m%d%H%M%Y.%S)" >/dev/null 2>&1
    sleep 3
    check "clock jump noticed" wait_log "wall clock jump detected" 8
    launch $TGT
    check "rule still enforced after setting clock +30 days" wait_log "KICK pkg=$TGT" 15
    dsh settings put global auto_time 1
    end
}

s_reboot() {
    begin "Survives reboot"
    fresh_install 1
    rule_engaged $TGT 30m 8 accessibility
    sleep 2
    adb reboot
    boot_wait
    # The boot receiver / accessibility rebind happen during boot; grab them from the full buffer.
    local boot_log; boot_log=$(adb logcat -d -b main -s IdleKick:I | tr -d '\r')
    for _ in $(seq 1 20); do
        echo "$boot_log" | grep -q "accessibility enforcer connected" && break
        sleep 2; boot_log=$(adb logcat -d -b main -s IdleKick:I | tr -d '\r')
    done
    check "accessibility enforcer back after reboot" grep -q "accessibility enforcer connected" <<<"$boot_log"
    for _ in $(seq 1 15); do
        adb logcat -d -s IdleKick:I | grep -q "mode=accessibility rules=1" && break
        sleep 2
    done
    unlock
    # Let boot settle. On API 36 the lock screen came back ~16s after boot and stayed ~30s while
    # boot broadcasts were still finishing. Wait until Idle Kick itself reports it's not paused by
    # the lock screen, and that has held for 10s.
    local stable=0 last
    for _ in $(seq 1 60); do
        last=$(adb logcat -d -s IdleKick:I | tr -d '\r' | grep -E "paused: keyguard|resumed \(was keyguard" | tail -1)
        if echo "$last" | grep -q "paused: keyguard"; then stable=0; unlock; else stable=$((stable + 2)); fi
        [ "$stable" -ge 10 ] && break
        sleep 2
    done
    # On API 34 System UI was still unresponsive (ANR) right after boot; wait for the home screen.
    for _ in $(seq 1 30); do
        [ "$(top_pkg)" = "$(home_pkg)" ] && break
        unlock; sleep 2
    done
    sleep 3
    adb logcat -d -s IdleKick:I > "$OUT/after-reboot-before-launch.txt" 2>/dev/null
    launch $TGT
    if [ "$(top_pkg)" != "$TGT" ]; then sleep 3; launch $TGT; fi
    check "target in front after reboot" test "$(top_pkg)" = "$TGT"
    check "rule still enforced after reboot" wait_log "KICK pkg=$TGT" 15
    end
}

# ------------------------------------------------------------------ run

# Lets ci/test_e2e_parsing.sh load the helpers without running anything.
if [ "${E2E_SOURCE_ONLY:-0}" = 1 ]; then return 0 2>/dev/null || exit 0; fi

log "device: $(dsh getprop ro.product.model) API $(dsh getprop ro.build.version.sdk)"
adb root >/dev/null 2>&1 && sleep 2 && adb wait-for-device
adb install -r -g "$APKS/testtarget.apk" >/dev/null
adb install -r -g "$APKS/testother.apk" >/dev/null
dsh settings put system screen_off_timeout 1800000
dsh locksettings set-disabled true >/dev/null 2>&1 || dsh cmd lock_settings set-disabled true >/dev/null 2>&1
unlock
find_touch_device

# Warm-up: wait until the home screen is actually up before the first scenario.
for _ in $(seq 1 30); do
    [ "$(top_pkg)" = "$(home_pkg)" ] && break
    unlock
    sleep 2
done
log "home screen: $(top_pkg)"

s_input_classification
s_idle_kick
s_real_taps_keep_open
s_fake_taps_ignored
s_behind_shade
s_shade_taps_ignored
s_pip_sharing
s_backup_engine
s_no_enforcer
s_tasker_api
s_expiry
s_clock_change
s_reboot

{
    echo "### End-to-end (API $(dsh getprop ro.build.version.sdk)): $PASS passed, $FAIL failed, $SKIP skipped"
    echo
    echo "| | Scenario | Check |"
    echo "|---|---|---|"
    printf '%s\n' "${RESULTS[@]}"
} | tee "$OUT/results.md"
[ -n "${GITHUB_STEP_SUMMARY:-}" ] && cat "$OUT/results.md" >> "$GITHUB_STEP_SUMMARY"
[ "$FAIL" -eq 0 ]
