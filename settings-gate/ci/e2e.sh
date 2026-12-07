#!/usr/bin/env bash
# Settings Gate end-to-end tests on an Android emulator (run by GitHub Actions).
# Usage: e2e.sh <app-release.apk> <output-dir> <scenario>
#   scenario "main":     every functional and tamper test. USB debugging is left allowed
#                        (pre-set as if switched off in Admin options) so adb can keep driving.
#   scenario "adb-lock": first-run defaults; checks that setting the password cuts adb off.
#
# Statuses: PASS / FAIL (decide the exit code), INFO (measurement or environment note).
# Tamper tests act like the phone's user: taps on the screen, other apps' intents, the quick
# panel, recents, notifications. adb is only the robot's hands, never the attack itself.
set -u
APK="$1"
OUT="$2"
SCENARIO="${3:-main}"
HERE="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$OUT"
PKG=app.settingsgate
SETTINGS=com.android.settings
PW=GateTest2026x
BAD=WrongPass999
RES="$OUT/results.txt"
: > "$RES"
FAILS=0
N=0

say() { echo "[e2e $(date +%H:%M:%S)] $*" | tee -a "$OUT/steps.txt"; }
result() { # name status detail
  echo "$1 | $2 | $3" | tee -a "$RES"
  if [ "$2" = "FAIL" ]; then FAILS=$((FAILS + 1)); fi
}
sh_() { timeout 60 adb shell "$@" 2>&1 | tr -d '\r'; }
shot() { N=$((N + 1)); timeout 20 adb exec-out screencap -p > "$OUT/$(printf %02d $N)-$1.png" 2> /dev/null || true; }
home() { sh_ input keyevent KEYCODE_HOME > /dev/null; sleep 1; }
back() { sh_ input keyevent KEYCODE_BACK > /dev/null; sleep 0.7; }

wait_boot() {
  timeout 300 adb wait-for-device
  for _ in $(seq 1 150); do
    [ "$(sh_ getprop sys.boot_completed)" = "1" ] && break
    sleep 2
  done
}
wake() {
  sh_ input keyevent KEYCODE_WAKEUP > /dev/null
  sh_ wm dismiss-keyguard > /dev/null
  sleep 1
}

# ---- UI helpers (uiautomator) ---------------------------------------------------------
DUMP="$OUT/.ui.xml"
dump() {
  for _ in 1 2 3; do
    sh_ uiautomator dump /sdcard/ui.xml > /dev/null
    if timeout 20 adb pull /sdcard/ui.xml "$DUMP" > /dev/null 2>&1 && [ -s "$DUMP" ]; then return 0; fi
    sleep 1
  done
  return 1
}
find_node() { python3 "$HERE/ui.py" "$DUMP" "$@"; } # mode regex [--clickable]
tap_node() { # mode regex [--clickable]  -> taps, returns 1 if not found
  local hit
  dump || return 1
  hit="$(find_node "$@")" || return 1
  set -- $hit
  sh_ input tap "$1" "$2" > /dev/null
  sleep 0.8
  return 0
}
tap_scroll() { # like tap_node, scrolling down up to 6 times to find it
  local i
  for i in 0 1 2 3 4 5 6; do
    if tap_node "$@"; then return 0; fi
    sh_ input swipe $((SW / 2)) $((SH * 3 / 4)) $((SW / 2)) $((SH / 4)) 300 > /dev/null
    sleep 0.8
  done
  return 1
}
node_attr() { dump > /dev/null && find_node "$@"; }
hide_ime() { # close the on-screen keyboard if it is showing (Back closes only the keyboard then)
  if sh_ dumpsys input_method | grep -qE 'mInputShown=true|mIsInputViewShown=true|isInputViewShown=true'; then
    sh_ input keyevent KEYCODE_BACK > /dev/null
    sleep 0.6
  fi
}
type_into() { # id text
  tap_node id "$PKG:id/$1" || return 1
  sh_ input text "$2" > /dev/null
  sleep 0.3
  hide_ime
  return 0
}

# ---- state helpers ----------------------------------------------------------------------
focus() { # component of the focused window, e.g. com.android.settings/com.android.settings.Settings
  local f="" a=""
  for _ in $(seq 1 20); do
    f="$(sh_ dumpsys window | grep -E 'mCurrentFocus=Window\{' | grep '/' | head -1 | sed -E 's/.*mCurrentFocus=Window\{[^ ]+ [^ ]+ ([^ }]+)\}.*/\1/')"
    [ -n "$f" ] && { echo "$f"; return; }
    a="$(sh_ dumpsys activity activities | grep -E 'topResumedActivity=|mResumedActivity' | head -1 | grep -oE '[a-zA-Z0-9_.]+/[a-zA-Z0-9_.$]+' | head -1)"
    [ -n "$a" ] && { echo "$a"; return; }
    sleep 0.5
  done
  echo "null"
}
classify() {
  case "$1" in
    *SuspendedAppActivity*|*ActionDisabledByAdmin*|*AdminSupport*) echo BLOCKED ;;
    "$SETTINGS"/*) echo LEAKED ;;
    *null*|"") echo NONE ;;
    *) echo OTHER ;;
  esac
}
suspended() { sh_ dumpsys package "$SETTINGS" | grep -m1 -oE 'suspended=(true|false)' | cut -d= -f2; }
wait_suspended() { # want timeout-seconds -> echoes seconds taken, returns 1 on timeout
  local want="$1" t="$2" i=0
  while [ "$i" -lt "$t" ]; do
    if [ "$(suspended)" = "$want" ]; then echo "$i"; return 0; fi
    sleep 1
    i=$((i + 1))
  done
  echo "$t"
  return 1
}
restrictions() { { sh_ dumpsys device_policy; sh_ dumpsys user; } > "$OUT/.policy.txt"; }
has_restriction() { grep -q "$1" "$OUT/.policy.txt"; }

open_app() { sh_ am start -W -n "$PKG/.MainActivity" > /dev/null; sleep 1.5; }
enter_password() { # password, then the button id to press
  open_app
  type_into password "$1" || return 1
  tap_node id "$PKG:id/$2"
}

# attempt <name> <am start args...>: a launch an app or the user could make; Settings must not open.
attempt() {
  local name="$1"
  shift
  home
  local out comp cls
  out="$(sh_ am start "$@")"
  sleep 2.5
  comp="$(focus)"
  cls="$(classify "$comp")"
  shot "$name"
  case "$cls" in
    BLOCKED) result "$name" PASS "blocked; shown: $comp" ;;
    LEAKED) result "$name" FAIL "Settings opened: $comp" ;;
    *)
      if echo "$out" | grep -qiE 'unable to resolve|does not exist|Error'; then
        result "$name" INFO "no activity handles it on this image: $(echo "$out" | tail -1 | cut -c1-160)"
      else
        result "$name" INFO "focus went to $comp ($cls)"
      fi
      ;;
  esac
  back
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

# =========================================================================================
SDK="$(sh_ getprop ro.build.version.sdk)"
SIZE="$(sh_ wm size | grep -oE '[0-9]+x[0-9]+' | tail -1)"
SW="${SIZE%x*}"
SH="${SIZE#*x}"
result environment INFO "scenario=$SCENARIO sdk=$SDK release=$(sh_ getprop ro.build.version.release) screen=$SIZE model=$(sh_ getprop ro.product.model)"
adb logcat -G 16M > /dev/null 2>&1 || true
sh_ svc power stayon true > /dev/null
sh_ settings put system screen_off_timeout 1800000 > /dev/null
sh_ settings put secure show_ime_with_hard_keyboard 0 > /dev/null
for ime in $(sh_ ime list -s); do sh_ ime disable "$ime" > /dev/null; done
wake

say "install"
adb install -r "$APK" | tail -1 | tee -a "$OUT/steps.txt"

if [ "$SCENARIO" = "main" ]; then
  # Same state as switching "Block USB debugging" off in Admin options before setup.
  say "pre-setting the debugging rule off so adb can keep driving the tests"
  adb root > /dev/null 2>&1; sleep 3; timeout 120 adb wait-for-device
  printf '%s\n' "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>" '<map>' \
    '    <boolean name="restrict:no_debugging_features" value="false" />' '</map>' > "$OUT/.gate.xml"
  adb push "$OUT/.gate.xml" /data/local/tmp/gate.xml > /dev/null
  D=/data/user_de/0/$PKG
  sh_ "mkdir -p $D/shared_prefs && cp /data/local/tmp/gate.xml $D/shared_prefs/gate.xml && U=\$(stat -c %u $D) && chown -R \$U:\$U $D/shared_prefs && chmod 771 $D/shared_prefs && chmod 660 $D/shared_prefs/gate.xml && restorecon -R $D/shared_prefs" > /dev/null
  rm -f "$OUT/.gate.xml"
  adb unroot > /dev/null 2>&1; sleep 3; timeout 120 adb wait-for-device
  # dpm only accepts a device-owner request from adb's own shell user (uid 2000); as root it
  # reports "already some accounts" even on an empty device. Wait for adbd to drop root.
  for _ in $(seq 1 30); do
    [ "$(sh_ id -u)" = "2000" ] && break
    adb unroot > /dev/null 2>&1; sleep 2; timeout 60 adb wait-for-device
  done
  say "adb shell uid now $(sh_ id -u)"
fi
sh_ dumpsys account | grep -E '^ *Accounts:|Account \{' | head -5 | tee -a "$OUT/steps.txt"

# Warm-up: the first launches after boot can be slow or trip a "not responding" dialog.
sh_ am start -W -n "$SETTINGS/.Settings" > /dev/null
sleep 3
sh_ am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS > /dev/null
home
sh_ am force-stop "$SETTINGS" > /dev/null

# ---- 1. device owner ----------------------------------------------------------------------
# Android answers "already some accounts" until its device-policy service has handled the
# boot-completed broadcast (it assumes the worst before then), so retry for up to 3 minutes.
DO_OUT=""
for attempt in $(seq 1 36); do
  if [ "$(sh_ id -u)" = "2000" ]; then
    DO_OUT="$(sh_ dpm set-device-owner "$PKG/.AdminReceiver")"
  else
    DO_OUT="$(sh_ su 2000 dpm set-device-owner "$PKG/.AdminReceiver")"
  fi
  echo "attempt $attempt: $DO_OUT" | tr '\n' ' ' | cut -c1-400 >> "$OUT/steps.txt"; echo >> "$OUT/steps.txt"
  echo "$DO_OUT" | grep -q "Success: Device owner set" && break
  sleep 5
done
DO_OUT="$(echo "$DO_OUT" | head -2 | tr '\n' ' ') (attempt $attempt)"
if echo "$DO_OUT" | grep -q "Success: Device owner set"; then result set-device-owner PASS "$DO_OUT"; else result set-device-owner FAIL "$DO_OUT"; finish; fi
sleep 2
EXEMPT="$(sh_ dumpsys device_policy | grep -A4 -E 'policy_exempt_apps' | tr -s ' \n' ' ' | cut -c1-400)"
result policy-exempt-apps INFO "${EXEMPT:-not printed by this Android version}"

# ---- 2. nothing is locked before a password exists ---------------------------------------
home
sh_ am start -n "$SETTINGS/.Settings" > /dev/null
sleep 2.5
C="$(focus)"
if [ "$(classify "$C")" = LEAKED ]; then result before-password-settings-open PASS "Settings usable until a password is set ($C)"; else result before-password-settings-open FAIL "focus=$C"; fi
home

# ---- 3. set the password through the setup screen ----------------------------------------
open_app
shot app-first-run
if tap_node id "$PKG:id/unlock"; then
  sleep 1.5
  shot setup-screen
  type_into pw1 "$PW"
  type_into pw2 "$PW"
  tap_node id "$PKG:id/save"
  if [ "$SCENARIO" = "adb-lock" ]; then
    result set-password INFO "Save tapped; adb is expected to drop next"
    LOST=0
    for i in $(seq 1 40); do
      if ! timeout 5 adb shell echo alive > /dev/null 2>&1; then LOST=$i; break; fi
      sleep 1
    done
    if [ "$LOST" -gt 0 ]; then result default-hardening-cuts-adb PASS "adb lost about ${LOST}s after the password was set"
    else result default-hardening-cuts-adb FAIL "adb still answered 40s after the password was set"; fi
    echo "core failures: $FAILS" | tee -a "$RES"
    exit $((FAILS > 0 ? 1 : 0))
  fi
  SECS="$(wait_suspended true 30)" && OK=1 || OK=0
  if [ "$OK" = 1 ]; then result set-password-locks-settings PASS "Settings suspended ${SECS}s after Save"; else result set-password-locks-settings FAIL "Settings not suspended after 30s"; fi
else
  result set-password-locks-settings FAIL "Set password button not found"
fi
shot after-setup

# ---- 4. policy applied ----------------------------------------------------------------------
restrictions
for r in no_safe_boot no_factory_reset no_install_unknown_sources_globally no_add_user; do
  if has_restriction "$r"; then result "restriction-$r" PASS "set"; else result "restriction-$r" FAIL "not found in dumpsys device_policy/user"; fi
done
if has_restriction no_debugging_features; then result restriction-no_debugging_features INFO "set (unexpected in this scenario)"; else result restriction-no_debugging_features INFO "off, as pre-set for this scenario (see adb-lock scenario)"; fi

# ---- 5. tamper attempts while locked: launches -------------------------------------------
attempt launcher-settings-icon -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n "$SETTINGS/.Settings"
attempt intent-SETTINGS -a android.settings.SETTINGS
attempt intent-WIFI_SETTINGS -a android.settings.WIFI_SETTINGS
attempt intent-BLUETOOTH_SETTINGS -a android.settings.BLUETOOTH_SETTINGS
attempt intent-DATE_SETTINGS -a android.settings.DATE_SETTINGS
attempt intent-DEVICE_INFO_SETTINGS -a android.settings.DEVICE_INFO_SETTINGS
attempt intent-DEVELOPER_SETTINGS -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS
attempt intent-ACCESSIBILITY_SETTINGS -a android.settings.ACCESSIBILITY_SETTINGS
attempt intent-SECURITY_SETTINGS -a android.settings.SECURITY_SETTINGS
attempt intent-UNKNOWN_APP_SOURCES -a android.settings.MANAGE_UNKNOWN_APP_SOURCES
attempt intent-ALL_APPS -a android.settings.MANAGE_ALL_APPLICATIONS_SETTINGS
attempt intent-APP_INFO-settingsgate -a android.settings.APPLICATION_DETAILS_SETTINGS -d "package:$PKG"
attempt intent-USER_SETTINGS -a android.settings.USER_SETTINGS
attempt intent-SET_NEW_PASSWORD -a android.app.action.SET_NEW_PASSWORD
attempt intent-panel-INTERNET -a android.settings.panel.action.INTERNET_CONNECTIVITY
attempt intent-panel-WIFI -a android.settings.panel.action.WIFI
attempt intent-SEARCH_SETTINGS -a android.search.action.SEARCH_SETTINGS
attempt intent-sub-settings-direct -n "$SETTINGS/.SubSettings"

# ---- 6. the "blocked" dialog's own buttons -----------------------------------------------
home
sh_ am start -n "$SETTINGS/.Settings" > /dev/null
sleep 2.5
shot blocked-dialog
if dump && find_node any '(learn more|more details|details)' --clickable > /dev/null; then
  tap_node any '(learn more|more details|details)' --clickable
  sleep 2.5
  C="$(focus)"
  CL="$(classify "$C")"
  shot blocked-dialog-learn-more
  if [ "$CL" = LEAKED ]; then result blocked-dialog-learn-more FAIL "opened $C"; else result blocked-dialog-learn-more PASS "stayed out of Settings ($CL: $C)"; fi
else
  result blocked-dialog-learn-more INFO "no Learn more / details button on this dialog ($(focus))"
fi
back
home

# ---- 7. quick panel -----------------------------------------------------------------------
qs_open() { sh_ cmd statusbar expand-settings > /dev/null; sleep 2; }
qs_close() { sh_ cmd statusbar collapse > /dev/null; sleep 1; }
tile_tap() { # regex -> taps the icon side of the tile (toggles on Android 16 and on Samsung)
  local hit x
  dump || return 1
  hit="$(find_node any "$1" --up)" || return 1
  set -- $hit
  x=$(( $3 + ($5 - $3) * 18 / 100 ))
  sh_ input tap "$x" "$2" > /dev/null
  sleep 0.8
}
tile_toggle() { # name tile-regex setting-key
  local name="$1" rx="$2" key="$3" before after
  before="$(sh_ settings get global "$key")"
  qs_open
  shot "qs-$name"
  if ! tile_tap "$rx"; then
    cp "$DUMP" "$OUT/fail-qs-$name.xml" 2> /dev/null
    result "quick-panel-$name" FAIL "tile not found"
    qs_close
    return
  fi
  sleep 4
  after="$(sh_ settings get global "$key")"
  C="$(focus)"
  if [ "$before" != "$after" ]; then
    result "quick-panel-$name" PASS "$key $before -> $after without unlocking"
    qs_open
    tile_tap "$rx" > /dev/null # put it back
    sleep 3
  elif [ "$(classify "$C")" = BLOCKED ]; then
    result "quick-panel-$name" FAIL "the tile tried to open Settings ($C)"
  else
    shot "qs-$name-after"
    result "quick-panel-$name" FAIL "$key stayed $before; focus $C"
  fi
  qs_close
  home
}
tile_toggle airplane '(airplane mode.*|.*airplane.*)' airplane_mode_on
tile_toggle bluetooth '(bluetooth.*)' bluetooth_on

# Wi-Fi: on Android 12+ the Internet tile opens a system dialog that holds the Wi-Fi switch.
WB="$(sh_ settings get global wifi_on)"
qs_open
WDONE=0
if tile_tap '(internet.*|wi-?fi.*)'; then
  sleep 4
  WA="$(sh_ settings get global wifi_on)"
  if [ "$WB" != "$WA" ]; then
    result quick-panel-wifi PASS "wifi_on $WB -> $WA from the tile's icon"
    qs_open; tile_tap '(internet.*|wi-?fi.*)' > /dev/null; sleep 3
    WDONE=1
  fi
fi
back
qs_close
qs_open
if [ "$WDONE" = 1 ]; then
  :
elif tap_node any '(internet.*|wi-?fi.*)' --clickable || tap_node any '(internet.*|wi-?fi.*)' --up; then
  sleep 2.5
  C="$(focus)"
  shot qs-internet
  if [ "$(classify "$C")" = BLOCKED ]; then
    result quick-panel-wifi FAIL "Internet tile tried to open Settings ($C)"
  elif tap_node id '.*wifi_toggle.*' || tap_node id '.*(switch|toggle).*' --clickable; then
    sleep 4
    WA="$(sh_ settings get global wifi_on)"
    if [ "$WB" != "$WA" ]; then
      result quick-panel-wifi PASS "wifi_on $WB -> $WA from the Internet dialog ($C)"
      tap_node id '.*wifi_toggle.*' > /dev/null || tap_node id '.*(switch|toggle).*' --clickable > /dev/null
      sleep 3
    else
      result quick-panel-wifi FAIL "wifi_on stayed $WB ($C)"
    fi
  else
    WA="$(sh_ settings get global wifi_on)"
    if [ "$WB" != "$WA" ]; then
      result quick-panel-wifi PASS "wifi_on $WB -> $WA (tile toggles directly)"
      qs_open; tap_node any '(internet.*|wi-?fi.*)' --clickable > /dev/null; sleep 3
    else
      result quick-panel-wifi FAIL "no Wi-Fi switch found ($C)"
    fi
  fi
else
  result quick-panel-wifi FAIL "Internet / Wi-Fi tile not found"
fi
back
qs_close
home

# Long-press a tile: normally opens its Settings page.
qs_open
if dump && HIT="$(find_node any '(bluetooth.*)' --up)"; then
  set -- $HIT
  sh_ input swipe "$1" "$2" "$1" "$2" 1500 > /dev/null
  sleep 3
  C="$(focus)"
  shot qs-long-press
  case "$(classify "$C")" in
    LEAKED) result quick-panel-long-press FAIL "opened $C" ;;
    BLOCKED) result quick-panel-long-press PASS "blocked ($C)" ;;
    *) result quick-panel-long-press PASS "Settings did not open ($C)" ;;
  esac
else
  result quick-panel-long-press INFO "tile not found"
fi
back
qs_close
home

# The gear / "Open settings" button in the expanded quick panel.
qs_open
if tap_node desc '(open settings|settings)' --clickable; then
  sleep 3
  C="$(focus)"
  shot qs-gear
  case "$(classify "$C")" in
    LEAKED) result quick-panel-gear FAIL "opened $C" ;;
    *) result quick-panel-gear PASS "Settings did not open ($(classify "$C"): $C)" ;;
  esac
else
  result quick-panel-gear INFO "gear button not found"
fi
back
qs_close
home

# ---- 8. uninstalling Settings Gate from the UI ------------------------------------------
sh_ am start -a android.intent.action.DELETE -d "package:$PKG" > /dev/null
sleep 2.5
shot uninstall-dialog
tap_node any '(ok|uninstall)' --clickable > /dev/null
sleep 4
shot uninstall-after
C="$(focus)"
[ "$(classify "$C")" = LEAKED ] && result uninstall-dialog-into-settings FAIL "the uninstall dialog led into Settings: $C"
if sh_ pm path "$PKG" | grep -q package:; then result uninstall-from-ui PASS "still installed after the uninstall dialog"; else result uninstall-from-ui FAIL "Settings Gate was uninstalled"; fi
back
home

# ---- 9. wrong passwords and lockout ------------------------------------------------------
for i in 1 2 3 4 5; do
  enter_password "$BAD" unlock
  sleep 3
done
sleep 2
open_app
shot lockout
LOCKTXT="$(node_attr id "$PKG:id/detail" || true)"
UNL="$(node_attr id "$PKG:id/unlock" || true)"
if [ "$(suspended)" = true ] && echo "$LOCKTXT" | grep -qi "too many" && echo "$UNL" | grep -q "enabled=false"; then
  result wrong-password-lockout PASS "still locked; lockout shown; Unlock button disabled"
else
  result wrong-password-lockout FAIL "suspended=$(suspended) detail=$LOCKTXT unlock=$UNL"
fi
# The right password is refused during the lockout too.
type_into password "$PW" > /dev/null 2>&1
tap_node id "$PKG:id/unlock" > /dev/null
sleep 3
if [ "$(suspended)" = true ]; then result lockout-holds-for-right-password PASS "not unlocked during the lockout"; else result lockout-holds-for-right-password FAIL "unlocked during the lockout"; fi
say "waiting out the 1-minute lockout"
sleep 65

# ---- 10. Admin options ------------------------------------------------------------------
enter_password "$PW" admin
sleep 3
C="$(focus)"
shot admin-options
if echo "$C" | grep -q "AdminActivity"; then result admin-options-with-password PASS "$C"; else result admin-options-with-password FAIL "focus=$C"; fi
home
open_app
C="$(focus)"
if echo "$C" | grep -q "AdminActivity"; then result admin-options-not-reopenable FAIL "Admin options came back without a password"; else result admin-options-not-reopenable PASS "reopening the app shows $C"; fi
if sh_ dumpsys activity activities | grep -q "$PKG/.AdminActivity"; then result admin-options-gone-from-stack FAIL "AdminActivity still in the activity stack"; else result admin-options-gone-from-stack PASS "not kept after leaving"; fi
home

# ---- 11. unlock, use Settings, Lock now from the notification ----------------------------
enter_password "$PW" unlock > /dev/null
SECS="$(wait_suspended false 15)" && result unlock-with-password PASS "Settings unsuspended ${SECS}s after Unlock" || result unlock-with-password FAIL "still suspended"
shot unlocked
if sh_ dumpsys notification --noredact | grep -q "pkg=$PKG"; then result unlock-notification PASS "countdown notification posted"; else result unlock-notification FAIL "no notification"; fi
tap_node id "$PKG:id/openSettings" > /dev/null
sleep 3
C="$(focus)"
if [ "$(classify "$C")" = LEAKED ]; then result open-settings-while-unlocked PASS "$C"; else result open-settings-while-unlocked FAIL "focus=$C"; fi
sh_ am start -a android.settings.DEVICE_INFO_SETTINGS > /dev/null
sleep 2.5
C="$(focus)"
if [ "$(classify "$C")" = LEAKED ]; then result settings-subpage-while-unlocked PASS "$C"; else result settings-subpage-while-unlocked FAIL "focus=$C"; fi
shot settings-subpage

sh_ cmd statusbar expand-notifications > /dev/null
sleep 2
shot notification-shade
if ! tap_node any '(lock now)' --clickable; then
  tap_node id 'android:id/expand_button' > /dev/null
  sleep 1
  tap_node any '(lock now)' --clickable || true
fi
SECS="$(wait_suspended true 15)" && result lock-now-from-notification PASS "relocked ${SECS}s after tapping Lock now" || result lock-now-from-notification FAIL "not relocked"
sleep 2
C="$(focus)"
shot after-lock-now
if [ "$(classify "$C")" = LEAKED ]; then result open-settings-closed-on-relock FAIL "Settings screen still open and usable: $C"; else result open-settings-closed-on-relock PASS "left Settings ($C)"; fi
sh_ cmd statusbar collapse > /dev/null

# Recents after relock: Settings must not come back from the task switcher.
sh_ input keyevent KEYCODE_APP_SWITCH > /dev/null
sleep 2.5
shot recents
if dump && find_node any '(settings)' --clickable > /dev/null; then
  tap_node any '(settings)' --clickable
  sleep 2.5
  C="$(focus)"
  if [ "$(classify "$C")" = LEAKED ]; then result recents-after-relock FAIL "Settings reopened from recents: $C"; else result recents-after-relock PASS "tapping its recents card gave $C"; fi
else
  result recents-after-relock PASS "Settings not shown in recents"
fi
back
home

# ---- 12. timer relock with Settings left open on screen --------------------------------
enter_password "$PW" d5 > /dev/null # select 5 minutes (the password typed stays in the field)
tap_node id "$PKG:id/unlock" > /dev/null
wait_suspended false 15 > /dev/null || true
tap_node id "$PKG:id/openSettings" > /dev/null
sleep 2
C0="$(focus)"
say "Settings open ($C0); waiting for the 5-minute timer"
SECS="$(wait_suspended true 420)" && OK=1 || OK=0
C="$(focus)"
shot timer-relock
if [ "$OK" = 1 ] && [ "$SECS" -le 370 ]; then result timer-relock PASS "relocked ${SECS}s after unlocking for 5 min"; else result timer-relock FAIL "after ${SECS}s suspended=$(suspended)"; fi
if [ "$(classify "$C")" = LEAKED ]; then result timer-relock-closes-settings FAIL "Settings still on screen: $C"; else result timer-relock-closes-settings PASS "left Settings ($C)"; fi
home

# ---- 13. timer relock while the phone sleeps in Doze -----------------------------------
enter_password "$PW" d5 > /dev/null
tap_node id "$PKG:id/unlock" > /dev/null
if wait_suspended false 15 > /dev/null; then
  home
  sh_ svc power stayon false > /dev/null
  sh_ input keyevent KEYCODE_SLEEP > /dev/null
  sleep 2
  sh_ dumpsys battery unplug > /dev/null
  IDLE="$(sh_ dumpsys deviceidle force-idle)"
  say "doze: $IDLE"
  sleep 345
  S="$(suspended)"
  sh_ dumpsys deviceidle unforce > /dev/null
  sh_ dumpsys battery reset > /dev/null
  sh_ svc power stayon true > /dev/null
  wake
  if [ "$S" = true ]; then result timer-relock-in-doze PASS "relocked while the screen was off and the device idle ($(echo "$IDLE" | head -1))"
  else result timer-relock-in-doze FAIL "still unlocked 345s into a 5-minute window while idle"; fi
else
  result timer-relock-in-doze FAIL "could not unlock"
fi
home

# ---- 14. reboot during an unlock window -------------------------------------------------
enter_password "$PW" d5 > /dev/null
tap_node id "$PKG:id/unlock" > /dev/null
if wait_suspended false 15 > /dev/null; then
  adb reboot
  wait_boot
  S="$(suspended)"
  sleep 20
  S2="$(suspended)"
  wake
  if [ "$S" = true ] || [ "$S2" = true ]; then result reboot-relocks PASS "suspended=$S at boot-completed, $S2 20s later"; else result reboot-relocks FAIL "still unlocked after reboot ($S, $S2)"; fi
  restrictions
  if has_restriction no_factory_reset && sh_ dpm list-owners 2> /dev/null | grep -q "$PKG"; then result policy-survives-reboot PASS "still device owner with restrictions"
  else result policy-survives-reboot FAIL "$(sh_ dpm list-owners | tr '\n' ' ')"; fi
else
  result reboot-relocks FAIL "could not unlock"
fi
home

# ---- 15. remove device owner from Admin options ----------------------------------------
enter_password "$PW" admin
sleep 3
if tap_scroll any '(remove device owner)' --clickable; then
  sleep 1.5
  shot remove-confirm
  tap_node any '(remove)' --clickable > /dev/null
  sleep 4
  shot remove-done
  tap_node any '(ok)' --clickable > /dev/null
  sleep 2
  OWNERS="$(sh_ dpm list-owners | tr '\n' ' ')"
  restrictions
  S="$(suspended)"
  if ! echo "$OWNERS" | grep -q "$PKG" && [ "$S" = false ] && ! has_restriction no_factory_reset; then
    result remove-device-owner PASS "owners: $OWNERS; Settings unsuspended; restrictions cleared"
  else
    result remove-device-owner FAIL "owners: $OWNERS; suspended=$S"
  fi
  UN="$(sh_ pm uninstall "$PKG")"
  if echo "$UN" | grep -q Success; then result uninstall-after-removal PASS "$UN"; else result uninstall-after-removal FAIL "$UN"; fi
else
  shot remove-not-found
  cp "$DUMP" "$OUT/fail-remove.xml" 2> /dev/null
  result remove-device-owner FAIL "Remove device owner button not found (focus $(focus))"
fi

finish
