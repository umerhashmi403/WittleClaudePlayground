#!/usr/bin/env bash
# Emulator end-to-end test of the after-reboot touch lock (run by GitHub Actions).
# Usage: e2e.sh <app-debug.apk> <output-dir>
#
# Core checks (PASS/FAIL, decide the exit code):
#   A. Reboot without a PIN: the lock comes up, swallows real touchscreen taps, comes back
#      with the same end time after the service process is killed, is still up 5 s before
#      the end, and comes off no earlier than 60 s after it started.
#   B. Reboot with a PIN: nothing covers the lock screen; the lock starts when the PIN is
#      entered, and lasts at least 60 s from then.
# Measurements (INFO): whether the notification shade and Home key get through.
set -u
APK="$1"
OUT="$2"
mkdir -p "$OUT"
PKG=com.elliot.lockedlauncher
TAG=LockedLauncher
SVC="$PKG/$PKG.UninstallGuardService"
RES="$OUT/results.txt"
: > "$RES"
FAILS=0
LOCK_MS=60000
BLOCKS=0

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
  local i=0
  while [ "$i" -lt $(($2 * 4)) ]; do
    since | grep -qE "$1" && return 0
    sleep 0.25
    i=$((i + 1))
  done
  return 1
}
root_() { adb root > /dev/null 2>&1; sleep 2; adb wait-for-device; }
diag() { # name
  {
    echo "== settings"; sh_ settings get secure enabled_accessibility_services; sh_ settings get secure accessibility_enabled
    echo "== dumpsys accessibility"; sh_ dumpsys accessibility | head -60
    echo "== windows"; sh_ dumpsys window windows | grep -nE "Window #|LockedLauncherBootLock|mHasSurface|isVisible" | head -80
  } > "$OUT/diag-$1.txt" 2>&1
}
uptime_ms() { sh_ cat /proc/uptime | awk '{printf "%d", $1 * 1000}'; }
wait_log() { # pattern timeout-seconds
  local i=0
  while [ "$i" -lt $(($2 * 4)) ]; do
    applog | grep -qE "$1" && return 0
    sleep 0.25
    i=$((i + 1))
  done
  return 1
}
overlay_up() { sh_ dumpsys window windows | grep -qE "Window #[0-9]+ Window\{[^}]*LockedLauncherBootLock"; }
shot() { adb exec-out screencap -p > "$OUT/$1.png" 2>/dev/null || true; }
reboot_and_wait() {
  adb reboot
  adb wait-for-device
  for _ in $(seq 1 240); do
    [ "$(sh_ getprop sys.boot_completed)" = "1" ] && return 0
    sleep 0.5
  done
}
num() { grep -oE "$1=[0-9]+" | tail -1 | cut -d= -f2; }
finish() {
  adb logcat -d -v threadtime > "$OUT/logcat-full.txt" 2>/dev/null || true
  applog > "$OUT/app-log-last-boot.txt"
  echo "core failures: $FAILS" | tee -a "$RES"
  exit $((FAILS > 0 ? 1 : 0))
}

SDK="$(sh_ getprop ro.build.version.sdk)"
SIZE="$(sh_ wm size | grep -oE '[0-9]+x[0-9]+' | tail -1)"
SW="${SIZE%x*}"
SH="${SIZE#*x}"
result environment INFO "sdk=$SDK screen=${SW}x${SH}"

# Real touchscreen input (sendevent): the same path as a finger, so the touchscreen claim sees it.
GETEV="$(sh_ getevent -lp)"
TDEV="$(echo "$GETEV" | awk '/^add device/{d=$4} /ABS_MT_POSITION_X/{print d; exit}')"
axmax() { echo "$GETEV" | awk -v d="$TDEV" -v a="$1" '/^add device/{cur=$4} cur==d && $1==a {for(i=1;i<=NF;i++) if($i=="max"){v=$(i+1); gsub(",","",v); print v; exit}}'; }
TMAXX="$(axmax ABS_MT_POSITION_X)"
TMAXY="$(axmax ABS_MT_POSITION_Y)"
ev() { echo "sendevent $TDEV $1 $2 $3;"; }
real_tap() { # x y
  local X=$(( $1 * TMAXX / (SW - 1) )) Y=$(( $2 * TMAXY / (SH - 1) ))
  sh_ "$(ev 3 47 0)$(ev 3 57 7)$(ev 3 53 "$X")$(ev 3 54 "$Y")$(ev 3 58 60)$(ev 1 330 1)$(ev 0 0 0) sleep 0.06; $(ev 3 57 -1)$(ev 1 330 0)$(ev 0 0 0)" > /dev/null
}
focus() { sh_ dumpsys window | grep -E 'mCurrentFocus' | head -1 | sed 's/^ *//'; }
# A tap on an app icon must be swallowed: either a layer logs BLOCKED, or (where the emulator's
# touchscreen doesn't deliver sendevent input) nothing at all happens. It fails if another app opens.
check_tap() { # name real|inj x y
  local name="$1" kind="$2" x="$3" y="$4" f
  mark
  if [ "$kind" = real ]; then real_tap "$x" "$y"; else sh_ input tap "$x" "$y" > /dev/null; fi
  sleep 2
  f="$(focus)"
  if since | grep -q "BOOTLOCK BLOCKED touch"; then
    result "$name" PASS "$(since | grep 'BLOCKED' | sed 's/^[^:]*: //' | head -1) | focus: $f"
    BLOCKS=$((BLOCKS + 1))
  elif echo "$f" | grep -q "Application Not Responding"; then
    # The emulator's SystemUI sometimes stalls after boot; its ANR dialog holds input. No app opened.
    result "$name" INFO "inconclusive: SystemUI ANR dialog has focus, no app opened | focus: $f"
  elif echo "$f" | grep -qE "$PKG|NotificationShade|StatusBar"; then
    # No layer logged it, but no app opened either (the emulator sometimes drops a tap).
    # A-touches-blocked below still needs at least one logged block.
    result "$name" INFO "no layer logged the $kind tap and no app opened | focus: $f"
  else
    result "$name" FAIL "tap got through: $f"
  fi
}
result real-touch-device INFO "dev=$TDEV maxX=$TMAXX maxY=$TMAXY"

root_
adb install -r "$APK" | tee -a "$OUT/steps.txt"
sh_ cmd package set-home-activity "$PKG/.HomeActivity" > /dev/null
# Right after an install, the accessibility manager can rewrite the setting from its own state,
# so give it a moment and retry until the service actually connects.
sleep 5
CONNECTED=0
for attempt in 1 2 3 4; do
  mark
  sh_ settings put secure enabled_accessibility_services "$SVC"
  sh_ settings put secure accessibility_enabled 1
  if wait_since "service connected" 15; then CONNECTED=$attempt; break; fi
  say "service not connected (attempt $attempt), setting is now: $(sh_ settings get secure enabled_accessibility_services)"
done
if [ "$CONNECTED" -gt 0 ]; then
  result service-connects PASS "before reboot, attempt $CONNECTED"
else
  diag no-connect
  result service-connects FAIL "service never connected after enabling it"
  finish
fi
sleep 2

# ======================================================================= A: no PIN
say "A: rebooting (no PIN)"
reboot_and_wait
T_BOOT="$(uptime_ms)"
root_
if wait_log "BOOTLOCK on" 90; then
  ON="$(applog | grep 'BOOTLOCK on' | head -1)"
  START="$(applog | grep 'BOOTLOCK start=' | head -1 | num start)"
  END="$(echo "$ON" | num end)"
  result A-lock-starts PASS "$(applog | grep -E 'BOOTLOCK (start|on|waiting)' | sed 's/^[^:]*: //' | tr '\n' ' ' | cut -c1-400) | boot_completed seen at ${T_BOOT}ms"
else
  diag A-no-lock
  result A-lock-starts FAIL "no BOOTLOCK on within 90 s: $(applog | tail -15 | tr '\n' ' ' | cut -c1-600)"
  finish
fi
sleep 1
shot A-locked
if overlay_up; then result A-overlay-window PASS "LockedLauncherBootLock window present"; else result A-overlay-window FAIL "no overlay window in dumpsys"; fi

diag A-locked
# Taps on app icons in the launcher's grid (first icon, and one mid-screen).
check_tap A-real-tap-blocked real $((SW / 2)) $((SH / 2))
check_tap A-injected-tap-blocked inj $((SW * 3 / 20)) $((SH * 3 / 16))
# Tap on the status bar and the nav bar area.
mark
real_tap $((SW / 2)) 10
sleep 0.4
real_tap $((SW / 2)) $((SH - 20))
sleep 1.2
result A-bar-taps INFO "$(since | grep -c 'BLOCKED touch') of 2 blocked"

# Notification shade: try to open it, then see if it's still open a second later.
sh_ cmd statusbar expand-notifications > /dev/null
sleep 1.5
FOCUS="$(sh_ dumpsys window | grep -E 'mCurrentFocus' | head -1)"
if echo "$FOCUS" | grep -qi "NotificationShade\|StatusBar"; then
  result A-shade-closed INFO "shade still has focus: $FOCUS"
else
  result A-shade-closed INFO "shade not focused 1.5 s after expand: $FOCUS"
fi

# Kill the app process: Android restarts the service, which must resume the same countdown.
PID="$(sh_ pidof "$PKG")"
mark
sh_ kill -9 "$PID" > /dev/null
say "killed pid $PID"
if wait_since "BOOTLOCK on" 25; then
  END2="$(since | grep 'BOOTLOCK on' | head -1 | num end)"
  NOW2="$(since | grep 'BOOTLOCK on' | head -1 | num now)"
  # Same end, or a later one if BOOT_COMPLETED restarted the minute meanwhile; never earlier.
  if [ -n "$END2" ] && [ "$END2" -ge "$END" ]; then
    result A-survives-restart PASS "service back at ${NOW2}ms, end before kill=$END, after=$END2"
    END="$END2"
  else
    result A-survives-restart FAIL "end moved earlier: $END -> $END2"
  fi
else
  result A-survives-restart FAIL "lock did not come back within 25 s after killing pid $PID: $(since | tail -8 | tr '\n' ' ')"
fi

# 10 s before the end: still up?
NOW="$(uptime_ms)"
WAIT=$(( (END - NOW - 10000) / 1000 ))
[ "$WAIT" -gt 0 ] && sleep "$WAIT"
NOW="$(uptime_ms)"
if [ "$NOW" -ge "$END" ]; then
  result A-up-before-end INFO "skipped: the service took until ${NOW2:-?}ms to restart after the kill, end was $END"
elif overlay_up; then
  result A-up-before-end PASS "overlay present at ${NOW}ms, $((END - NOW))ms before end"
else
  result A-up-before-end FAIL "overlay gone at ${NOW}ms, $((END - NOW))ms before end=$END"
fi
sh_ cmd statusbar collapse > /dev/null
check_tap A-real-tap-near-end real $((SW / 2)) $((SH / 2))
check_tap A-injected-tap-near-end inj $((SW * 3 / 20)) $((SH * 3 / 16))

if [ "$BLOCKS" -gt 0 ]; then
  result A-touches-blocked PASS "$BLOCKS of 4 icon taps logged as blocked, none opened an app"
else
  result A-touches-blocked FAIL "no icon tap was logged as blocked"
fi
# BOOT_COMPLETED can restart the minute late on a slow boot, so allow for a later end.
if wait_log "BOOTLOCK off" 150; then
  OFF="$(applog | grep 'BOOTLOCK off' | tail -1)"
  OFFNOW="$(echo "$OFF" | num now)"
  DUR=$((OFFNOW - START))
  if [ "$DUR" -ge "$LOCK_MS" ]; then
    result A-lasts-60s PASS "start=$START off=$OFFNOW lasted ${DUR}ms"
  else
    result A-lasts-60s FAIL "start=$START off=$OFFNOW lasted only ${DUR}ms"
  fi
else
  diag A-never-off
  result A-lasts-60s FAIL "never came off: $(applog | tail -8 | sed 's/^[^:]*: //' | tr '\n' ' ')"
fi
# A late BOOT_COMPLETED can start the minute again after the first end; wait for the last one.
GONE=0
for _ in $(seq 1 150); do
  if ! overlay_up && ! applog | tail -1 | grep -q "BOOTLOCK on"; then GONE=1; break; fi
  sleep 1
done
sleep 1
shot A-unlocked
if [ "$GONE" = 1 ] && ! overlay_up; then
  result A-overlay-removed PASS "gone at $(uptime_ms)ms; $(applog | grep -cE 'BOOTLOCK start=') (re)starts this boot"
else
  result A-overlay-removed FAIL "overlay still present at $(uptime_ms)ms"
fi
mark
real_tap $((SW / 2)) $((SH / 2))
sleep 1
if since | grep -q "BLOCKED"; then result A-touch-restored FAIL "tap still blocked after the end"; else result A-touch-restored PASS "no BLOCKED log"; fi
applog > "$OUT/app-log-A.txt"
adb logcat -d -v threadtime > "$OUT/logcat-full-A.txt" 2>/dev/null || true

# ======================================================================= B: with a PIN
say "B: setting PIN 1234 and rebooting"
sh_ locksettings set-pin 1234 | tee -a "$OUT/steps.txt"
reboot_and_wait
root_
sleep 12
shot B-lockscreen
if applog | grep -q "BOOTLOCK on"; then
  result B-lockscreen-not-covered FAIL "lock came on before the PIN was entered: $(applog | grep BOOTLOCK | tr '\n' ' ')"
elif overlay_up; then
  result B-lockscreen-not-covered FAIL "overlay window on the lock screen"
else
  result B-lockscreen-not-covered PASS "$(applog | grep -E 'BOOTLOCK' | sed 's/^[^:]*: //' | tr '\n' ' ')"
fi
if applog | grep -q "BOOTLOCK waiting for unlock"; then
  result B-service-runs-before-unlock INFO "yes (direct boot aware)"
else
  result B-service-runs-before-unlock INFO "no: service only started after unlock"
fi
sh_ input keyevent KEYCODE_WAKEUP > /dev/null
sleep 1
sh_ input keyevent KEYCODE_MENU > /dev/null
sleep 1.5
sh_ input swipe $((SW / 2)) $((SH * 4 / 5)) $((SW / 2)) $((SH / 5)) 300 > /dev/null
sleep 1.5
T_UNLOCK="$(uptime_ms)"
sh_ input text 1234 > /dev/null
sh_ input keyevent KEYCODE_ENTER > /dev/null
if wait_log "BOOTLOCK on" 40; then
  START_B="$(applog | grep 'BOOTLOCK start=' | head -1 | num start)"
  SRC_B="$(applog | grep 'BOOTLOCK start=' | head -1 | grep -oE 'source=[a-z_]+')"
  if [ -n "$START_B" ] && [ "$START_B" -ge "$T_UNLOCK" ]; then
    result B-starts-at-unlock PASS "PIN entered at ~${T_UNLOCK}ms, lock start=$START_B ($SRC_B), $((START_B - T_UNLOCK))ms later"
  else
    result B-starts-at-unlock FAIL "start=$START_B is before the PIN was entered at ${T_UNLOCK}ms"
  fi
  sleep 1
  shot B-locked
  if wait_log "BOOTLOCK off" 150; then
    OFFNOW="$(applog | grep 'BOOTLOCK off' | tail -1 | num now)"
    LAST_START="$(applog | grep 'BOOTLOCK start=' | tail -1 | num start)"
    result B-lasts-60s-from-unlock "$([ $((OFFNOW - T_UNLOCK)) -ge "$LOCK_MS" ] && echo PASS || echo FAIL)" \
      "off at ${OFFNOW}ms: $((OFFNOW - T_UNLOCK))ms after the PIN, $((OFFNOW - LAST_START))ms after the last (re)start"
  else
    result B-lasts-60s-from-unlock FAIL "never came off"
  fi
else
  shot B-after-pin
  result B-starts-at-unlock FAIL "no lock after entering the PIN: $(applog | tail -8 | tr '\n' ' ')"
fi
applog > "$OUT/app-log-B.txt"
sh_ locksettings clear --old 1234 > /dev/null
finish
