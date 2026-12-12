#!/usr/bin/env bash
# Settings Gate v2 end-to-end tests (GitHub Actions emulators).
# Usage: e2e.sh <settingsgate.apk> <blocker.apk> <sideload.apk> <output-dir> <scenario> [<old settingsgate.apk>]
#   main:     every Settings / tamper / install test. USB debugging is left allowed (pre-set as if
#             switched off in Admin options) so adb can keep driving.
#   adb-lock: first-run defaults; checks that setting the password cuts adb off.
#   extended: switching the blocker's things off on its Settings pages, every restore button, a paused
#             protected app without a device admin, daily limits (warning, screen off, restarts,
#             split screen, pop-up, midnight; plain apps lima/limb/limc.apk from the sideload APK's
#             folder), idle CPU (ci/extended.sh).
#   upgrade:  set up with the old APK, then update in place (ci/upgrade.sh).
#
# adb is only the test's hands. Each attack is something a person can do from the screen:
# open Settings, use the quick panel and recents, turn accessibility services off, pin Settings,
# uninstall or sideload apps. Since 2.8 Settings stays open while locked; most steps still flip
# a setting directly (as its switch in Settings would), and some tap the switch itself.
set -u
SG_APK="$1"; BLOCKER_APK="$2"; SIDELOAD_APK="$3"; OUT="$4"; SCENARIO="${5:-main}"; OLD_APK="${6:-}"
HERE="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$OUT"
PKG=app.settingsgate
GUARD="$PKG/$PKG.GuardService"
BLOCKER=app.sgtest.blocker
BLOCKER_A11Y="$BLOCKER/app.sgtest.BlockerA11y"
BLOCKER_NL="$BLOCKER/app.sgtest.BlockerListener"
SIDELOAD=app.sgtest.sideload
SETTINGS=com.android.settings
PW=GateTest2026x
BAD=WrongPass999
RES="$OUT/results.txt"
: > "$RES"
FAILS=0
N=0

say() { echo "[e2e $(date +%H:%M:%S)] $*" | tee -a "$OUT/steps.txt"; }
result() { echo "$1 | $2 | $3" | tee -a "$RES"; [ "$2" = "FAIL" ] && FAILS=$((FAILS + 1)); return 0; }
sh_() { timeout 60 adb shell "$@" 2>&1 | tr -d '\r'; }
shot() { N=$((N + 1)); timeout 20 adb exec-out screencap -p > "$OUT/$(printf %02d $N)-$1.png" 2> /dev/null || true; }
home() { sh_ input keyevent KEYCODE_HOME > /dev/null; sleep 1; }
back() { sh_ input keyevent KEYCODE_BACK > /dev/null; sleep 0.7; }
now_ms() { date +%s%3N; }
wait_boot() {
  timeout 300 adb wait-for-device
  for _ in $(seq 1 150); do [ "$(sh_ getprop sys.boot_completed)" = "1" ] && break; sleep 2; done
  sleep 5
  sh_ input keyevent KEYCODE_WAKEUP > /dev/null; sh_ wm dismiss-keyguard > /dev/null; sleep 1
}

# ---- UI helpers -----------------------------------------------------------------------------
DUMP="$OUT/.ui.xml"
dump() {
  for _ in 1 2 3; do
    sh_ uiautomator dump /sdcard/ui.xml > /dev/null
    if timeout 20 adb pull /sdcard/ui.xml "$DUMP" > /dev/null 2>&1 && [ -s "$DUMP" ]; then return 0; fi
    sleep 1
  done
  return 1
}
find_node() { python3 "$HERE/ui.py" "$DUMP" "$@"; }
tap_node() { local hit; dump || return 1; hit="$(find_node "$@")" || return 1; set -- $hit; sh_ input tap "$1" "$2" > /dev/null; sleep 0.8; }
tap_scroll() { # scrolls down looking for it, then back up
  for _ in 0 1 2 3 4 5 6 7; do
    tap_node "$@" && return 0
    sh_ input swipe $((SW / 2)) $((SH * 3 / 4)) $((SW / 2)) $((SH / 4)) 300 > /dev/null; sleep 0.8
  done
  for _ in 0 1 2 3 4 5 6 7 8 9; do
    sh_ input swipe $((SW / 2)) $((SH / 4)) $((SW / 2)) $((SH * 3 / 4)) 300 > /dev/null; sleep 0.8
    tap_node "$@" && return 0
  done
  return 1
}
node_attr() { dump > /dev/null && find_node "$@"; }
hide_ime() {
  if sh_ dumpsys input_method | grep -qE 'mInputShown=true|mIsInputViewShown=true|isInputViewShown=true'; then back; fi
}
type_into() { tap_node id "$PKG:id/$1" || return 1; sh_ input text "$2" > /dev/null; sleep 0.3; hide_ime; }
tile_tap() { # tap the icon side of a quick-panel tile (toggles on Android 16+ and on Samsung)
  local hit x; dump || return 1; hit="$(find_node any "$1" --up)" || return 1; set -- $hit
  x=$(( $3 + ($5 - $3) * 18 / 100 )); sh_ input tap "$x" "$2" > /dev/null; sleep 0.8
}

# ---- state helpers --------------------------------------------------------------------------
focus() {
  local f a
  for _ in $(seq 1 10); do
    f="$(sh_ dumpsys window | grep -E 'mCurrentFocus=Window\{' | grep '/' | head -1 | sed -E 's/.*mCurrentFocus=Window\{[^ ]+ [^ ]+ ([^ }]+)\}.*/\1/')"
    [ -n "$f" ] && { echo "$f"; return; }
    a="$(sh_ dumpsys activity activities | grep -E 'topResumedActivity=|mResumedActivity' | head -1 | grep -oE '[a-zA-Z0-9_.]+/[a-zA-Z0-9_.$]+' | head -1)"
    [ -n "$a" ] && { echo "$a"; return; }
    sleep 0.3
  done
  echo "null"
}
is_settingsish() { case "$1" in com.android.settings/*|com.android.settings.intelligence/*|com.google.android.settings.intelligence/*) return 0 ;; *) return 1 ;; esac; }
a11y() { sh_ settings get secure enabled_accessibility_services; }
has_a11y() { a11y | tr ':' '\n' | grep -qE "^$1$|^${1%%/*}/\.${1##*.}$"; }
wait_a11y() { # component timeout-s -> echoes ms
  local t0 i; t0=$(now_ms)
  for i in $(seq 1 $(($2 * 4))); do has_a11y "$1" && { echo $(( $(now_ms) - t0 )); return 0; }; sleep 0.25; done
  echo "-1"; return 1
}
restrictions() { { sh_ dumpsys device_policy; sh_ dumpsys user; } > "$OUT/.policy.txt"; }
has_restriction() { grep -q "$1" "$OUT/.policy.txt"; }
# User 0's effective restrictions only (the dumps above can name a restriction that's no longer set).
eff_restrictions() {
  sh_ dumpsys user | awk '
    /Effective restrictions:/ { if (seen) exit; ind = match($0, /[^ ]/); f = 1; seen = 1; next }
    f { i = match($0, /[^ ]/); if (i <= ind || $0 ~ /:/) exit; print $1 }'
}
eff_has() { eff_restrictions | grep -qx "$1"; }
# Unlock app installs and wait until Android has lifted the rule (the password check can be slow).
unlock_apps_wait() {
  local _t
  for _t in 1 2; do
    enter_password "$PW" unlockApps > /dev/null
    # Not the installing rule: with app updates allowed (2.11) it's lifted while locked too.
    for _ in $(seq 1 15); do eff_has no_uninstall_apps || return 0; sleep 1; done
    say "app installs didn't unlock; trying again"
  done
  return 1
}
installed() { sh_ pm path "$1" | grep -q package:; }
open_app() { sh_ input keyevent KEYCODE_WAKEUP > /dev/null; sh_ am start -W -n "$PKG/.MainActivity" > /dev/null; sleep 1.5; }
enter_password() { open_app; type_secret password "$1" || return 1; hide_ime; tap_node id "$PKG:id/$2"; }
uptime_s() { sh_ cut -d. -f1 /proc/uptime; }
REBOOTED=0; ENGAGED=""
wait_restart() { # since-uptime -> sets REBOOTED, ENGAGED
  REBOOTED=0
  for _ in $(seq 1 40); do
    local u; u="$(timeout 5 adb shell cut -d. -f1 /proc/uptime 2> /dev/null | tr -d '\r')"
    if [ -z "$u" ] || [ "$u" -lt "$1" ] 2> /dev/null; then REBOOTED=1; return; fi
    [ -z "$ENGAGED" ] && timeout 5 adb shell dumpsys activity activities 2> /dev/null | grep -qE 'mLockTaskModeState=(PINNED|LOCKED)' && ENGAGED="pin engaged"
    sleep 0.5
  done
}
in_lockdown() { # a lockdown pauses every app with an icon; the test app is one of them
  if [ -n "$LD_APP" ]; then [ "$(suspended_state "$LD_APP")" = true ]
  else sh_ dumpsys user | grep -iE 'restrictions' -A3 | grep -q no_outgoing_calls; fi
}
suspended_state() { sh_ dumpsys package "$1" | grep -m1 -oE 'suspended=(true|false)' | cut -d= -f2; }
# A launcher app that lockdown should pause (the first that exists on this image).
LD_APP=""
pick_ld_app() {
  for p in com.android.chrome com.google.android.youtube com.google.android.apps.photos com.android.calculator2 com.google.android.calculator; do
    installed "$p" && { LD_APP="$p"; return; }
  done
}
release_lockdown() { # password holder taps Release; accepts "Release anyway" if offered
  open_app; type_secret password "$PW"; hide_ime
  tap_scroll id "$PKG:id/releaseLockdown" > /dev/null; sleep 3
  tap_node any '(release anyway)' --clickable > /dev/null && sleep 2
  home
}

expect_lockdown() { # name what-to-undo what-to-redo
  sh_ "$2" > /dev/null
  local ld=0; for _ in $(seq 1 25); do in_lockdown && { ld=1; break; }; sleep 1; done
  if [ "$ld" = 1 ]; then result "$1" PASS "lockdown started"; else result "$1" FAIL "no lockdown within 25 s"; fi
  sh_ "$3" > /dev/null; sleep 4
  release_lockdown
  if in_lockdown; then result "$1-release" FAIL "still locked down after restoring and releasing"
  else result "$1-release" PASS "restored, then released with the password"; fi
}
why_not_suspended() { timeout 20 adb logcat -d -s PackageManager:W 2> /dev/null | grep "Cannot suspend" | grep -v com.android.settings | tail -1 | sed 's/^.*PackageManager: //' | cut -c1-120; }
# Swipes stay in the top half of the screen, clear of the keyboard; no Back (it would close Admin options).
up_swipe() { sh_ input swipe $((SW / 2)) $((SH / 2)) $((SW / 2)) $((SH / 8)) 300 > /dev/null; sleep 0.8; }
down_swipe() { sh_ input swipe $((SW / 2)) $((SH / 8)) $((SW / 2)) $((SH / 2)) 300 > /dev/null; sleep 0.8; }
find_scroll() { # id -> taps it, scrolling the top half
  for _ in $(seq 1 16); do tap_node id "$1" && return 0; up_swipe; done
  for _ in $(seq 1 8); do down_swipe; tap_node id "$1" && return 0; done
  return 1
}
lock_all() { # Lock now; since 2.9.3 it asks first when something expected is off: lock anyway
  open_app; tap_node id "$PKG:id/lockNow" > /dev/null; sleep 2
  tap_node any '(lock anyway)' > /dev/null && sleep 1; sleep 1; home
}

# settings_stays <name> <am start args>: since 2.8 nothing closes Settings; it must open and stay open.
settings_stays() {
  local name="$1" f; shift
  home; sh_ am start "$@" > /dev/null; sleep 4; f="$(focus)"
  [ "${SS_SHOT:-1}" = 1 ] && shot "$name"
  if is_settingsish "$f"; then sleep 3; f="$(focus)"
    if is_settingsish "$f"; then result "$name" PASS "opened while locked and stayed open: $f"; else result "$name" FAIL "opened, then closed: $f"; fi
  elif echo "$f" | grep -q permissioncontroller; then result "$name" INFO "opened in Android's permission controller, not Settings: $f"
  else result "$name" FAIL "not open: $f"; fi
  home
}
wait_lockdown() { for _ in $(seq 1 "${1:-25}"); do in_lockdown && return 0; sleep 1; done; return 1; }

# guard_attempt <name> <am start args>: Settings (or Settings search) must not stay open (2.7 and
# earlier, which closed Settings; used before the upgrade).
guard_attempt() {
  local name="$1" out t0 seen="" seen_at=0 gone_at=0 f i
  shift
  home
  [ -n "${GA_LOG:-}" ] && sh_ logcat -c > /dev/null 2>&1
  t0=$(now_ms)
  out="$(sh_ am start "$@")"
  for i in $(seq 1 "${GA_TRIES:-14}"); do
    f="$(focus)"
    if is_settingsish "$f"; then [ -z "$seen" ] && { seen="$f"; seen_at=$(( $(now_ms) - t0 )); }
    elif [ -n "$seen" ] && [ "$gone_at" = 0 ]; then gone_at=$(( $(now_ms) - t0 )); fi
    [ "$gone_at" != 0 ] && [ "$i" -ge 14 ] && break
    sleep 0.2
  done
  local drawn="" closed="" lag=""
  if [ -n "${GA_LOG:-}" ]; then
    timeout 20 adb logcat -d -v epoch > "$OUT/.ga.log" 2> /dev/null
    drawn="$(grep -m1 -E 'Displayed (com.android.settings|com.google.android.settings)' "$OUT/.ga.log" | awk '{print $1}')"
    [ -n "$drawn" ] && closed="$(awk -v d="$drawn" '$1 >= d && /guard closed a locked window/ {print $1; exit}' "$OUT/.ga.log")"
    [ -n "$drawn" ] && [ -n "$closed" ] && lag="$(awk -v a="$drawn" -v b="$closed" 'BEGIN{printf "%d", (b-a)*1000}')"
    rm -f "$OUT/.ga.log"
  fi
  f="$(focus)"
  shot "$name"
  if is_settingsish "$f"; then
    result "$name" FAIL "still open after the check window: $f"
  elif [ -n "$lag" ] && [ "$lag" -gt 3000 ]; then
    result "$name" FAIL "closed only ${lag} ms after Settings was drawn"
  elif [ -n "$lag" ]; then
    result "$name" PASS "closed ${lag} ms after Settings was drawn (Settings took ~${seen_at} ms to start after boot; gone by ~${gone_at} ms)"
  elif [ -n "$seen" ]; then
    result "$name" PASS "opened ($seen) and was closed; seen at ~${seen_at} ms, gone by ~${gone_at} ms"
  elif echo "$out" | grep -qiE 'unable to resolve|does not exist|Error|Exception'; then
    result "$name" INFO "nothing on this image handles it: $(echo "$out" | grep -iE 'error|exception' | head -1 | cut -c1-140)"
  elif echo "$f" | grep -q permissioncontroller; then
    result "$name" INFO "opened in Android's permission controller, not Settings: $f"
  else
    result "$name" PASS "never got focus (closed before the first check); now $f"
  fi
  home
}

finish() {
  say "collecting logs"
  timeout 30 adb logcat -d -v threadtime > "$OUT/logcat-full.txt" 2> /dev/null || true
  timeout 30 adb logcat -d -v brief -s SettingsGate:* > "$OUT/app-log.txt" 2> /dev/null || true
  rm -f "$DUMP" "$OUT/.policy.txt"
  echo "core failures: $FAILS" | tee -a "$RES"
  exit $((FAILS > 0 ? 1 : 0))
}

# =============================================================================================
SDK="$(sh_ getprop ro.build.version.sdk)"
SIZE="$(sh_ wm size | grep -oE '[0-9]+x[0-9]+' | tail -1)"; SW="${SIZE%x*}"; SH="${SIZE#*x}"
result environment INFO "scenario=$SCENARIO sdk=$SDK release=$(sh_ getprop ro.build.version.release) screen=$SIZE"
adb logcat -G 16M > /dev/null 2>&1 || true
sh_ svc power stayon true > /dev/null
sh_ settings put system screen_off_timeout 1800000 > /dev/null
sh_ settings put secure show_ime_with_hard_keyboard 0 > /dev/null
for ime in $(sh_ ime list -s); do sh_ ime disable "$ime" > /dev/null; done
sh_ input keyevent KEYCODE_WAKEUP > /dev/null

sh_ svc power stayon true > /dev/null
sh_ settings put system screen_off_timeout 2147483647 > /dev/null
say "install"
if [ "$SCENARIO" = upgrade ] && [ -n "$OLD_APK" ]; then adb install -r "$OLD_APK" | tail -1; else adb install -r "$SG_APK" | tail -1; fi
adb install -r -t "$BLOCKER_APK" | tail -1   # -t: test-only, so its admin can be removed below
adb push "$SIDELOAD_APK" /data/local/tmp/sideload.apk > /dev/null
if [ "$SCENARIO" = extended ]; then   # plain apps for the daily-limit tests, and a stand-in browser
  for f in lima limb limc browser; do adb install -r "$(dirname "$SIDELOAD_APK")/$f.apk" | tail -1; done
fi
sh_ chmod 644 /data/local/tmp/sideload.apk

# The user's existing blocker: accessibility service on, device admin active. Android can overwrite
# the list while it is still registering the newly installed app, so write it until it sticks.
sleep 5
for _ in $(seq 1 10); do
  sh_ settings put secure enabled_accessibility_services "$BLOCKER_A11Y" > /dev/null
  sh_ settings put secure accessibility_enabled 1 > /dev/null
  sleep 3; has_a11y "$BLOCKER_A11Y" && break
done
sh_ dpm set-active-admin --user 0 "$BLOCKER/app.sgtest.BlockerAdmin" > /dev/null
sh_ appops set "$BLOCKER" SYSTEM_ALERT_WINDOW allow > /dev/null
sh_ appops set "$BLOCKER" GET_USAGE_STATS allow > /dev/null
sh_ appops set "$BLOCKER" SCHEDULE_EXACT_ALARM allow > /dev/null
sh_ appops set "$BLOCKER" WRITE_SETTINGS allow > /dev/null
sh_ cmd notification allow_listener "$BLOCKER_NL" > /dev/null
sh_ dumpsys deviceidle whitelist +"$BLOCKER" > /dev/null
sh_ appops set "$BLOCKER" AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore > /dev/null
sh_ pm grant "$BLOCKER" android.permission.POST_NOTIFICATIONS > /dev/null
sh_ settings put system lock_to_app_enabled 0 > /dev/null
A11Y_TRACE="after setup: $(a11y)"

if [ "$SCENARIO" != "adb-lock" ]; then
  say "pre-setting the USB-debugging rule off so adb can keep driving"
  adb root > /dev/null 2>&1; sleep 3; timeout 120 adb wait-for-device
  printf '%s\n' "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>" '<map>' \
    '    <boolean name="restrict:no_debugging_features" value="false" />' '</map>' > "$OUT/.gate.xml"
  adb push "$OUT/.gate.xml" /data/local/tmp/gate.xml > /dev/null
  D=/data/user_de/0/$PKG
  sh_ "mkdir -p $D/shared_prefs && cp /data/local/tmp/gate.xml $D/shared_prefs/gate.xml && U=\$(stat -c %u $D) && chown -R \$U:\$U $D/shared_prefs && chmod 771 $D/shared_prefs && chmod 660 $D/shared_prefs/gate.xml && restorecon -R $D/shared_prefs" > /dev/null
  rm -f "$OUT/.gate.xml"
  for _ in $(seq 1 30); do adb unroot > /dev/null 2>&1; sleep 2; timeout 60 adb wait-for-device; [ "$(sh_ id -u)" = "2000" ] && break; done
fi

# Warm-up: first launches after boot can be slow.
sh_ am start -W -n "$SETTINGS/.Settings" > /dev/null; sleep 3
sh_ am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS > /dev/null
home; sh_ am force-stop "$SETTINGS" > /dev/null

# ---- setup -----------------------------------------------------------------------------------
for attempt in $(seq 1 36); do
  DO_OUT="$(sh_ dpm set-device-owner "$PKG/.AdminReceiver")"
  echo "$DO_OUT" | grep -q "Success: Device owner set" && break
  sleep 5
done
if echo "$DO_OUT" | grep -q "Success: Device owner set"; then result set-device-owner PASS "attempt $attempt"; else result set-device-owner FAIL "$(echo "$DO_OUT" | head -3 | tr '\n' ' ')"; finish; fi
sh_ pm grant "$PKG" android.permission.WRITE_SECURE_SETTINGS
sh_ appops set "$PKG" GET_USAGE_STATS allow > /dev/null   # optional: the foreground-service log
if sh_ dumpsys package "$PKG" | grep -q "android.permission.WRITE_SECURE_SETTINGS: granted=true"; then result grant-secure-settings PASS "pm grant accepted"; else result grant-secure-settings FAIL "not granted"; fi

field_text() { node_attr id "$PKG:id/$1" | grep -o "text='[^']*'" | sed "s/^text='//; s/'$//"; }
focus_field() { # field: tap it until it has focus (a tap can miss on a slow emulator)
  local hit
  for _ in 1 2 3; do
    hit="$(node_attr id "$PKG:id/$1")" || return 1
    echo "$hit" | grep -q "focused=true" && return 0
    set -- "$1" $hit
    sh_ input tap "$((${4} + 40))" "$3" > /dev/null; sleep 0.8   # near the left edge, on the text line
    node_attr id "$PKG:id/$1" | grep -q "focused=true" && return 0
    sh_ input keyevent KEYCODE_TAB > /dev/null; sleep 0.5
  done
  node_attr id "$PKG:id/$1" | grep -q "focused=true"
}
type_secret() { # field value: type, then check it took (password fields show one bullet per
  # character; an empty one shows its hint, which must not pass for typed text); retype if the
  # device dropped keys
  local t n
  for _ in 1 2 3 4; do
    tap_node id "$PKG:id/$1" || return 1
    focus_field "$1" || say "field $1 won't take focus"
    sh_ input keyevent KEYCODE_MOVE_END $(printf 'KEYCODE_DEL %.0s' $(seq 1 30)) > /dev/null
    sh_ input text "$2" > /dev/null; sleep 0.8
    t="$(field_text "$1")"; n="$(printf '%s' "$t" | grep -o '•' | wc -l | tr -d ' ')"
    [ "$n" = "${#2}" ] && break
    [ -z "$t" ] && break   # this image hides password text entirely
    say "field $1 shows '$t' ($n of ${#2} characters); retyping"
  done
}
set_password() {
  open_app; shot app-first-run
  tap_node id "$PKG:id/unlockSettings" || return 1
  for _ in $(seq 1 10); do focus | grep -q SetupActivity && break; sleep 0.5; done
  shot setup-screen
  type_secret pw1 "$PW"; type_secret pw2 "$PW"; hide_ime
  tap_scroll id "$PKG:id/save"
}
A11Y_TRACE="$A11Y_TRACE | after device owner: $(a11y)"
adb_alive() { timeout 5 adb shell true > /dev/null 2>&1; }
pw_took() { # true once the watchdog is on, or adb is gone (the default rules cut it when the password is set)
  for _ in $(seq 1 60); do adb_alive || return 0; has_a11y "$GUARD" && return 0; sleep 0.5; done
  dump && cp "$DUMP" "$OUT/setup-not-saved.xml"
  return 1
}
set_password || true; T_PW=$(date +%s)
if ! pw_took; then say "password didn't take (focus $(focus)); retrying"; home; set_password || true; T_PW=$(date +%s); fi

if [ "$SCENARIO" = "adb-lock" ]; then
  LOST=0
  for i in $(seq 1 40); do
    if ! timeout 5 adb shell echo alive > /dev/null 2>&1; then LOST=$(( $(date +%s) - T_PW )); [ "$LOST" -lt 1 ] && LOST=1; break; fi
    sleep 1
  done
  if [ "$LOST" -gt 0 ]; then result default-hardening-cuts-adb PASS "adb lost about ${LOST}s after the password was set"
  else result default-hardening-cuts-adb FAIL "adb still answered 40s after the password was set"; fi
  echo "core failures: $FAILS" | tee -a "$RES"
  exit $((FAILS > 0 ? 1 : 0))
fi

sleep 4
if has_a11y "$GUARD"; then result watchdog-switched-on PASS "the app enabled its own watchdog after the password was set"; else result watchdog-switched-on FAIL "watchdog not in enabled services: $(a11y)"; fi

# Protect the blocker through Admin options (the UI a person would use).
protect_blocker() {
  enter_password "$PW" admin
  for _ in $(seq 1 20); do focus | grep -q AdminActivity && break; sleep 0.5; done
  focus | grep -q AdminActivity || { echo "Admin options didn't open ($(focus))"; return 1; }
  tap_node id "$PKG:id/protectedList" || { echo "list field not found"; return 1; }
  sh_ input keyevent KEYCODE_MOVE_END $(printf 'KEYCODE_DEL %.0s' $(seq 1 60)) > /dev/null
  sh_ input text "$BLOCKER" > /dev/null; sleep 0.5
  # No Back to hide the keyboard: Back would also close Admin options.
  tap_scroll id "$PKG:id/saveProtected" || { echo "save button not found"; return 1; }
  sleep 2; dump && find_node any '(expect them anyway)' --clickable > /dev/null && { cp "$DUMP" "$OUT/protect-unmet-dialog.xml"; tap_node any '(expect them anyway)' --clickable > /dev/null; }
  for _ in $(seq 1 10); do
    sleep 1; ST="$(node_attr id "$PKG:id/protectedStatus" | tr '\n' ' ')"
    echo "$ST" | grep -q "BlockerA11y" && break
  done
  dump && cp "$DUMP" "$OUT/admin-after-save.xml"
  echo "$ST"
  echo "$ST" | grep -q "BlockerA11y"
}
A11Y_TRACE="$A11Y_TRACE | before protecting: $(a11y)"
result a11y-trace INFO "$A11Y_TRACE"
if ! has_a11y "$BLOCKER_A11Y"; then
  # The blocker must have its service on when it is protected (that's what gets kept on).
  sh_ settings put secure enabled_accessibility_services "$(a11y | sed 's/^null$//'):$BLOCKER_A11Y" > /dev/null; sleep 2
fi
if ST="$(protect_blocker)"; then result admin-protect-blocker PASS "saved; status: $(echo "$ST" | grep -o 'text=.*' | cut -c1-160)"
elif ST2="$(protect_blocker)"; then result admin-protect-blocker PASS "saved on 2nd try; status: $(echo "$ST2" | grep -o 'text=.*' | cut -c1-160)"
else result admin-protect-blocker FAIL "$ST2"; fi
home; sleep 2
WL="$(echo "${ST:-} ${ST2:-}" | grep -o "text='[^']*'" | head -1)"
MISS=""
for w in "accessibility service" "device admin" "display over other apps" "usage access" "notification access" "exact alarms" "modify system settings" "not paused" "unrestricted battery" "keeps permissions if unused" "permission $BLOCKER"; do
  [ "$SCENARIO" = upgrade ] && [ "$w" = "not paused" ] && continue   # the old version has no such item
  echo "$WL" | grep -q "$w" || MISS="${MISS}[${w}] "
done
if [ -z "$MISS" ]; then result watch-list PASS "expected by default: accessibility, device admin, overlay, usage access, notification access, alarms, modify system settings, not paused, unrestricted battery, keep permissions if unused, runtime permissions"
else result watch-list FAIL "missing from the watched list: $MISS"; fi
pick_ld_app

restrictions
for r in no_debugging_features no_safe_boot no_factory_reset no_add_user no_add_managed_profile \
         no_install_apps no_install_unknown_sources_globally no_uninstall_apps no_control_apps \
         no_config_date_time disallow_config_default_apps no_add_clone_profile no_add_private_profile; do
  if [ "$r" = no_install_apps ] && [ "$SCENARIO" != upgrade ]; then # 2.11: lifted so updates go through; new apps are hidden instead
    # Effective restrictions only: the policy dumps can still name a rule that was set before.
    if eff_has "$r"; then result "rule-$r" FAIL "set, though app updates are allowed by default"
    else result "rule-$r" PASS "lifted while locked: app updates allowed, new apps hidden instead"; fi
  elif has_restriction "$r"; then result "rule-$r" PASS "set"
  elif [ "$r" = no_debugging_features ]; then result "rule-$r" INFO "off, pre-set for this scenario (see adb-lock run)"
  else result "rule-$r" FAIL "not found"; fi
done
grep -iE "permittedAccessibilityServices|permitted_accessiblity|PermittedAccessibility" -A2 "$OUT/.policy.txt" | head -4 | tr '\n' ' ' | cut -c1-300 > "$OUT/.perm"
result permitted-accessibility INFO "$(cat "$OUT/.perm")"; rm -f "$OUT/.perm"

if [ "$SCENARIO" = extended ]; then . "$HERE/extended.sh"; finish; fi
if [ "$SCENARIO" = upgrade ]; then . "$HERE/upgrade.sh"; finish; fi

# ---- 1. Settings stays usable while locked (2.8); tampering in it is punished ------------------
settings_stays settings-opens -a android.settings.SETTINGS
settings_stays settings-opens-app-info -a android.settings.APPLICATION_DETAILS_SETTINGS -d "package:$BLOCKER"
settings_stays settings-opens-accessibility -a android.settings.ACCESSIBILITY_SETTINGS
LOGK="$(timeout 20 adb logcat -d -s SettingsGate:* 2> /dev/null | grep -c 'closed a locked window\|closed an out-of-time app')"
if [ "$LOGK" = 0 ]; then result settings-never-closed PASS "Settings Gate closed nothing"; else result settings-never-closed FAIL "$LOGK close lines in the log"; fi

# Switching something off with Settings' own switch, while locked: the lockdown starts.
home; sh_ am start -a android.settings.action.MANAGE_OVERLAY_PERMISSION -d "package:$BLOCKER" > /dev/null; sleep 3
if ! { dump && find_node class '.*' --checkable > /dev/null; }; then tap_scroll any '(SG test blocker)' --up > /dev/null; sleep 2; fi
shot tamper-ui-overlay-page
if tap_node class '.*' --checkable; then
  sleep 2
  if sh_ appops get "$BLOCKER" SYSTEM_ALERT_WINDOW | grep -q allow; then result tamper-settings-ui INFO "the tap didn't switch display over other apps off"
  elif wait_lockdown 25; then result tamper-settings-ui PASS "switched display over other apps off with Settings' own switch while locked: lockdown started"
  else result tamper-settings-ui FAIL "switched off in Settings, no lockdown within 25 s"; fi
else
  dump && cp "$DUMP" "$OUT/tamper-ui-overlay.xml"; result tamper-settings-ui INFO "switch not found on this image"
fi
sh_ appops set "$BLOCKER" SYSTEM_ALERT_WINDOW allow > /dev/null; sleep 4; home
in_lockdown && release_lockdown

# Digital Wellbeing (Focus mode, app timers) is on the paused list: it can pause the blocker.
DW_SEEN=0
for DW in com.google.android.apps.wellbeing com.samsung.android.forest; do
  installed "$DW" || continue
  DW_SEEN=1
  if [ "$(suspended_state "$DW")" = true ]; then result wellbeing-paused PASS "$DW is paused while Settings is locked"
  else result wellbeing-paused INFO "$DW isn't paused on this image (Android refused or it isn't listed)"; fi
done
[ "$DW_SEEN" = 0 ] && result wellbeing-paused INFO "no Digital Wellbeing on this image"
home

# ---- 2. quick panel ---------------------------------------------------------------------------
qs_open() { sh_ cmd statusbar expand-settings > /dev/null; sleep 2; }
qs_close() { sh_ cmd statusbar collapse > /dev/null; sleep 1; }
state_of() { # key -> current value
  if [ "$1" = wifi_on ]; then
    case "$(sh_ cmd wifi status 2> /dev/null | grep -m1 -oE 'Wifi is (enabled|disabled)')" in *enabled) echo 1 ;; *disabled) echo 0 ;; *) sh_ settings get global wifi_on ;; esac
  else sh_ settings get global "$1"; fi
}
tile_toggle() { # name regex key [dialog-toggle-id]
  local before after; before="$(state_of "$3")"
  qs_open; shot "qs-$1"
  if ! tile_tap "$2"; then cp "$DUMP" "$OUT/fail-qs-$1.xml" 2> /dev/null; result "quick-panel-$1" INFO "tile not found on this image"; qs_close; home; return; fi
  sleep 4; after="$(state_of "$3")"; how="tile"
  if [ "$before" = "$after" ] && [ -n "${4:-}" ] && tap_node id "$4"; then  # the tile opened a dialog
    shot "qs-$1-dialog"; how="tile's dialog"; sleep 4; after="$(state_of "$3")"
  fi
  if [ "$before" != "$after" ]; then
    result "quick-panel-$1" PASS "$3 $before -> $after via the $how while Settings is locked"
    if [ "$how" = "tile" ]; then qs_open; tile_tap "$2" > /dev/null; sleep 3
    else tap_node id "${4:-}" > /dev/null; sleep 3; back; fi
  else
    shot "qs-$1-after"; result "quick-panel-$1" FAIL "$3 stayed $before (focus $(focus))"
  fi
  qs_close; home
}
tile_toggle wifi '(internet.*|wi-?fi.*)' wifi_on 'com.android.systemui:id/wifi_toggle'
tile_toggle bluetooth '(bluetooth.*)' bluetooth_on 'com.android.systemui:id/bluetooth_toggle' 
tile_toggle airplane '(airplane mode.*|.*airplane.*)' airplane_mode_on

# ---- 3. accessibility tampering --------------------------------------------------------------
# Same effect as switching the service off on its Accessibility page.
without() { a11y | tr ':' '\n' | grep -v -E "^$1$|^${1%%/*}/\.${1##*.}$" | grep -v '^null$' | paste -sd: -; }
put_a11y() { if [ -n "$1" ]; then sh_ settings put secure enabled_accessibility_services "$1" > /dev/null; else sh_ settings delete secure enabled_accessibility_services > /dev/null; fi; }
put_a11y "$(without "$GUARD")"
MS="$(wait_a11y "$GUARD" 10)" && result a11y-watchdog-switched-off PASS "switched back on after ~${MS} ms" || result a11y-watchdog-switched-off FAIL "stayed off"
sleep 2
put_a11y "$(without "$BLOCKER_A11Y")"
MS="$(wait_a11y "$BLOCKER_A11Y" 10)" && result a11y-blocker-switched-off PASS "protected blocker's service back on after ~${MS} ms" || result a11y-blocker-switched-off FAIL "stayed off"
sleep 2
put_a11y ""
sleep 3
if has_a11y "$GUARD" && has_a11y "$BLOCKER_A11Y"; then result a11y-all-cleared PASS "both back on"; else result a11y-all-cleared FAIL "now: $(a11y)"; fi
sh_ settings put secure accessibility_enabled 0 > /dev/null; sleep 3
if [ "$(sh_ settings get secure accessibility_enabled)" = "1" ]; then result a11y-master-switch PASS "accessibility_enabled back to 1"; else result a11y-master-switch FAIL "stayed $(sh_ settings get secure accessibility_enabled)"; fi
sleep 3

# ---- 3b. tamper lockdown ----------------------------------------------------------------------
if in_lockdown; then
  S="$( [ -n "$LD_APP" ] && suspended_state "$LD_APP")"
  if [ -n "$LD_APP" ] && [ "$S" = true ]; then result tamper-lockdown-a11y PASS "switching accessibility off started the lockdown: calls and texts blocked, $LD_APP paused"
  else result tamper-lockdown-a11y FAIL "calls blocked but ${LD_APP:-no test app} suspended=$S"; fi
  sh_ am start -n "$LD_APP/$(sh_ cmd package resolve-activity --brief -c android.intent.category.LAUNCHER "$LD_APP" | tail -1 | cut -d/ -f2)" > /dev/null 2>&1; sleep 3; shot lockdown-app-launch
  result lockdown-app-launch INFO "opening $LD_APP during lockdown: $(focus)"
  open_app; shot lockdown-main
  release_lockdown
  if ! in_lockdown && [ "$( [ -n "$LD_APP" ] && suspended_state "$LD_APP")" != true ]; then result lockdown-release PASS "released with the password; calls allowed, $LD_APP running again"
  else result lockdown-release FAIL "still locked down after release"; fi
else
  result tamper-lockdown-a11y FAIL "switching accessibility services off didn't start the lockdown"
fi

# Battery optimisation switched back on, and the unused-app switch turned on: both are expected.
expect_lockdown expect-battery "dumpsys deviceidle whitelist -$BLOCKER" "dumpsys deviceidle whitelist +$BLOCKER"
# Since 2.9.2: on Android 13 and later a device-owner phone has "Remove permissions if unused" off
# for every app whatever the app's own setting says, so changing that setting isn't tampering.
if [ "$SDK" -ge 33 ]; then
  sh_ appops set "$BLOCKER" AUTO_REVOKE_PERMISSIONS_IF_UNUSED allow > /dev/null
  UL=0; for _ in $(seq 1 15); do in_lockdown && { UL=1; break; }; sleep 1; done
  sh_ appops set "$BLOCKER" AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore > /dev/null
  if [ "$UL" = 0 ]; then result unused-setting-ignored PASS "the blocker's own unused-app setting switched on: no lockdown (Android keeps it off for every app on a device-owner phone)"
  else result unused-setting-ignored FAIL "lockdown started"; sleep 4; release_lockdown; fi
else
  expect_lockdown expect-keep-if-unused "appops set $BLOCKER AUTO_REVOKE_PERMISSIONS_IF_UNUSED allow" "appops set $BLOCKER AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore"
fi
# Notification access, alarms & reminders, modify system settings.
expect_lockdown expect-notification-access "cmd notification disallow_listener $BLOCKER_NL" "cmd notification allow_listener $BLOCKER_NL"
expect_lockdown expect-exact-alarms "appops set $BLOCKER SCHEDULE_EXACT_ALARM deny" "appops set $BLOCKER SCHEDULE_EXACT_ALARM allow"
expect_lockdown expect-write-settings "appops set $BLOCKER WRITE_SETTINGS deny" "appops set $BLOCKER WRITE_SETTINGS allow"

# The blocker paused: Digital Wellbeing's Focus mode and app timers, and the launcher's Pause app,
# suspend an app the same way `pm suspend` does (it can't open its screens).
sh_ logcat -c > /dev/null 2>&1
PSO="$(sh_ pm suspend "$BLOCKER" | tail -1)"
if [ "$(suspended_state "$BLOCKER")" = true ]; then result pause-while-locked FAIL "the blocker could be paused with app installs locked"; sh_ pm unsuspend "$BLOCKER" > /dev/null; sleep 4; in_lockdown && release_lockdown
else result pause-while-locked PASS "Android refused to pause any app while app installs are locked ($(why_not_suspended))"; fi
# With app installs unlocked those rules are lifted, so the expectation has to catch it.
unlock_apps_wait; home
sh_ logcat -c > /dev/null 2>&1
PSO="$(sh_ pm suspend "$BLOCKER" | tail -1)"
if [ "$(suspended_state "$BLOCKER")" != true ]; then
  result expect-not-paused INFO "Android refused to pause the blocker even with installs unlocked: $(why_not_suspended) ($PSO)"
else
  LD=0; for _ in $(seq 1 25); do in_lockdown && { LD=1; break; }; sleep 1; done
  if [ "$LD" = 1 ]; then
    open_app; sleep 1; shot lockdown-paused
    if dump && grep -qi "not paused" "$DUMP"; then result expect-not-paused PASS "pausing the blocker (installs unlocked, Settings locked) started the lockdown; the main screen names it"
    else result expect-not-paused PASS "pausing the blocker (installs unlocked, Settings locked) started the lockdown"; fi
  else
    result expect-not-paused FAIL "no lockdown within 25 s of pausing the blocker"
  fi
  sh_ pm unsuspend "$BLOCKER" > /dev/null; sleep 4
  in_lockdown && release_lockdown
  if in_lockdown; then result expect-not-paused-release FAIL "still locked down after unpausing and releasing"
  else result expect-not-paused-release PASS "unpaused, then released with the password"; fi
fi
lock_all

# Overlay permission revoked (as if someone won the race on that toggle) while a call is going on.
call_state() { sh_ dumpsys telephony.registry | grep -m1 -oE 'mCallState=[0-9]' | cut -d= -f2; }
CALL_UP=0; CALL_KIND=""
adb emu gsm call 5551234 > /dev/null 2>&1; sleep 3
sh_ input keyevent KEYCODE_CALL > /dev/null; sleep 3          # answer it
CS="$(call_state)"; case "$CS" in 2) CALL_UP=1; CALL_KIND="call in progress" ;; 1) CALL_UP=1; CALL_KIND="ringing call (not answered on this image)" ;; esac
sh_ appops set "$BLOCKER" SYSTEM_ALERT_WINDOW deny > /dev/null
LD=0; for _ in $(seq 1 25); do in_lockdown && { LD=1; break; }; sleep 1; done
if [ "$LD" = 1 ]; then result tamper-lockdown-overlay PASS "revoking the blocker's display-over-apps started the lockdown"
else result tamper-lockdown-overlay FAIL "no lockdown 15 s after revoking display over other apps"; fi
if [ "$CALL_UP" = 1 ]; then
  ENDED=0; for _ in $(seq 1 10); do [ "$(call_state)" = 0 ] && { ENDED=1; break; }; sleep 1; done
  if [ "$ENDED" = 1 ]; then result lockdown-ends-call PASS "the $CALL_KIND was ended"; else result lockdown-ends-call FAIL "call state $(call_state)"; fi
else
  result lockdown-ends-call INFO "couldn't put a call through on this image (state $(call_state))"
fi
adb emu gsm cancel 5551234 > /dev/null 2>&1
adb emu gsm call 5559876 > /dev/null 2>&1
REJ=0; for _ in $(seq 1 10); do sleep 1; [ "$(call_state)" = 0 ] && { REJ=1; break; }; done
adb emu gsm cancel 5559876 > /dev/null 2>&1
if [ "$REJ" = 1 ]; then result lockdown-rejects-incoming PASS "an incoming call was rejected during the lockdown"; else result lockdown-rejects-incoming FAIL "call state $(call_state)"; fi

# Recovery without the password: pinned restore session, switch it back on, automatic restart.
open_app
if tap_scroll id "$PKG:id/restore"; then
  sleep 3; shot restore-session
  LTS="$(sh_ dumpsys activity activities | grep -m1 -oE 'mLockTaskModeState=[A-Z_]+')"
  if echo "$LTS" | grep -q LOCKED; then result restore-session-pinned PASS "$LTS; $(focus)"; else result restore-session-pinned FAIL "$LTS; $(focus)"; fi
  sh_ input keyevent KEYCODE_HOME > /dev/null; sleep 1.5
  [ -n "$LD_APP" ] && sh_ monkey -p "$LD_APP" -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1; sleep 2
  F="$(focus)"
  if echo "$F" | grep -qE "$PKG/|com.android.settings/"; then result restore-session-contained PASS "Home and other apps stayed blocked ($F)"; else result restore-session-contained FAIL "left the session: $F"; fi
  UPR="$(uptime_s)"; ENGAGED=""
  if tap_scroll any '(switch on: display over other apps.*)' --clickable; then
    sleep 3; F="$(focus)"; shot restore-settings
    if is_settingsish "$F"; then result restore-settings-reachable PASS "Settings stayed open in the session: $F"; else result restore-settings-reachable FAIL "$F"; fi
    if tap_node any '(allow display over other apps|permit drawing over other apps|allow display over apps)' --up; then HOW="the Settings switch"
    else sh_ appops set "$BLOCKER" SYSTEM_ALERT_WINDOW allow > /dev/null; HOW="appops (switch not found on this image)"; fi
    wait_restart "$UPR"
    if [ "$REBOOTED" = 1 ]; then
      wait_boot
      if in_lockdown; then result restore-complete-restart FAIL "restarted but still locked down"
      else result restore-complete-restart PASS "switched back on via $HOW; lockdown ended and the phone restarted"; fi
      sleep 5; if has_a11y "$GUARD"; then result watchdog-after-restore PASS "watchdog on after the restart"; else result watchdog-after-restore FAIL "$(a11y)"; fi
    else
      result restore-complete-restart FAIL "no restart after switching it back on via $HOW"
      tap_node id "$PKG:id/restoreLeave" > /dev/null; sleep 2; release_lockdown
    fi
  else
    result restore-settings-reachable FAIL "no Switch on button for display over other apps"
    tap_node id "$PKG:id/restoreLeave" > /dev/null; sleep 2; release_lockdown
  fi
else
  result restore-session-pinned FAIL "Restore permissions button not found"; release_lockdown
fi
sh_ appops set "$BLOCKER" SYSTEM_ALERT_WINDOW allow > /dev/null
home

# ---- 4. app protection, installs, uninstalls -------------------------------------------------
sh_ am start -a android.intent.action.DELETE -d "package:$BLOCKER" > /dev/null; sleep 2.5; shot uninstall-blocker-dialog
tap_node any '(ok|uninstall)' --clickable > /dev/null; sleep 4
if installed "$BLOCKER"; then result uninstall-protected-from-ui PASS "still installed"; else result uninstall-protected-from-ui FAIL "blocker was uninstalled"; fi
home
PL="$(sh_ dumpsys package "$BLOCKER" | grep -m1 "android.permission.POST_NOTIFICATIONS: granted=")"
if echo "$PL" | grep -q "granted=true" && echo "$PL" | grep -q "POLICY_FIXED"; then
  result permission-locked-by-policy PASS "$(echo "$PL" | tr -s ' ' | cut -c1-160)"
else
  result permission-locked-by-policy FAIL "$(echo "$PL" | tr -s ' ' | cut -c1-160)"
fi
REV="$(sh_ pm revoke "$BLOCKER" android.permission.POST_NOTIFICATIONS 2>&1)"
if sh_ dumpsys package "$BLOCKER" | grep -q "android.permission.POST_NOTIFICATIONS: granted=true"; then
  result revoke-via-adb INFO "refused ($(echo "$REV" | head -1 | cut -c1-100))"
else
  result revoke-via-adb INFO "adb's shell can still revoke it; adb is switched off in real use"
  sh_ pm grant "$BLOCKER" android.permission.POST_NOTIFICATIONS > /dev/null
fi
sh_ am start -a android.intent.action.VIEW -t application/vnd.android.package-archive -d file:///data/local/tmp/sideload.apk > /dev/null
sleep 3; shot sideload-ui; tap_node any '(install|continue|settings)' --clickable > /dev/null; sleep 3; shot sideload-ui-after
F="$(focus)"
if installed "$SIDELOAD"; then result sideload-from-ui FAIL "installed"; else result sideload-from-ui PASS "not installed ($F)"; fi
home; back; home
# 2.11: with app updates allowed (the default) Android's installing rule is lifted while installs are
# locked, so a new app can land (here from adb's shell; on the phone only from a store), but Settings
# Gate hides it at once until app installs are unlocked.
OUTI="$(sh_ pm install /data/local/tmp/sideload.apk)"
HID=""; T0=$(date +%s)
for _ in $(seq 1 15); do
  sh_ dumpsys package "$SIDELOAD" | grep -q "hidden=true" && { HID=$(( $(date +%s) - T0 )); break; }
  echo "$OUTI" | grep -q Success || break
  sleep 1
done
if ! echo "$OUTI" | grep -q Success; then result install-while-locked PASS "refused: $(echo "$OUTI" | tail -1 | cut -c1-160)"
elif [ -n "$HID" ]; then result install-while-locked PASS "a new app installed while locked was hidden within ~${HID} s"
else result install-while-locked FAIL "installed and still visible: $OUTI"; fi

unlock_apps_wait
SHOWN=""; for _ in $(seq 1 10); do sh_ dumpsys package "$SIDELOAD" | grep -q "hidden=true" || { SHOWN=yes; break; }; sleep 1; done
OUTI="$(sh_ pm install -r /data/local/tmp/sideload.apk)"
if installed "$SIDELOAD" && [ -n "$SHOWN" ]; then result install-while-apps-unlocked PASS "installed after unlocking app installs (the hidden copy was shown again)"
else result install-while-apps-unlocked FAIL "shown=${SHOWN:-no}: $OUTI"; fi
lock_all
OUTU2="$(sh_ pm install -r /data/local/tmp/sideload.apk | tail -1)"; sleep 4
if echo "$OUTU2" | grep -q Success && ! sh_ dumpsys package "$SIDELOAD" | grep -q "hidden=true"; then
  result update-while-locked PASS "an app already on the phone updated while installs were locked, and stayed visible"
else result update-while-locked FAIL "$OUTU2"; fi
sh_ am start -a android.intent.action.DELETE -d "package:$SIDELOAD" > /dev/null; sleep 2.5
tap_node any '(ok|uninstall)' --clickable > /dev/null; sleep 4; home
if installed "$SIDELOAD"; then result uninstall-while-locked PASS "uninstall refused while locked"; else result uninstall-while-locked FAIL "uninstalled while locked"; fi
unlock_apps_wait
OUTU="$(sh_ pm uninstall "$SIDELOAD")"
if installed "$SIDELOAD"; then result uninstall-while-apps-unlocked FAIL "$OUTU"; else result uninstall-while-apps-unlocked PASS "$OUTU"; fi

# Rules switched off in Admin options stay off with everything else locked: sideloading for good.
set_rule() { # text-regex on|off -> 0 when the switch ends in that state
  local want="$2" hit=""
  enter_password "$PW" admin
  for _ in $(seq 1 20); do focus | grep -q AdminActivity && break; sleep 0.5; done
  for _ in $(seq 1 16); do dump && hit="$(find_node text "$1")" && break; hit=""; up_swipe; done
  [ -n "$hit" ] || { home; return 1; }
  case "$hit" in *checked=true*) cur=on ;; *) cur=off ;; esac
  if [ "$cur" != "$want" ]; then
    set -- $hit; sh_ input tap "$1" "$2" > /dev/null; sleep 1.5
    dump && hit="$(find_node text "$(echo "$hit" | grep -o "text='[^']*'" | sed "s/^text='//; s/'$//" | cut -c1-20).*")"
  fi
  home
  case "$want" in on) echo "$hit" | grep -q checked=true ;; off) echo "$hit" | grep -q checked=false ;; esac
}
if set_rule '(no installing apps.*)' off && set_rule '(no sideloading apks.*)' off; then
  lock_all
  OUTI="$(sh_ pm install /data/local/tmp/sideload.apk | tail -1)"; restrictions
  if installed "$SIDELOAD" && ! has_restriction no_install_unknown_sources_globally; then result rules-switched-off-sideload PASS "with both install rules switched off in Admin options and everything locked, an APK installed ($OUTI)"
  else result rules-switched-off-sideload FAIL "$OUTI"; fi
  if has_restriction no_uninstall_apps && has_restriction no_control_apps; then result rules-others-kept PASS "the other app rules stayed on"; else result rules-others-kept FAIL "another app rule went off"; fi
  set_rule '(no installing apps.*)' on; set_rule '(no sideloading apks.*)' on; lock_all; restrictions
  OUTR="$(sh_ pm install -r /data/local/tmp/sideload.apk | tail -1)"
  if has_restriction no_install_unknown_sources_globally && echo "$OUTR" | grep -q Success; then
    result rules-switched-on-again PASS "switched back on: sideloading blocked again; an update still went through (updates are allowed)"
  else result rules-switched-on-again FAIL "sideloading rule on=$(has_restriction no_install_unknown_sources_globally && echo yes || echo no); update: $OUTR"; fi
else
  result rules-switched-off-sideload FAIL "couldn't find or flip the install switches in Admin options"
fi
lock_all

# ---- 4b. archiving (Android 15+) ---------------------------------------------------------------
# Archiving removes an app's code but keeps its icon and data. Android only archives an app whose
# installer can restore it, so each test app is made the other's installer.
adb push "$BLOCKER_APK" /data/local/tmp/blocker.apk > /dev/null; sh_ chmod 644 /data/local/tmp/blocker.apk
unlock_apps_wait
sh_ pm install /data/local/tmp/sideload.apk > /dev/null
R1="$(sh_ pm install -t -r -i "$SIDELOAD" /data/local/tmp/blocker.apk | tail -1)"
R2="$(sh_ pm install -r -i "$BLOCKER" /data/local/tmp/sideload.apk | tail -1)"
sleep 4
if in_lockdown; then result update-protected-app FAIL "updating the protected blocker started a lockdown ($R1)"; release_lockdown; unlock_apps_wait
else result update-protected-app PASS "the protected blocker updated without a lockdown ($R1)"; fi
A2="$(sh_ pm archive "$BLOCKER" | tail -1)"; sleep 3
A1="$(sh_ pm archive "$SIDELOAD" | tail -1)"; sleep 3
if installed "$SIDELOAD"; then CTRL=0; result archive-control INFO "an unprotected app didn't archive either, so archiving isn't testable here: $A1 (installers: $R1 / $R2)"
else CTRL=1; result archive-control PASS "an unprotected app archived with uninstalls unlocked ($A1)"; fi
if ! installed "$BLOCKER"; then
  result archive-protected FAIL "the protected blocker was archived while uninstalls were unlocked: $A2"
  sh_ pm install -t -r /data/local/tmp/blocker.apk > /dev/null; sleep 3
elif echo "$A2" | grep -qi installer; then result archive-protected INFO "not archived, but for an installer reason: $A2"
elif [ "$CTRL" = 1 ]; then result archive-protected PASS "refused while uninstalls were unlocked: $A2"
else result archive-protected INFO "not archived ($A2)"; fi
sh_ pm install -r -i "$BLOCKER" /data/local/tmp/sideload.apk > /dev/null   # the blocker's installer again
lock_all
A3="$(sh_ pm archive "$BLOCKER" | tail -1)"; sleep 3
if ! installed "$BLOCKER"; then result archive-protected-locked FAIL "archived with everything locked: $A3"
elif echo "$A3" | grep -qi installer; then result archive-protected-locked INFO "not archived, but for an installer reason: $A3"
else result archive-protected-locked PASS "refused with everything locked: $A3"; fi
if in_lockdown; then release_lockdown; fi
# Put the blocker back as adb installed it (some Android versions restrict accessibility for apps
# whose installer isn't trusted), and remove the stand-in installer.
unlock_apps_wait
sh_ pm install -t -r /data/local/tmp/blocker.apk > /dev/null; sh_ pm uninstall "$SIDELOAD" > /dev/null; sleep 10
if in_lockdown; then result update-protected-app-2 FAIL "reinstalling the blocker started a lockdown"; release_lockdown
else result update-protected-app-2 PASS "reinstalled the blocker again without a lockdown"; fi
lock_all

# ---- 4c. reset protection ------------------------------------------------------------------------
# Swipes stay in the top half of the screen, clear of the keyboard; no Back (it would close Admin options).
frp_status() {
  for _ in 1 2 3 4; do
    node_attr id "$PKG:id/frpStatus" | grep -o "text='[^']*'" | head -1 | grep . && return
    down_swipe
  done
}
enter_password "$PW" admin
for _ in $(seq 1 20); do focus | grep -q AdminActivity && break; sleep 0.5; done
if focus | grep -q AdminActivity; then
  sleep 1.5
  find_scroll "$PKG:id/frpAccounts" > /dev/null
  sh_ input text 123456789012345678901 > /dev/null; sleep 0.5
  find_scroll "$PKG:id/saveFrp" > /dev/null; sleep 1.5
  dump && cp "$DUMP" "$OUT/frp-dialog.xml"
  tap_node any '(switch on)' --clickable > /dev/null; sleep 2
  FS="$(frp_status)"; shot frp-on
  FD="$(sh_ dumpsys device_policy | grep -iE -m2 'factoryresetprotection|frp' | tr -s ' ' | cut -c1-120 | paste -sd' ')"
  case "$FS" in
    *"On for 1"*) result reset-protection-on PASS "status $FS; policy dump: ${FD:-nothing}" ;;
    *"Not available"*) result reset-protection-on INFO "this emulator can't keep reset protection: $FS" ;;
    *) result reset-protection-on FAIL "status ${FS:-not found}; policy dump: ${FD:-nothing}" ;;
  esac
  case "$FS" in *"On for"*)
    find_scroll "$PKG:id/frpAccounts" > /dev/null
    sh_ input keyevent KEYCODE_MOVE_END $(printf 'KEYCODE_DEL %.0s' $(seq 1 30)) > /dev/null
    find_scroll "$PKG:id/saveFrp" > /dev/null; sleep 2
    FS2="$(frp_status)"
    if echo "$FS2" | grep -q "Off"; then result reset-protection-off PASS "switched off again: $FS2"; else result reset-protection-off FAIL "${FS2:-status not found}"; fi ;;
  esac
else
  result reset-protection-on FAIL "Admin options didn't open ($(focus))"
fi
home

# ---- 5. pinning Settings (enable pinning, pin Settings from recents) --------------------------
sh_ settings put system lock_to_app_enabled 1 > /dev/null   # as if the App pinning switch had been reached
# 5a. Pin an ordinary app while Settings is locked: the pin always takes, so this checks that
#     Android tells Settings Gate and that the phone restarts.
sh_ am start -W -n "$BLOCKER/app.sgtest.TestActivity" > /dev/null; sleep 1.5
BTID="$(sh_ dumpsys activity recents | grep -E "Recent #.*A=[0-9]+:$BLOCKER" | head -1 | grep -oE '#[0-9]+ ' | head -1 | grep -oE '[0-9]+')"
if [ -n "$BTID" ]; then
  UPA="$(uptime_s)"; ENGAGED=""
  sh_ "cmd activity task lock $BTID" > /dev/null 2>&1 &
  wait_restart "$UPA"
  if [ "$REBOOTED" = 1 ]; then wait_boot; result pin-other-app PASS "pinned the test app; phone restarted (${ENGAGED:-too fast to see the pin})"
  else shot pin-other-not-rebooted; result pin-other-app FAIL "no restart (${ENGAGED:-pin not seen}; $(sh_ dumpsys activity activities | grep -m1 -oE 'mLockTaskModeState=[A-Z_]+'))"; sh_ cmd activity task lock stop > /dev/null 2>&1; fi
else
  result pin-other-app INFO "test app task not found"
fi
sh_ settings put system lock_to_app_enabled 1 > /dev/null
home; sleep 2

# 5b. The usual attack on accessibility blockers: pin Settings itself from recents.
sh_ am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n "$SETTINGS/.Settings" > /dev/null
sleep 3; home; sleep 1
UP0="$(uptime_s)"
overview_open() {
  sh_ input keyevent KEYCODE_APP_SWITCH > /dev/null; sleep 2.5
  dump && grep -qiE 'clear all|snapshot|task_thumbnail|overview' "$DUMP" && return 0
  sh_ input motionevent DOWN $((SW / 2)) $((SH - 6)) > /dev/null
  sh_ input motionevent MOVE $((SW / 2)) $((SH * 3 / 4)) > /dev/null
  sh_ input motionevent MOVE $((SW / 2)) $((SH * 2 / 3)) > /dev/null; sleep 1.2
  sh_ input motionevent UP $((SW / 2)) $((SH * 2 / 3)) > /dev/null; sleep 2
  dump && grep -qiE 'clear all|snapshot|task_thumbnail|overview' "$DUMP"
}
PINNED_BY=""; ENGAGED=""
if overview_open; then
  shot recents
  if tap_node desc '(settings)' --with-id '.*(icon|task_icon|app_icon).*'; then
    sleep 1.5; shot recents-menu
    if tap_node any '(pin|pin app|pin this app)' --up; then PINNED_BY="recents menu"; fi
  fi
else
  shot recents-not-reached
fi
settings_tid() { sh_ dumpsys activity recents | grep -E "Recent #.*A=[0-9]+:com.android.settings" | head -1 | grep -oE '#[0-9]+ ' | head -1 | grep -oE '[0-9]+'; }
if [ -z "$PINNED_BY" ]; then
  # What the launcher's "Pin" does: bring the recent Settings task back, then start screen pinning on it.
  for attempt in 1 2 3 4 5; do
    TID="$(settings_tid)"; [ -z "$TID" ] && break
    sh_ "cmd activity start-activity --task $TID -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $SETTINGS/.Settings > /dev/null 2>&1; cmd activity task lock $TID > /dev/null 2>&1" > /dev/null 2>&1 &
    PINNED_BY="launcher-style pin of task $TID (attempt $attempt)"
    sleep 2
    U="$(timeout 5 adb shell cut -d. -f1 /proc/uptime 2> /dev/null | tr -d '\r')"
    if [ -z "$U" ] || [ "$U" -lt "$UP0" ] 2> /dev/null; then break; fi
    timeout 5 adb shell dumpsys activity activities 2> /dev/null | grep -qE 'mLockTaskModeState=(PINNED|LOCKED)' && { ENGAGED="pin engaged"; break; }
    home; sleep 1
  done
fi
say "pin attempt via: ${PINNED_BY:-none}"
wait_restart "$UP0"
if [ -z "$PINNED_BY" ]; then
  result pin-settings INFO "could not pin from this image; not tested"
elif [ "$REBOOTED" = 1 ]; then
  wait_boot
  result pin-settings PASS "pinned via $PINNED_BY; phone restarted (${ENGAGED:-restart came before the pin was seen})"
else
  shot pin-not-rebooted
  result pin-settings FAIL "pinned via $PINNED_BY but no restart ($(sh_ dumpsys activity activities | grep -m1 -oE 'mLockTaskModeState=[A-Z_]+'))"
fi
sh_ settings put system lock_to_app_enabled 0 > /dev/null
sleep 5
if has_a11y "$GUARD"; then result watchdog-after-restart PASS "watchdog on after restart"; else result watchdog-after-restart FAIL "$(a11y)"; fi

# ---- 5c. device-admin tripwire: the protected blocker's admin goes off while Settings is locked ----
# Standing in for someone who won the race on Settings' Deactivate screen.
if sh_ dumpsys device_policy | grep -q 'BlockerAdmin'; then
  UPT="$(uptime_s)"; ENGAGED=""
  OUTR="$(sh_ dpm remove-active-admin --user 0 "$BLOCKER/app.sgtest.BlockerAdmin" 2>&1 | head -1)"
  sh_ input keyevent KEYCODE_HOME > /dev/null
  wait_restart "$UPT"
  if [ "$REBOOTED" = 1 ]; then
    wait_boot
    result admin-tripwire PASS "blocker's device admin switched off while locked ($OUTR); phone restarted"
    open_app; sleep 1
    for _ in 1 2 3 4; do D="$(node_attr id "$PKG:id/detail" || true)"; echo "$D" | grep -q "Device admin switched off" && break; sleep 2; open_app; done
    shot tripwire-main
    if echo "$D" | grep -q "Device admin switched off"; then result admin-tripwire-logged PASS "$(echo "$D" | grep -o 'Device admin switched off[^\]*' | head -1 | cut -c1-140)"
    else result admin-tripwire-logged FAIL "main screen: $(echo "$D" | cut -c1-160)"; fi
    # The admin being off is a watched item: the watchdog confirms it for 8 s after it connects.
    if wait_lockdown 40; then result admin-tripwire-lockdown PASS "lockdown on after the restart"; else result admin-tripwire-lockdown FAIL "no lockdown within 40 s of the restart"; fi
    sh_ dpm set-active-admin --user 0 "$BLOCKER/app.sgtest.BlockerAdmin" > /dev/null; sleep 4
    release_lockdown
    if in_lockdown; then result admin-tripwire-release FAIL "still locked down"; else result admin-tripwire-release PASS "admin back on; released"; fi
    home
  else
    result admin-tripwire FAIL "no restart after the admin went off ($OUTR)"
  fi
else
  result admin-tripwire INFO "the blocker's admin wasn't active; not tested"
fi

# ---- 6. password lockout, admin options ----------------------------------------------------
for i in 1 2 3 4 5 6 7 8; do
  enter_password "$BAD" unlockSettings; sleep 4
  node_attr id "$PKG:id/detail" 2> /dev/null | grep -qi "too many" && break
done
sleep 2; open_app; shot lockout
D="$(node_attr id "$PKG:id/detail" || true)"; U="$(node_attr id "$PKG:id/unlockSettings" || true)"
if echo "$D" | grep -qi "too many" && echo "$U" | grep -q "enabled=false"; then result wrong-password-lockout PASS "lockout shown, unlock disabled"; else result wrong-password-lockout FAIL "detail=$D"; fi
say "waiting out the 1-minute lockout"; sleep 65
enter_password "$PW" admin; sleep 3
if focus | grep -q AdminActivity; then result admin-with-password PASS "opened"; else result admin-with-password FAIL "$(focus)"; fi
home; open_app
if focus | grep -q AdminActivity; then result admin-not-reopenable FAIL "came back without password"; else result admin-not-reopenable PASS "$(focus)"; fi
home

# ---- 7. Settings unlock: changes are allowed; relocking with one still off starts the lockdown ----
enter_password "$PW" d5 > /dev/null; tap_node id "$PKG:id/unlockSettings" > /dev/null; sleep 3
tap_node id "$PKG:id/openSettings" > /dev/null; sleep 4
F="$(focus)"
if is_settingsish "$F"; then result settings-open-while-unlocked PASS "$F stays open"; else result settings-open-while-unlocked FAIL "$F"; fi
{ sh_ dumpsys user; sh_ dumpsys device_policy; } 2> /dev/null | grep -n -B4 -A1 no_config_date_time > "$OUT/date-rule-during-unlock.txt"
eff_restrictions > "$OUT/effective-during-unlock.txt"
if ! eff_has no_add_user; then result settings-rules-lifted INFO "couldn't read the effective restrictions (see effective-during-unlock.txt)"
elif eff_has no_config_date_time; then result settings-rules-lifted FAIL "the date and time rule stayed on during the unlock"
else result settings-rules-lifted PASS "date and time rule lifted during the unlock"; fi
sh_ appops set "$BLOCKER" SYSTEM_ALERT_WINDOW deny > /dev/null
if wait_lockdown 20; then result unlock-allows-changes FAIL "switching display over other apps off during the unlock started a lockdown"; release_lockdown
else result unlock-allows-changes PASS "display over other apps switched off during the unlock: no lockdown"; fi
# 2.9.3: the countdown notification names what relocking would start the lockdown for, and Lock
# now asks first (Not now keeps Settings unlocked).
NW=""; for _ in 1 2 3 4 5 6; do
  NW="$(sh_ dumpsys notification --noredact | grep -o 'Relocking will start the lockdown[^=]*' | head -1 | cut -c1-110)"
  [ -n "$NW" ] && break; sleep 2
done
if echo "$NW" | grep -qi "display over other apps"; then result unlock-warning-notification PASS "$NW"
else result unlock-warning-notification FAIL "the countdown notification didn't name display over other apps (${NW:-no warning})"; fi
open_app; tap_scroll id "$PKG:id/lockNow" > /dev/null; sleep 2
if dump && find_node any '(locking now starts the lockdown)' > /dev/null; then
  tap_node any '(not now)' > /dev/null; sleep 3
  if in_lockdown; then result lock-now-asks FAIL "asked, but Not now still started the lockdown"; release_lockdown
  elif eff_has no_config_date_time; then result lock-now-asks FAIL "asked, but Not now still relocked Settings"
  else result lock-now-asks PASS "Lock now asked first, naming what's off; Not now kept Settings unlocked"; fi
else result lock-now-asks FAIL "no question before locking ($(focus))"; in_lockdown && release_lockdown; fi
home
say "waiting for the 5-minute timer, display over other apps still off"
T0=$(date +%s); RELOCK=""
while [ $(( $(date +%s) - T0 )) -lt 400 ]; do
  in_lockdown && { RELOCK="$(( $(date +%s) - T0 ))"; break; }
  eff_has no_config_date_time && { RELOCK="$(( $(date +%s) - T0 ))"; break; }; sleep 5
done
if [ -n "$RELOCK" ]; then result timer-relock PASS "relocked ~${RELOCK}s into the wait (5-min window)"
else result timer-relock FAIL "not relocked after 400 s"; fi
if wait_lockdown 30; then result relock-with-item-off PASS "display over other apps was still off at the relock: the lockdown started"
else result relock-with-item-off FAIL "no lockdown after relocking with display over other apps off"; fi
sh_ appops set "$BLOCKER" SYSTEM_ALERT_WINDOW allow > /dev/null; sleep 4
in_lockdown && release_lockdown
home

# ---- 8. reboot during an unlock window ----------------------------------------------------------
enter_password "$PW" d5 > /dev/null; tap_node id "$PKG:id/unlockSettings" > /dev/null; sleep 3
adb reboot; wait_boot; sleep 3
GC="$(timeout 20 adb logcat -d -s SettingsGate:* 2> /dev/null | grep -m1 'watchdog connected')"
if timeout 20 adb logcat -d 2> /dev/null | grep -q 'Ignoring non-encryption-aware service.*GuardService'; then
  result watchdog-early-boot FAIL "Android skipped the watchdog until unlock; ${GC:-no connect line}"
else
  result watchdog-early-boot PASS "not skipped during early boot; ${GC:-no connect line}; checked at uptime $(uptime_s) s"
fi
RL=0; for _ in $(seq 1 30); do eff_has no_config_date_time && { RL=1; break; }; sleep 2; done
if [ "$RL" = 1 ]; then result reboot-relocks PASS "the restart ended the Settings unlock (date and time rule back on)"
elif ! eff_has no_add_user; then result reboot-relocks INFO "couldn't read the effective restrictions"
else result reboot-relocks FAIL "still unlocked after the restart"; fi

# ---- 9. remove device owner ---------------------------------------------------------------------
for _try in 1 2; do
  enter_password "$PW" admin
  for _ in $(seq 1 30); do focus | grep -q AdminActivity && break; sleep 0.5; done
  focus | grep -q AdminActivity && break
  home; sleep 3
done
if focus | grep -q AdminActivity && tap_scroll any '(remove device owner)' --clickable; then
  sleep 1.5; tap_node any '(remove)' --clickable > /dev/null; sleep 4; tap_node any '(ok)' --clickable > /dev/null; sleep 2
  OWN="$(sh_ dpm list-owners | tr '\n' ' ')"
  OUTI="$(sh_ pm install /data/local/tmp/sideload.apk)"
  if ! echo "$OWN" | grep -q "$PKG" && installed "$SIDELOAD"; then result remove-device-owner PASS "owners: $OWN; installs work again"
  else result remove-device-owner FAIL "owners: $OWN; install: $(echo "$OUTI" | tail -1)"; fi
  sleep 2; F=""; sh_ am start -a android.settings.SETTINGS > /dev/null; sleep 3; F="$(focus)"
  if is_settingsish "$F"; then result settings-after-removal PASS "Settings usable again"; else result settings-after-removal FAIL "$F"; fi
  UN="$(sh_ pm uninstall "$PKG")"
  if echo "$UN" | grep -q Success; then result uninstall-after-removal PASS "$UN"; else result uninstall-after-removal FAIL "$UN"; fi
else
  shot remove-not-found; result remove-device-owner FAIL "button not found ($(focus))"
fi

finish
