#!/usr/bin/env bash
# End-to-end tests on an Android emulator (run by GitHub Actions).
# Usage: e2e.sh <app-debug.apk> <output-dir>
#
# Core tests (PASS/FAIL, decide the exit code):
#   service connects, device admin activates, pop-ups get closed, a dialog is left alone,
#   the app's own taps get through its touch blocker.
# Measurements (BLOCKED / LEAKED / INCONCLUSIVE, informational):
#   whether user taps and navigation (3-button and gesture) get through the overlay and the touchscreen filter.
set -u
APK="$1"
OUT="$2"
mkdir -p "$OUT"
PKG=dev.wittle.popupcloser
TAG=PopupCloser
RES="$OUT/results.txt"
: > "$RES"
FAILS=0

say() { echo "[e2e] $*" | tee -a "$OUT/steps.txt"; }
result() { # name status detail
  echo "$1 | $2 | $3" | tee -a "$RES"
  if [ "$2" = "FAIL" ]; then FAILS=$((FAILS + 1)); fi
}
sh_() { adb shell "$@" 2>&1 | tr -d '\r'; }
applog() { adb logcat -d -v brief -s "$TAG:*" 2>/dev/null | tr -d '\r'; }
MK=""
mark() { MK="MARK-$RANDOM-$SECONDS"; adb shell log -p i -t "$TAG" "$MK"; sleep 0.3; }
since() { applog | awk -v m="$MK" 'found{print} index($0,m){found=1}'; }
wait_since() { # pattern timeout-seconds
  local pat="$1" t="${2:-15}" i=0
  while [ "$i" -lt $((t * 2)) ]; do
    if since | grep -qE "$pat"; then return 0; fi
    sleep 0.5
    i=$((i + 1))
  done
  return 1
}
brief() { since | grep -E "$1" | sed 's/^[^:]*: //' | tr '\n' ' ' | cut -c1-900; }
dbg() { sh_ am broadcast -n "$PKG/.DebugReceiver" "$@" > /dev/null; sleep 0.4; }
shot() { adb exec-out screencap -p > "$OUT/$1.png" 2> /dev/null || true; }
wait_boot() {
  adb wait-for-device
  for _ in $(seq 1 150); do
    [ "$(sh_ getprop sys.boot_completed)" = "1" ] && break
    sleep 2
  done
  sleep 8
}
finish() {
  say "collecting logs"
  adb logcat -d -v threadtime > "$OUT/logcat-full.txt" 2> /dev/null || true
  applog > "$OUT/app-log.txt"
  adb logcat -d -v brief -s "${TAG}Dump:D" 2> /dev/null | tr -d '\r' > "$OUT/dumps.txt" || true
  sh_ dumpsys window windows > "$OUT/dumpsys-windows.txt" || true
  echo "core failures: $FAILS" | tee -a "$RES"
  exit $((FAILS > 0 ? 1 : 0))
}

SDK="$(sh_ getprop ro.build.version.sdk)"
SIZE="$(sh_ wm size | grep -oE '[0-9]+x[0-9]+' | tail -1)"
SW="${SIZE%x*}"
SH="${SIZE#*x}"
say "SDK=$SDK screen=${SW}x${SH} release=$(sh_ getprop ro.build.version.release)"
result environment INFO "sdk=$SDK screen=${SW}x${SH} device=$(sh_ getprop ro.product.model)"

adb logcat -G 16M > /dev/null 2>&1 || true
adb install -r "$APK" | tee -a "$OUT/steps.txt"
sh_ settings put global enable_freeform_support 1
sh_ settings put global force_resizable_activities 1
sh_ settings put global development_settings_enabled 1
adb root > /dev/null 2>&1; sleep 3; adb wait-for-device
# The Android 15 emulator only gives phones freeform windows with desktop windowing switched on
# (on 16 the same switch makes the test window full screen, so it is 15 only).
if [ "$SDK" = 35 ]; then
  sh_ setprop persist.wm.debug.desktop_mode true > /dev/null
  sh_ setprop persist.wm.debug.desktop_mode_enforce_device_restrictions false > /dev/null
fi
say "rebooting so freeform support takes effect"
adb reboot
wait_boot
adb root > /dev/null 2>&1; sleep 3; adb wait-for-device; wait_boot
sh_ cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.threebutton > /dev/null
sleep 3
adb logcat -G 16M > /dev/null 2>&1 || true
adb logcat -c

# ------------------------------------------------------------------ setup
mark
sh_ settings put secure enabled_accessibility_services "$PKG/$PKG.PopupCloserService"
sh_ settings put secure accessibility_enabled 1
if wait_since "service connected" 40; then
  result service-connects PASS "$(brief 'service connected')"
else
  result service-connects FAIL "accessibility service never connected"
  finish
fi
ADMIN_OUT="$(sh_ dpm set-active-admin --user 0 "$PKG/.AdminReceiver")"
if echo "$ADMIN_OUT" | grep -q "Success"; then result device-admin PASS "$ADMIN_OUT"; else result device-admin FAIL "$ADMIN_OUT"; fi
sleep 1

# Android <= 13 opens `--windowingMode 5` tasks as big as the display; shrink them into a real floating window.
resize_freeform() {
  [ "$SDK" -le 33 ] || return 0
  sleep 1.5
  local tid
  tid="$(sh_ dumpsys activity activities | grep -oE 'Task\{[0-9a-f]+ #[0-9]+ visible=true type=standard mode=freeform' | head -1 | grep -oE '#[0-9]+' | tr -d '#')"
  [ -n "$tid" ] || return 0
  local out
  out="$(sh_ am task resize "$tid" "$((SW / 8))" "$((SH / 4))" "$((SW * 7 / 8))" "$((SH * 3 / 4))")"
  if echo "$out" | grep -qiE "error|exception|usage"; then
    sh_ am task resize "$tid" "$((SW / 8)),$((SH / 4)),$((SW * 7 / 8)),$((SH * 3 / 4))" > /dev/null
  fi
}

# ------------------------------------------------------------------ closing
close_test() { # name label-for-wait start-args...
  local name="$1" waitpkg="$2"
  shift 2
  dbg --es cmd pause
  mark
  sh_ am start "$@" > /dev/null
  case "$*" in *windowingMode*) resize_freeform ;; esac
  if ! wait_since "FLOATING $waitpkg" 15; then
    shot "$name-not-floating"
    result "$name" FAIL "window never detected as a pop-up: $(brief 'FLOATING|SKIP|TARGET created') | $(sh_ dumpsys activity activities | grep -E 'mode=|windowingMode' | head -5 | tr '\n' ' ' | cut -c1-400)"
    dbg --es cmd resume
    sh_ input keyevent KEYCODE_HOME > /dev/null
    return
  fi
  sleep 2
  shot "$name-before"
  dbg --es cmd dump --es name "$name"
  local seen
  seen="$(brief 'FLOATING|SKIP')"
  dbg --es cmd resume
  if wait_since "RESULT closed pop-up $waitpkg" 25; then
    result "$name" PASS "$(brief 'step:|RESULT|BLOCK on') || detected: $seen"
  else
    shot "$name-after"
    result "$name" FAIL "$(brief 'step:|RESULT|BLOCK') || detected: $seen"
  fi
  sleep 1
}

# Warm-up: the first freeform window after boot sometimes makes the emulator's SystemUI stall
# ("System UI isn't responding"). Open and dismiss one before the real tests.
dbg --es cmd pause
sh_ am start --windowingMode 5 -n com.android.settings/.Settings > /dev/null
sleep 12
sh_ am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS > /dev/null
sh_ am force-stop com.android.settings > /dev/null
sh_ input keyevent KEYCODE_HOME > /dev/null
sleep 3
sh_ am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS > /dev/null
dbg --es cmd resume
sleep 2

close_test close-settings-freeform com.android.settings --windowingMode 5 -n com.android.settings/.Settings
close_test close-test-window-freeform "$PKG" --windowingMode 5 -n "$PKG/.TestTargetActivity"
# Same window, opened the way the app's own "Open a test pop-up" button does (launch bounds).
LB_BEFORE=$FAILS
close_test close-test-window-launchbounds "$PKG" -n "$PKG/.MainActivity" --ez test_popup true
if [ "$FAILS" -gt "$LB_BEFORE" ]; then FAILS=$LB_BEFORE; echo "close-test-window-launchbounds | INFO | (not a core test: launch bounds did not open a pop-up here)" >> "$RES"; fi

# ------------------------------------------------------------------ dialog must be left alone
sh_ input keyevent KEYCODE_HOME > /dev/null
sleep 1
mark
sh_ am start -n "$PKG/.TestDialogActivity" > /dev/null
sleep 8
if since | grep -q "DIALOG destroyed"; then
  result dialog-left-alone FAIL "dialog was closed: $(brief 'FLOATING|SKIP|step:|RESULT')"
elif since | grep -q "DIALOG created"; then
  result dialog-left-alone PASS "$(brief 'FLOATING|SKIP')"
else
  result dialog-left-alone FAIL "dialog never opened"
fi
shot dialog
sh_ input keyevent KEYCODE_BACK > /dev/null
sleep 1

# ------------------------------------------------------------------ real touchscreen input
# `input tap` events are injected after the accessibility input filter, so they can't show whether the
# touchscreen claim works. sendevent writes to the emulator's touchscreen device: the same path as a finger.
GETEV="$(sh_ getevent -lp)"
TDEV="$(echo "$GETEV" | awk '/^add device/{d=$4} /ABS_MT_POSITION_X/{print d; exit}')"
axmax() { echo "$GETEV" | awk -v d="$TDEV" -v a="$1" '/^add device/{cur=$4} cur==d && $1==a {for(i=1;i<=NF;i++) if($i=="max"){v=$(i+1); gsub(",","",v); print v; exit}}'; }
TMAXX="$(axmax ABS_MT_POSITION_X)"
TMAXY="$(axmax ABS_MT_POSITION_Y)"
REAL=0
if [ -n "$TDEV" ] && [ -n "$TMAXX" ] && [ -n "$TMAXY" ]; then REAL=1; fi
result real-touch-device INFO "dev=$TDEV maxX=$TMAXX maxY=$TMAXY usable=$REAL"
sx() { echo $(( $1 * TMAXX / (SW - 1) )); }
sy() { echo $(( $1 * TMAXY / (SH - 1) )); }
ev() { echo "sendevent $TDEV $1 $2 $3;"; }
real_tap() { # x y
  local X Y
  X="$(sx "$1")"; Y="$(sy "$2")"
  sh_ "$(ev 3 47 0)$(ev 3 57 7)$(ev 3 53 "$X")$(ev 3 54 "$Y")$(ev 3 58 60)$(ev 1 330 1)$(ev 0 0 0) sleep 0.06; $(ev 3 57 -1)$(ev 1 330 0)$(ev 0 0 0)" > /dev/null
}
real_swipe() { # x1 y1 x2 y2 steps
  local i X Y cmd
  cmd="$(ev 3 47 0)$(ev 3 57 8)$(ev 3 53 "$(sx "$1")")$(ev 3 54 "$(sy "$2")")$(ev 3 58 60)$(ev 1 330 1)$(ev 0 0 0)"
  for i in $(seq 1 "$5"); do
    X=$(( $1 + ($3 - $1) * i / $5 )); Y=$(( $2 + ($4 - $2) * i / $5 ))
    cmd="$cmd$(ev 3 53 "$(sx "$X")")$(ev 3 54 "$(sy "$Y")")$(ev 0 0 0)"
  done
  cmd="$cmd$(ev 3 57 -1)$(ev 1 330 0)$(ev 0 0 0)"
  sh_ "$cmd" > /dev/null
}

# ------------------------------------------------------------------ touch blocking measurements
L=0; T=0; R=0; B=0; CX=0; CY=0
launch_target() {
  mark
  sh_ am start --windowingMode 5 -n "$PKG/.TestTargetActivity" > /dev/null
  resize_freeform
  wait_since "FLOATING $PKG bounds" 15 || return 1
  local nums
  nums="$(since | grep -oE "FLOATING $PKG bounds=\[-?[0-9]+,-?[0-9]+\]\[-?[0-9]+,-?[0-9]+\]" | tail -1 | grep -oE -- '-?[0-9]+')"
  read -r L T R B <<< "$(echo $nums)"
  CX=$(((L + R) / 2))
  CY=$(((T + B) / 2))
  sleep 1.5
  return 0
}
measure() { # name expectation-pattern-blocked ; runs "$@" after the name as the action
  local name="$1" blockedpat="$2" leakpat="$3"
  shift 3
  mark
  "$@"
  sleep 2
  local got
  got="$(since)"
  if echo "$got" | grep -qE "$leakpat"; then
    result "$name" LEAKED "$(echo "$got" | grep -E "$leakpat|BLOCKED" | sed 's/^[^:]*: //' | tr '\n' ' ' | cut -c1-300)"
  elif echo "$got" | grep -qE "$blockedpat"; then
    result "$name" BLOCKED "$(echo "$got" | grep -E "$blockedpat" | sed 's/^[^:]*: //' | head -3 | tr '\n' ' ' | cut -c1-300)"
  else
    result "$name" INCONCLUSIVE "neither target nor blocker saw it"
  fi
}
hold() { # overlay filter
  dbg --es cmd hold --el ms 9000 --ez overlay "$1" --ez filter "$2"
  sleep 1.2
}
unhold() { dbg --es cmd reset; sleep 0.8; }
inj_tapc() { sh_ input tap "$CX" "$CY" > /dev/null; }
tapc() { if [ "$REAL" = 1 ]; then real_tap "$CX" "$CY"; else inj_tapc; fi; }
tapcap() { if [ "$REAL" = 1 ]; then real_tap "$CX" "$((T + 12))"; else sh_ input tap "$CX" "$((T + 12))" > /dev/null; fi; }
dragcap() { if [ "$REAL" = 1 ]; then real_swipe "$CX" "$((T + 12))" "$CX" "$((T + 400))" 12; else sh_ input swipe "$CX" "$((T + 12))" "$CX" "$((T + 400))" 600 > /dev/null; fi; }

dbg --es cmd pause
if launch_target; then
  say "test window at [$L,$T][$R,$B] (real touchscreen input: $REAL)"
  shot touch-target
  measure baseline-user-tap "BLOCKED" "TARGET touch" tapc
  hold true false
  measure overlay-user-tap-content "BLOCKED touch \(overlay\)" "TARGET touch" tapc
  measure overlay-user-tap-caption "BLOCKED touch \(overlay\)" "TARGET touch" tapcap
  measure overlay-user-drag-caption "BLOCKED touch \(overlay\)" "TARGET touch" dragcap
  unhold
  if [ "$SDK" -ge 34 ]; then
    hold false true
    measure filter-user-tap-content "BLOCKED touch \(touchscreen filter\)" "TARGET touch" tapc
    measure filter-injected-adb-tap "BLOCKED touch \(touchscreen filter\)" "TARGET touch" inj_tapc
    unhold
  fi
  # The app's own tap must get through, with the same layers the service uses for real.
  FILTER=false
  [ "$SDK" -ge 35 ] && FILTER=true
  hold true "$FILTER"
  mark
  dbg --es cmd selftap --ei x "$CX" --ei y "$CY"
  sleep 3
  if since | grep -q "TARGET touch"; then
    result own-tap-through-blocker PASS "overlay=true filter=$FILTER"
  else
    result own-tap-through-blocker FAIL "overlay=true filter=$FILTER: $(brief 'BLOCKED|self-tap|refused')"
  fi
  measure default-layers-user-tap "BLOCKED" "TARGET touch" tapc
  unhold

  # 3-button navigation: is the Back button blocked?
  dbg --es cmd dump --es name navbar
  BACKB="$(adb logcat -d -v brief -s "${TAG}Dump:D" | tr -d '\r' | grep -oE 'desc="Back"[^[]*\[-?[0-9]+,-?[0-9]+\]\[-?[0-9]+,-?[0-9]+\]' | tail -1 | grep -oE '\[-?[0-9]+,-?[0-9]+\]\[-?[0-9]+,-?[0-9]+\]' | grep -oE -- '-?[0-9]+' | tr '\n' ' ')"
  if [ -n "$BACKB" ]; then
    read -r BL BT BR BB <<< "$BACKB"
    BX=$(((BL + BR) / 2)); BY=$(((BT + BB) / 2))
    tapback() { if [ "$REAL" = 1 ]; then real_tap "$BX" "$BY"; else sh_ input tap "$BX" "$BY" > /dev/null; fi; }
    sh_ input tap "$CX" "$CY" > /dev/null # focus the test window
    sleep 0.8
    measure baseline-3button-back "BLOCKED" "TARGET (back|destroyed)" tapback
    launch_target > /dev/null
    sh_ input tap "$CX" "$CY" > /dev/null
    sleep 0.8
    hold true false
    measure overlay-3button-back "BLOCKED touch \(overlay\)" "TARGET (back|destroyed)" tapback
    unhold
    launch_target > /dev/null
    if [ "$SDK" -ge 34 ]; then
      sh_ input tap "$CX" "$CY" > /dev/null
      sleep 0.8
      hold false true
      measure filter-3button-back "BLOCKED touch \(touchscreen filter\)" "TARGET (back|destroyed)" tapback
      unhold
      launch_target > /dev/null
    fi
  else
    result 3button-back INCONCLUSIVE "could not find the Back button in the nav bar dump"
  fi

  # Gesture navigation: is an edge back-swipe blocked?
  sh_ cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.gestural > /dev/null
  sleep 5
  result navigation-mode INFO "navigation_mode=$(sh_ settings get secure navigation_mode)"
  launch_target > /dev/null
  swipeback() {
    if [ "$REAL" = 1 ]; then real_swipe 3 "$((SH / 2))" "$((SW / 2))" "$((SH / 2))" 14
    else sh_ input swipe 2 "$((SH / 2))" "$((SW / 2))" "$((SH / 2))" 250 > /dev/null; fi
  }
  sh_ input tap "$CX" "$CY" > /dev/null
  sleep 0.8
  measure baseline-gesture-back "BLOCKED" "TARGET (back|destroyed)" swipeback
  launch_target > /dev/null
  sh_ input tap "$CX" "$CY" > /dev/null
  sleep 0.8
  hold true false
  measure overlay-gesture-back "BLOCKED touch \(overlay\)" "TARGET (back|destroyed)" swipeback
  unhold
  if [ "$SDK" -ge 34 ]; then
    launch_target > /dev/null
    sh_ input tap "$CX" "$CY" > /dev/null
    sleep 0.8
    hold false true
    measure filter-gesture-back "BLOCKED touch \(touchscreen filter\)" "TARGET (back|destroyed)" swipeback
    unhold
  fi
  shot touch-end
else
  result touch-measurements INCONCLUSIVE "test window was not detected as a pop-up: $(brief 'FLOATING|TARGET')"
fi

# Leave nothing floating: resume closing and make sure the leftover test window gets closed.
mark
dbg --es cmd resume
if since | grep -q "TARGET destroyed" || wait_since "RESULT closed|TARGET destroyed|pop-up window gone" 15; then
  result cleanup-close INFO "$(brief 'RESULT|step:')"
fi
finish
