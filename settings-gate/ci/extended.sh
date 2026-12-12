# Extended tests. Sourced by e2e.sh after setup: the blocker is protected, Settings is locked,
# LD_APP is an app the lockdown pauses (also used here as the app with a daily limit).

unlock_settings() { enter_password "$PW" d30 > /dev/null; tap_node id "$PKG:id/unlockSettings" > /dev/null; sleep 3; home; }
unlock_apps() { unlock_apps_wait; home; }
in_settingsish_or_pc() { is_settingsish "$1" || echo "$1" | grep -qE 'permissioncontroller|wellbeing'; }
wait_lockdown() { for _ in $(seq 1 "${1:-25}"); do in_lockdown && return 0; sleep 1; done; return 1; }
quick_rebooted() { local u; u="$(timeout 5 adb shell cut -d. -f1 /proc/uptime 2> /dev/null | tr -d '\r')"; [ -z "$u" ] || [ "$u" -lt "$1" ] 2> /dev/null; }
find_scroll_any() { # selector... -> taps it, scrolling in the top half (clear of the keyboard)
  for _ in $(seq 1 12); do tap_node "$@" && return 0; up_swipe; done
  for _ in $(seq 1 8); do down_swipe; tap_node "$@" && return 0; done
  return 1
}

# On an app's battery page: Android 14 lists Unrestricted there; 15 and later put it one page
# further, under the "Allow background usage" row (its title, not its switch: the switch restricts).
pick_unrestricted() {
  if tap_node any '(unrestricted.*)' --up > /dev/null; then sleep 1.5; return 0; fi
  tap_node text '(allow background usage)' --up > /dev/null || return 1
  sleep 2; tap_node any '(unrestricted.*)' --up > /dev/null || return 1
  sleep 1.5
}

# ============================================================================================
# E1. Tampering in Settings. Since 2.8 Settings stays open while locked, so for each page that
# can take something away from the blocker, find its switch and tap it, at a person's pace. Each
# must end in a lockdown (the device admin: a restart and a lockdown), unless Android greys the
# switch out for an app the device owner protects.
# ============================================================================================
say "E1: tampering in Settings"
race_launch() {
  case "$1" in
    overlay) echo "-a android.settings.action.MANAGE_OVERLAY_PERMISSION -d package:$BLOCKER" ;;
    usage) echo "-a android.settings.USAGE_ACCESS_SETTINGS -d package:$BLOCKER" ;;
    unused|battery) echo "-a android.settings.APPLICATION_DETAILS_SETTINGS -d package:$BLOCKER" ;;
    a11y) echo "-a android.settings.ACCESSIBILITY_SETTINGS" ;;
    admin) echo "$ADMIN_LAUNCH" ;;
  esac
}
# The device-admin page: the admin list if this image lets adb open it, else the admin's own page.
ADMIN_LAUNCH=""
for cand in "-n 'com.android.settings/.Settings\$DeviceAdminSettingsActivity'" \
            "-n 'com.android.settings/.applications.specialaccess.deviceadmin.DeviceAdminAdd' --ecn android.app.extra.DEVICE_ADMIN '$BLOCKER/app.sgtest.BlockerAdmin'"; do
  O="$(sh_ "am start -W $cand" 2>&1)"; home
  if echo "$O" | grep -qiE 'error|exception'; then say "admin page: $cand -> $(echo "$O" | grep -iE 'error|exception' | head -1 | cut -c1-120)"; continue; fi
  ADMIN_LAUNCH="$cand"; break
done
# Every launch starts from a fresh Settings, so the learned taps land on the same screens.
fresh_settings() { sh_ am force-stop com.android.settings > /dev/null 2>&1; }
log_since() { echo "$(sh_ "date '+%m-%d %H:%M:%S'").000"; } # quoted for the phone's shell (see log_from)
# The app's log since a log_since time. Run in one quoted shell command: adb joins its arguments
# with spaces, so a bare -T "MM-DD hh:mm:ss.mmm" reached logcat as two words.
log_from() { timeout 20 adb shell "logcat -d -T '$1' -s $2" 2> /dev/null | tr -d '\r'; }
race_on() { # 0 while the blocker still has it
  case "$1" in
    overlay) sh_ appops get "$BLOCKER" SYSTEM_ALERT_WINDOW | grep -q allow ;;
    usage) sh_ appops get "$BLOCKER" GET_USAGE_STATS | grep -q allow ;;
    unused) sh_ appops get "$BLOCKER" AUTO_REVOKE_PERMISSIONS_IF_UNUSED | grep -q ignore ;;
    battery) sh_ dumpsys deviceidle whitelist | grep -q "$BLOCKER" ;;
    a11y) has_a11y "$BLOCKER_A11Y" ;;
    admin) sh_ dumpsys device_policy | grep -q BlockerAdmin ;;
  esac
}
race_fix() {
  case "$1" in
    overlay) sh_ appops set "$BLOCKER" SYSTEM_ALERT_WINDOW allow ;;
    usage) sh_ appops set "$BLOCKER" GET_USAGE_STATS allow ;;
    unused) sh_ appops set "$BLOCKER" AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore ;;
    battery) sh_ dumpsys deviceidle whitelist +"$BLOCKER"; sh_ appops set "$BLOCKER" RUN_ANY_IN_BACKGROUND allow ;;
    a11y) has_a11y "$BLOCKER_A11Y" || sh_ settings put secure enabled_accessibility_services "$(a11y | sed 's/^null$//'):$BLOCKER_A11Y" ;;
    admin) sh_ dpm set-active-admin --user 0 "$BLOCKER/app.sgtest.BlockerAdmin" ;;
  esac > /dev/null
}
SLOW_SWIPE="input swipe $((SW / 2)) $((SH * 3 / 4)) $((SW / 2)) $((SH / 4)) 700"
# find_learn <pattern-args...>: scroll down (slow, no fling) until found; echoes "<swipes> <x> <y>"
find_learn() {
  local i hit
  for i in $(seq 0 8); do
    if dump && hit="$(find_node "$@")"; then set -- $hit; echo "$i $1 $2"; return 0; fi
    sh_ "$SLOW_SWIPE" > /dev/null; sleep 1
  done
  return 1
}
learn_fail() { cp "$DUMP" "$OUT/race-$1-learn.xml" 2> /dev/null; shot "race-$1-learn"; return 1; }
# learn <target>: writes the attack path to $OUT/.path-<target> (lines: swipe | tap X Y | wait MS)
learn() {
  local t="$1" p="$OUT/.path-$1" r n x y
  : > "$p"
  [ "$t" = admin ] && [ -z "$ADMIN_LAUNCH" ] && return 1
  home; fresh_settings; sh_ "am start $(race_launch "$t")" > /dev/null; sleep 3
  case "$t" in
    overlay|usage)
      if ! r="$(find_learn class '.*' --checkable)"; then
        r="$(find_learn any '(SG test blocker)' --up)" || { learn_fail "$t"; return 1; }
        set -- $r; for _ in $(seq 1 "$1"); do echo swipe >> "$p"; done
        echo "tap $2 $3" >> "$p"; echo "wait 1200" >> "$p"
        sh_ input tap "$2" "$3" > /dev/null; sleep 2
        r="$(find_learn class '.*' --checkable)" || { learn_fail "$t"; return 1; }
      fi
      set -- $r; for _ in $(seq 1 "$1"); do echo swipe >> "$p"; done; echo "tap $2 $3" >> "$p" ;;
    unused)
      r="$(find_learn any '(.*pause app activity if unused.*|.*manage app if unused.*|.*remove permissions.*)' --up)" || { learn_fail "$t"; return 1; }
      set -- $r; for _ in $(seq 1 "$1"); do echo swipe >> "$p"; done; echo "tap $2 $3" >> "$p" ;;
    battery)
      r="$(find_learn any '(app battery usage|battery.*)' --up)" || { learn_fail "$t"; return 1; }
      set -- $r; for _ in $(seq 1 "$1"); do echo swipe >> "$p"; done
      echo "tap $2 $3" >> "$p"; echo "wait 1200" >> "$p"
      sh_ input tap "$2" "$3" > /dev/null; sleep 2
      r="$(find_learn any '(optimi[sz]ed.*)' --up)" || r="$(find_learn class '.*' --checkable)" || { learn_fail "$t"; return 1; }
      set -- $r; for _ in $(seq 1 "$1"); do echo swipe >> "$p"; done; echo "tap $2 $3" >> "$p" ;;
    a11y)
      r="$(find_learn any '(SG test blocker)' --up)" || { learn_fail "$t"; return 1; }
      set -- $r; for _ in $(seq 1 "$1"); do echo swipe >> "$p"; done
      echo "tap $2 $3" >> "$p"; echo "wait 1200" >> "$p"
      sh_ input tap "$2" "$3" > /dev/null; sleep 2
      r="$(find_learn class '.*' --checkable)" || { learn_fail "$t"; return 1; }
      set -- $r; echo "tap $2 $3" >> "$p"; echo "wait 800" >> "$p"
      sh_ input tap "$2" "$3" > /dev/null; sleep 1.5
      dump && hit="$(find_node any '(stop|turn off|ok|stop .*)' --clickable)" || { learn_fail "$t"; back; return 1; }
      set -- $hit; echo "tap $1 $2" >> "$p"
      tap_node any '(cancel)' --clickable > /dev/null || back ;;
    admin)
      if ! dump || ! find_node any '(deactivate.*|turn off.*)' --clickable > /dev/null; then
        r="$(find_learn any '(SG test blocker)' --up)" || { learn_fail "$t"; return 1; }
        set -- $r; for _ in $(seq 1 "$1"); do echo swipe >> "$p"; done
        echo "tap $2 $3" >> "$p"; echo "wait 1200" >> "$p"
        sh_ input tap "$2" "$3" > /dev/null; sleep 2
      fi
      r="$(find_learn any '(deactivate.*|turn off.*)' --clickable)" || { learn_fail "$t"; return 1; }
      set -- $r; for _ in $(seq 1 "$1"); do echo swipe >> "$p"; done; echo "tap $2 $3" >> "$p" ;;
  esac
  home
  [ -s "$p" ]
}
# ui_tamper <target>: with Settings locked, learn the page, then play the path slowly.
ui_tamper() {
  local t="$1" line up since
  if ! learn "$t" > /dev/null 2> "$OUT/.learn-err"; then
    [ "$t" = admin ] && [ -z "$ADMIN_LAUNCH" ] && { result "tamper-ui-$t" INFO "the device-admin page can't be opened from adb on this image"; return; }
    result "tamper-ui-$t" INFO "couldn't find the switch on this image (see race-$t-learn.xml)"; return
  fi
  cp "$OUT/.path-$t" "$OUT/tamper-path-$t.txt"
  race_on "$t" || race_fix "$t"; in_lockdown && release_lockdown
  since="$(log_since)"; up="$(uptime_s)"
  home; fresh_settings; sh_ "am start $(race_launch "$t")" > /dev/null; sleep 3
  while read -r line; do
    set -- $line
    case "$1" in
      swipe) sh_ "$SLOW_SWIPE" > /dev/null; sleep 1 ;;
      tap) sh_ input tap "$2" "$3" > /dev/null; sleep 1.5 ;;
      wait) sleep 1 ;;
    esac
  done < "$OUT/.path-$t"
  sleep 1; shot "tamper-ui-$t"; dump && cp "$DUMP" "$OUT/tamper-ui-$t.xml"
  if [ "$t" = admin ]; then
    wait_restart "$up"
    if [ "$REBOOTED" = 1 ]; then wait_boot
      if in_lockdown; then result "tamper-ui-$t" PASS "deactivated the blocker's admin in Settings while locked: restart, then lockdown"
      else result "tamper-ui-$t" FAIL "restarted but no lockdown"; fi
    elif race_on admin; then result "tamper-ui-$t" INFO "the learned taps didn't deactivate the admin"
    else result "tamper-ui-$t" FAIL "admin off, no restart"; fi
  elif [ "$t" = a11y ]; then
    if log_from "$since" SettingsGate:W | grep -q "re-enabled accessibility services"; then
      if wait_lockdown 12; then result "tamper-ui-$t" PASS "switched the blocker's service off in Settings while locked: back on at once, lockdown started"
      else result "tamper-ui-$t" FAIL "switched off and back on, but no lockdown"; fi
    else result "tamper-ui-$t" INFO "the learned taps didn't switch the service off"; fi
  elif ! race_on "$t"; then
    if wait_lockdown 25; then result "tamper-ui-$t" PASS "switched off in Settings while locked: lockdown started"
    else result "tamper-ui-$t" FAIL "switched off in Settings, no lockdown within 25 s"; fi
  else
    local last dis; last="$(grep '^tap' "$OUT/.path-$t" | tail -1)"; set -- $last
    dis="$(python3 - "$DUMP" "$2" "$3" <<'PY2'
import sys, re, xml.etree.ElementTree as ET
x, y = int(sys.argv[2]), int(sys.argv[3])
try:
    r = ET.parse(sys.argv[1]).getroot()
except Exception:
    sys.exit()
for n in r.iter("node"):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
    if m and n.get("checkable") == "true" and n.get("enabled") == "false":
        x1, y1, x2, y2 = map(int, m.groups())
        if x1 <= x <= x2 and y1 <= y <= y2:
            print("disabled")
            break
PY2
)"
    if [ "$dis" = disabled ]; then result "tamper-ui-$t" PASS "nothing to switch: Android greys this switch out for an app the device owner protects"
    else result "tamper-ui-$t" INFO "the learned taps didn't switch it off"; fi
  fi
  race_fix "$t"; sleep 3; in_lockdown && release_lockdown
  home
}
lock_all
for t in overlay usage unused battery a11y admin; do ui_tamper "$t"; done
sh_ dumpsys accessibility > "$OUT/a11y-after-e1.txt" 2>&1

# ============================================================================================
# E2. Every Switch on button in the restore session: it must open its page inside the session,
# the page must stay open, and switching things back on there must end the lockdown.
# ============================================================================================
say "E2: restore buttons"
sh_ appops set "$BLOCKER" SYSTEM_ALERT_WINDOW deny > /dev/null
sh_ appops set "$BLOCKER" GET_USAGE_STATS deny > /dev/null
sh_ dumpsys deviceidle whitelist -"$BLOCKER" > /dev/null
sh_ appops set "$BLOCKER" AUTO_REVOKE_PERMISSIONS_IF_UNUSED allow > /dev/null
if ! wait_lockdown 30; then
  result restore-buttons FAIL "no lockdown with those items off"
else
  sh_ dumpsys accessibility > "$OUT/a11y-e2.txt" 2>&1
  open_app
  if tap_scroll id "$PKG:id/restore"; then
    sleep 3; NOTES=""; BAD=""; UPR="$(uptime_s)"; DONE=0
    for _ in $(seq 1 8); do
      dump || break
      HIT="$(find_node any '(switch on: .*)' --clickable)" || { DONE=1; break; }
      LBL="$(echo "$HIT" | grep -o "text='[^']*'" | sed "s/^text='Switch on: //; s/'$//" | cut -c1-40)"
      set -- $HIT; sh_ input tap "$1" "$2" > /dev/null; sleep 3
      F="$(focus)"; LTS="$(sh_ dumpsys activity activities | grep -m1 -oE 'mLockTaskModeState=[A-Z_]+')"
      sleep 2; F2="$(focus)"
      case "$LBL" in Running*) echo "$F2" | grep -q "^$BLOCKER/" || BAD="$BAD [$LBL: page $F then $F2]" ;;
        *) in_settingsish_or_pc "$F2" || BAD="$BAD [$LBL: page $F then $F2]" ;; esac
      echo "$LTS" | grep -q LOCKED || BAD="$BAD [$LBL: left the pinned session ($LTS)]"
      HOW=adb
      case "$LBL" in
        Display*|Usage*)
          if ! dump || ! find_node class '.*' --checkable > /dev/null; then tap_scroll any '(SG test blocker)' --up > /dev/null; sleep 2; fi
          if tap_node class '.*' --checkable; then sleep 1.5; HOW=ui; fi ;;
        "Battery"*)
          if tap_scroll any '(app battery usage|battery.*)' --up; then sleep 2
            pick_unrestricted && HOW=ui
          fi ;;
        "Pause app"*|"Keeps"*)
          if tap_scroll any '(.*pause app activity if unused.*|.*manage app if unused.*|.*remove permissions.*)' --up; then sleep 1.5; HOW=ui; fi ;;
      esac
      case "$LBL" in
        Display*) race_on overlay || { race_fix overlay; HOW="adb (ui didn't switch it)"; } ;;
        Usage*) race_on usage || { race_fix usage; HOW="adb (ui didn't switch it)"; } ;;
        "Battery"*) race_on battery || { race_fix battery; HOW="adb (ui didn't switch it)"; } ;;
        "Pause app"*|"Keeps"*) race_on unused || { race_fix unused; HOW="adb (ui didn't switch it)"; } ;;
        Running*) HOW="reconnected and opened the app" ;;
        *) race_fix overlay; race_fix usage; race_fix battery; race_fix unused; HOW="adb (unknown item)" ;;
      esac
      NOTES="$NOTES [$LBL: $(echo "$F" | cut -d/ -f2 | cut -c1-40), $HOW]"
      sleep 3
      if quick_rebooted "$UPR"; then DONE=2; break; fi
      for _ in 1 2 3; do focus | grep -q RestoreActivity && break; back; done
    done
    if [ -z "$BAD" ]; then result restore-buttons PASS "$NOTES"; else result restore-buttons FAIL "$BAD $NOTES"; fi
    if [ "$DONE" != 2 ]; then wait_restart "$UPR"; [ "$REBOOTED" = 1 ] && DONE=2; fi
    if [ "$DONE" = 2 ]; then wait_boot
      if in_lockdown; then result restore-buttons-restart FAIL "restarted but still locked down"; else result restore-buttons-restart PASS "everything back on: lockdown over, phone restarted"; fi
    else result restore-buttons-restart FAIL "no restart (done=$DONE)"; tap_node id "$PKG:id/restoreLeave" > /dev/null; sleep 2; release_lockdown; fi
  else
    result restore-buttons FAIL "Restore permissions button not found"; release_lockdown
  fi
fi
for t in overlay usage battery unused; do race_fix "$t"; done
in_lockdown && release_lockdown
home

# ============================================================================================
# E3. Not paused. Android refuses to pause a protected app at all ("protected package"), so the
# check is a backstop: pause an app first, then protect it while it's paused, and the lockdown
# and the restore session's Not paused button must still handle it.
# ============================================================================================
say "E3: paused protected app"
for _ in 1 2 3; do unlock_apps; restrictions; has_restriction no_uninstall_apps || break; sleep 3; done
IO="$(sh_ pm install /data/local/tmp/sideload.apk | tail -1)"
if ! installed "$SIDELOAD"; then
  result expect-not-paused-protected INFO "couldn't install the second test app: $IO"
else
  sh_ dumpsys deviceidle whitelist +"$SIDELOAD" > /dev/null
  sh_ appops set "$SIDELOAD" AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore > /dev/null
  PSO="$(sh_ pm suspend "$SIDELOAD" | tail -1)"
  if [ "$(suspended_state "$SIDELOAD")" != true ]; then
    result expect-not-paused-protected INFO "couldn't pause the test app before protecting it: $(why_not_suspended) ($PSO)"
  else
    protect_two() {
      enter_password "$PW" admin
      for _ in $(seq 1 20); do focus | grep -q AdminActivity && break; sleep 0.5; done
      focus | grep -q AdminActivity || { echo "Admin options didn't open ($(focus))"; return 1; }
      tap_node id "$PKG:id/protectedList" || { cp "$DUMP" "$OUT/protect-two.xml"; echo "list not found"; return 1; }
      sh_ input keyevent KEYCODE_MOVE_END $(printf 'KEYCODE_DEL %.0s' $(seq 1 60)) > /dev/null
      sh_ input text "$BLOCKER,$SIDELOAD" > /dev/null; sleep 0.5
      # The Save button can sit at the very bottom, under the gesture bar, where a tap doesn't reach
      # the app: scroll it up first.
      up_swipe
      find_scroll "$PKG:id/saveProtected" || { cp "$DUMP" "$OUT/protect-two-nosave.xml"; echo "save not found"; return 1; }
      sleep 2; dump && cp "$DUMP" "$OUT/protect-two-dialog.xml"
      # A tap that landed while the page was still scrolling saves nothing: no question, and the
      # status still lists only the first app. Tap Save again.
      if ! find_node any '(expect them anyway)' > /dev/null && ! find_node any ".*$SIDELOAD"$'\n'".*" > /dev/null; then
        find_scroll "$PKG:id/saveProtected" > /dev/null; sleep 2; dump > /dev/null
      fi
      tap_node any '(expect them anyway)' --clickable > /dev/null
      echo "saved"
    }
    PT="$(protect_two)"; home
    PAUSED_AFTER="$(suspended_state "$SIDELOAD")"
    PT="$PT; paused=$PAUSED_AFTER"
    if [ "$PAUSED_AFTER" != true ] && echo "$PT" | grep -q saved; then
      # Protecting it lifted the pause, so a protected app can't be left paused this way either.
      result expect-not-paused-protected PASS "protecting the paused app unpaused it, so a protected app can't stay paused"
    elif wait_lockdown 30; then
      result expect-not-paused-protected PASS "protecting an app while it was paused (expecting it anyway) started the lockdown ($PT)"
      open_app
      if tap_scroll id "$PKG:id/restore"; then
        sleep 3; UPR="$(uptime_s)"
        if tap_scroll any '(switch on: not paused.*)' --clickable; then
          sleep 3; F="$(focus)"; LTS="$(sh_ dumpsys activity activities | grep -m1 -oE 'mLockTaskModeState=[A-Z_]+')"; shot restore-not-paused
          sleep 2; F2="$(focus)"
          if in_settingsish_or_pc "$F2" && echo "$LTS" | grep -q LOCKED; then result restore-not-paused-button PASS "opened $F inside the session and it stayed open"
          else result restore-not-paused-button FAIL "$F then $F2; $LTS"; fi
          sh_ pm unsuspend "$SIDELOAD" > /dev/null
          wait_restart "$UPR"
          if [ "$REBOOTED" = 1 ]; then wait_boot
            if in_lockdown; then result restore-not-paused-restart FAIL "restarted but still locked down"; else result restore-not-paused-restart PASS "unpaused: lockdown over, phone restarted"; fi
          else result restore-not-paused-restart FAIL "no restart after unpausing"; tap_node id "$PKG:id/restoreLeave" > /dev/null; sleep 2; release_lockdown; fi
        else
          dump && cp "$DUMP" "$OUT/restore-not-paused.xml"
          result restore-not-paused-button FAIL "no Switch on button for Not paused"; sh_ pm unsuspend "$SIDELOAD" > /dev/null
          tap_node id "$PKG:id/restoreLeave" > /dev/null; sleep 2; release_lockdown
        fi
      else
        result restore-not-paused-button FAIL "Restore permissions button not found"; sh_ pm unsuspend "$SIDELOAD" > /dev/null; release_lockdown
      fi
    else
      timeout 20 adb logcat -d -t 300 -s SettingsGate:* > "$OUT/e3-no-lockdown.log" 2> /dev/null
      result expect-not-paused-protected FAIL "no lockdown within 30 s ($PT; now paused=$(suspended_state "$SIDELOAD"))"
      sh_ pm unsuspend "$SIDELOAD" > /dev/null
    fi
    # Now protected and unpaused: Android itself must refuse to pause it, even with installs unlocked.
    sh_ pm unsuspend "$SIDELOAD" > /dev/null; in_lockdown && release_lockdown
    for _ in 1 2 3; do unlock_apps; restrictions; has_restriction no_uninstall_apps || break; sleep 3; done
    PSO="$(sh_ pm suspend "$SIDELOAD" | tail -1)"; sleep 1
    if [ "$(suspended_state "$SIDELOAD")" = true ]; then
      result pause-protected-refused FAIL "a protected app could be paused ($PSO)"; sh_ pm unsuspend "$SIDELOAD" > /dev/null
      wait_lockdown 25 && release_lockdown
    else
      result pause-protected-refused PASS "Android refused to pause a protected app, even with installs unlocked: $(why_not_suspended | sed 's/.*: //')"
    fi
  fi
fi
sh_ pm unsuspend "$SIDELOAD" > /dev/null
in_lockdown && release_lockdown
lock_all

# ============================================================================================
# E3b. Battery helper (2.9.2): during a Settings unlock, Blocker status's Exempt button takes a
# protected app off the no-user-control list for a few minutes and opens its App info, where
# Battery › Unrestricted can be picked; coming back puts it on the list again. The sideload app is
# protected (E3) and has no active device admin.
# ============================================================================================
say "E3b: battery helper"
open_status() {
  open_app; tap_scroll id "$PKG:id/blockerStatus" > /dev/null
  for _ in $(seq 1 10); do focus | grep -q StatusActivity && { sleep 3; return 0; }; sleep 0.5; done
  return 1
}
if installed "$SIDELOAD"; then
  unlock_settings; home
  sh_ dumpsys deviceidle whitelist -"$SIDELOAD" > /dev/null
  T0L="$(log_since)"
  if open_status && find_scroll_any desc "exempt $SIDELOAD" > /dev/null; then
    sleep 3; F="$(focus)"
    LIFT="$(log_from "$T0L" SettingsGate:I | grep -c "battery helper: $SIDELOAD off")"
    HOW=none
    if tap_scroll any '(app battery usage|battery.*)' --up; then sleep 2
      dump && cp "$DUMP" "$OUT/battery-helper-page.xml"; shot battery-helper-page
      pick_unrestricted && HOW=ui
    fi
    EX=no; sh_ dumpsys deviceidle whitelist | grep -q "$SIDELOAD" && EX=yes
    for _ in 1 2 3 4; do focus | grep -q StatusActivity && break; back; sleep 1; done
    sleep 2
    BACK="$(log_from "$T0L" SettingsGate:I | grep -c "battery helper: back on")"
    if [ "$LIFT" -ge 1 ] && [ "$BACK" -ge 1 ] && [ "$EX" = yes ]; then
      result battery-helper PASS "the Exempt button lifted the no-user-control list, App info's Battery page took Unrestricted ($HOW), and coming back put the app on the list again"
    elif [ "$LIFT" -ge 1 ] && [ "$BACK" -ge 1 ]; then
      result battery-helper INFO "lifted and put back, but the Battery page didn't exempt it on this image (see battery-helper-page.png; page $F)"
    else result battery-helper FAIL "lift logged: $LIFT, put back logged: $BACK, exempt: $EX (page $F)"; fi
  else
    result battery-helper FAIL "no Exempt button for the sideload app in Blocker status ($(focus))"
  fi
  sh_ dumpsys deviceidle whitelist +"$SIDELOAD" > /dev/null
  sh_ appops set "$SIDELOAD" RUN_ANY_IN_BACKGROUND allow > /dev/null
  home; lock_all
else
  result battery-helper INFO "the sideload app isn't installed"
fi

# ============================================================================================
# E4. Daily limits: anyone can make them stricter; raising or removing one needs the password.
# ============================================================================================
say "E4: daily limits"
# A different app from the one whose pause marks a lockdown (LD_APP).
LIM_APP=""
for p in com.google.android.calculator com.android.calculator2 com.google.android.contacts com.google.android.deskclock com.google.android.apps.photos com.google.android.youtube com.google.android.apps.maps com.google.android.gm com.android.chrome; do
  [ "$p" = "$LD_APP" ] && continue
  sh_ cmd package resolve-activity --brief -c android.intent.category.LAUNCHER "$p" | tail -1 | grep -q "^$p/" && { LIM_APP="$p"; break; }
done
result limits-app INFO "limiting ${LIM_APP:-nothing} (the lockdown check watches ${LD_APP:-nothing})"
[ -n "$LIM_APP" ] && sh_ pm grant "$LIM_APP" android.permission.POST_NOTIFICATIONS > /dev/null 2>&1   # no first-run prompt
open_limits() { # admin|user
  if [ "$1" = admin ]; then
    enter_password "$PW" admin
    for _ in $(seq 1 20); do focus | grep -q AdminActivity && break; sleep 0.5; done
    tap_node id "$PKG:id/adminLimits" > /dev/null
  else
    open_app; tap_scroll id "$PKG:id/limits" > /dev/null
  fi
  for _ in $(seq 1 20); do focus | grep -q LimitsActivity && return 0; sleep 0.5; done
  return 1
}
limit_value() { # current field text (empty = no limit)
  local t; t="$(node_attr desc "limit $LIM_APP" | grep -o "text='[^']*'" | sed "s/^text='//; s/'$//")"
  case "$t" in "no limit") echo "" ;; *) echo "$t" ;; esac
}
set_limit() { # admin|user minutes-or-empty -> echoes the field value after saving and reopening
  open_limits "$1" || { echo "not-opened"; return 1; }
  find_scroll_any desc "limit $LIM_APP" > /dev/null || { echo "no-field"; return 1; }
  sh_ input keyevent KEYCODE_MOVE_END $(printf 'KEYCODE_DEL %.0s' $(seq 1 6)) > /dev/null
  [ -n "$2" ] && sh_ input text "$2" > /dev/null
  sleep 0.5; hide_ime
  find_scroll_any any '(save limits)' --clickable > /dev/null; sleep 1.5
  tap_node any '(save)' --clickable > /dev/null && sleep 1.5
  home; open_limits user > /dev/null
  for _ in $(seq 1 8); do node_attr desc "limit $LIM_APP" > /dev/null && break; up_swipe; done
  limit_value; home
}
if [ -z "$LIM_APP" ]; then
  result limits INFO "no app to limit on this image"
else
  V="$(set_limit user 0)"; sleep 4
  if [ "$V" = 0 ] && [ "$(suspended_state "$LIM_APP")" = true ]; then result limits-block-without-password PASS "a 0-minute limit set without the password paused $LIM_APP at once"
  else result limits-block-without-password FAIL "field '$V', suspended=$(suspended_state "$LIM_APP")"; fi
  V="$(set_limit user 5)"
  if [ "$V" = 0 ] && [ "$(suspended_state "$LIM_APP")" = true ]; then result limits-raise-refused PASS "raising it without the password was refused; still 0 and paused"
  else result limits-raise-refused FAIL "field '$V', suspended=$(suspended_state "$LIM_APP")"; fi
  V="$(set_limit user "")"
  if [ "$V" = 0 ]; then result limits-remove-refused PASS "removing it without the password was refused"
  else result limits-remove-refused FAIL "field '$V'"; fi
  V="$(set_limit admin 1)"; sleep 4
  if [ "$V" = 1 ] && [ "$(suspended_state "$LIM_APP")" != true ]; then result limits-raise-with-password PASS "raised to 1 minute with the password; $LIM_APP unpaused"
  else result limits-raise-with-password FAIL "field '$V', suspended=$(suspended_state "$LIM_APP")"; fi
  # Use it until the minute runs out.
  T0=$(date +%s); PAUSED=0
  sh_ monkey -p "$LIM_APP" -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1; sleep 3; FL="$(focus)"
  while [ $(( $(date +%s) - T0 )) -lt 120 ]; do
    [ "$(suspended_state "$LIM_APP")" = true ] && { PAUSED=$(( $(date +%s) - T0 )); break; }
    sleep 3
  done
  shot limit-reached
  if [ "$PAUSED" -ge 50 ]; then result limits-time-up PASS "$LIM_APP (on screen: $FL) was paused ~${PAUSED} s after it opened with a 1-minute limit"
  elif [ "$PAUSED" -gt 0 ]; then result limits-time-up FAIL "paused after only ${PAUSED} s"
  else result limits-time-up FAIL "not paused within 120 s (on screen: $FL)"; fi
  home; sh_ monkey -p "$LIM_APP" -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1; sleep 3; F="$(focus)"
  if echo "$F" | grep -q "$LIM_APP/"; then result limits-relaunch-closed FAIL "$LIM_APP opened again: $F"; else result limits-relaunch-closed PASS "couldn't open it again ($F)"; fi
  home
  # A lockdown and its release mustn't unpause an app that is out of time.
  if [ "$(suspended_state "$LIM_APP")" = true ]; then
    expect_lockdown limits-lockdown "dumpsys deviceidle whitelist -$BLOCKER" "dumpsys deviceidle whitelist +$BLOCKER"
    if [ "$(suspended_state "$LIM_APP")" = true ]; then result limits-survive-lockdown-release PASS "still paused for its limit after the lockdown was released"
    else result limits-survive-lockdown-release FAIL "the lockdown release unpaused it"; fi
  else
    result limits-survive-lockdown-release INFO "not tested: the app wasn't out of time"
  fi
  V="$(set_limit admin "")"; sleep 4
  if [ -z "$V" ] && [ "$(suspended_state "$LIM_APP")" != true ]; then result limits-remove-with-password PASS "limit removed with the password; $LIM_APP back"
  else result limits-remove-with-password FAIL "field '$V', suspended=$(suspended_state "$LIM_APP")"; fi
fi

# ============================================================================================
# E4b. Daily limits in depth (2.9.1), on three plain test apps (SG limit A, B and C): lowering a
# limit without the password, the 5-minute warning, screen-off time, a restart straight after a
# pause, and two apps counted at once side by side in split screen.
# ============================================================================================
say "E4b: daily limits in depth"
LIMA=app.sgtest.lima; LIMB=app.sgtest.limb; LIMC=app.sgtest.limc; TA=app.sgtest.TestActivity
field_of() { # pkg -> its limit field's text on the open Limits screen (empty = no limit)
  local n="" t
  for _ in $(seq 1 8); do n="$(node_attr desc "limit $1")" && break; up_swipe; done
  [ -n "$n" ] || for _ in $(seq 1 8); do down_swipe; n="$(node_attr desc "limit $1")" && break; done
  [ -n "$n" ] || { echo "no-field"; return 1; }
  t="$(echo "$n" | grep -o "text='[^']*'" | sed "s/^text='//; s/'$//")"
  case "$t" in "no limit") echo "" ;; *) echo "$t" ;; esac
}
set_limits() { # admin|user "pkg=minutes ..." (nothing after = = no limit) -> "pkg=value" for each, read back after reopening
  local kv p v
  open_limits "$1" || { echo "not-opened"; return 1; }
  for kv in $2; do
    p="${kv%%=*}"; v="${kv#*=}"
    find_scroll_any desc "limit $p" > /dev/null || continue
    sh_ input keyevent KEYCODE_MOVE_END $(printf 'KEYCODE_DEL %.0s' $(seq 1 6)) > /dev/null
    [ -n "$v" ] && sh_ input text "$v" > /dev/null
    sleep 0.5; hide_ime
  done
  find_scroll_any any '(save limits)' --clickable > /dev/null; sleep 1.5
  tap_node any '(save)' --clickable > /dev/null && sleep 1.5
  home; open_limits user > /dev/null
  for kv in $2; do p="${kv%%=*}"; echo "$p=$(field_of "$p")"; done
  home
}
lim_of() { echo "$1" | tr ' ' '\n' | grep "^$2=" | head -1 | cut -d= -f2-; }   # set_limits output, pkg
limit_note() { # pkg -> title of Settings Gate's daily-limit notification for it (empty if none)
  sh_ dumpsys notification --noredact | awk -v t="tag=limit:$1 " '
    index($0, "NotificationRecord(") { on = index($0, t) > 0; if (on) seen = 1 }
    on && /android\.title=/ { sub(/.*android\.title=[A-Za-z.]+ \(/, ""); sub(/\)[[:space:]]*$/, ""); print; done = 1; exit }
    END { if (seen && !done) print "(showing; title not readable)" }'
}
wait_paused() { # pkg max-seconds -> seconds until paused (0 = not within the time)
  local t0; t0=$(date +%s)
  while [ $(( $(date +%s) - t0 )) -lt "$2" ]; do
    [ "$(suspended_state "$1")" = true ] && { echo $(( $(date +%s) - t0 )); return 0; }
    sleep 2
  done
  echo 0
}
task_line() { # pkg -> the line of the task its activity is in (the last task line before it)
  sh_ dumpsys activity activities | awk -v p=" $1/" '/Task\{[0-9a-f]+ #[0-9]+ /{t=$0} index($0, "ActivityRecord{") && index($0, p) && t != "" {print t; exit}'
}
task_id() { task_line "$1" | grep -oE '#[0-9]+' | head -1 | tr -d '#'; }
shown_in() { task_line "$1" | grep 'visible=true' | grep -qE "mode=($2)"; }   # pkg windowing-mode
SPLIT_HOW=""
enter_split() { # first-pkg second-pkg: both on screen side by side
  local tid
  home; sh_ am start -W -n "$1/$TA" > /dev/null; sleep 1.5
  sh_ am start -W -n "$2/$TA" > /dev/null; sleep 1.5
  tid="$(task_id "$1")"; [ -n "$tid" ] || { SPLIT_HOW="no task for $1"; return 1; }
  # Android's window manager shell can move a task into split screen next to the one in front.
  SPLIT_HOW="WMShell splitscreen moveToSideStage $tid: $(sh_ dumpsys activity service SystemUIService WMShell splitscreen moveToSideStage "$tid" 0 | tr '\n' ' ' | cut -c1-100)"
  sleep 3
  shown_in "$1" multi-window && shown_in "$2" multi-window && return 0
  # Or launch it "adjacent" (FLAG_ACTIVITY_LAUNCH_ADJACENT) from the other one.
  sh_ am start -W -n "$2/$TA" > /dev/null; sleep 1
  SPLIT_HOW="$SPLIT_HOW; launch adjacent: $(sh_ am start -W -f 0x10001000 -n "$1/$TA" | grep -iE 'error|warn' | head -1 | cut -c1-80)"
  sleep 3
  shown_in "$1" multi-window && shown_in "$2" multi-window
}
paused_list() { local p; for p in "$@"; do printf '%s=%s ' "${p##*.}" "$(suspended_state "$p")"; done; }

if ! installed "$LIMA" || ! installed "$LIMB" || ! installed "$LIMC"; then
  result limits-test-apps INFO "the plain test apps (app.sgtest.lima/limb/limc) aren't installed"
else
  # 1. Lowering a limit needs no password; 30 -> 10 must stick.
  V="$(set_limits admin "$LIMA=30")"
  if [ "$(lim_of "$V" "$LIMA")" != 30 ]; then result limits-lower-without-password FAIL "couldn't set 30 min with the password first: $V"
  else
    V="$(set_limits user "$LIMA=10")"
    if [ "$(lim_of "$V" "$LIMA")" = 10 ] && [ "$(suspended_state "$LIMA")" != true ]; then
      result limits-lower-without-password PASS "an existing 30-minute limit was lowered to 10 without the password; the app still opens"
    else result limits-lower-without-password FAIL "after lowering: $V, suspended=$(suspended_state "$LIMA")"; fi
  fi

  # 2. The warning: a 6-minute limit, nothing used yet today, so "5 minutes left" after about 1 minute.
  V="$(set_limits user "$LIMA=6")"; N0="$(limit_note "$LIMA")"
  sh_ am start -W -n "$LIMA/$TA" > /dev/null; T0=$(date +%s); WARN=0; TITLE=""
  while [ $(( $(date +%s) - T0 )) -lt 110 ]; do
    TITLE="$(limit_note "$LIMA")"; [ -n "$TITLE" ] && { WARN=$(( $(date +%s) - T0 )); break; }
    sleep 2
  done
  WP="$(suspended_state "$LIMA")"
  sh_ cmd statusbar expand-notifications > /dev/null; sleep 1.5; shot limit-warning; sh_ cmd statusbar collapse > /dev/null
  home
  if [ "$(lim_of "$V" "$LIMA")" != 6 ]; then result limits-warning FAIL "couldn't lower the limit to 6 min: $V"
  elif [ -n "$N0" ]; then result limits-warning FAIL "a limit notification was already showing before the app was used: $N0"
  elif [ "$WARN" -ge 40 ] && echo "$TITLE" | grep -qi "5 minutes left" && [ "$WP" != true ]; then
    result limits-warning PASS "after ~${WARN} s of a 6-minute limit: \"$TITLE\"; the app kept running"
  elif [ "$WARN" -gt 0 ]; then result limits-warning FAIL "after ${WARN} s: \"$TITLE\" (paused=$WP)"
  else result limits-warning FAIL "no warning within 110 s (paused=$WP)"; fi

  # 3. Screen-off time: about a minute of a 2-minute limit is left. 80 s with the screen off must
  # not use it up; back on screen, it runs out after about a minute more.
  V="$(set_limits user "$LIMA=2")"
  sh_ am start -W -n "$LIMA/$TA" > /dev/null; sleep 2
  sh_ svc power stayon false > /dev/null; sh_ input keyevent KEYCODE_SLEEP > /dev/null; sleep 80
  OFFP="$(suspended_state "$LIMA")"
  sh_ svc power stayon true > /dev/null; sh_ input keyevent KEYCODE_WAKEUP > /dev/null; sh_ wm dismiss-keyguard > /dev/null; sleep 2
  WAKEP="$(suspended_state "$LIMA")"
  focus | grep -q "$LIMA/" || sh_ am start -W -n "$LIMA/$TA" > /dev/null
  PAUSED="$(wait_paused "$LIMA" 120)"
  if [ "$(lim_of "$V" "$LIMA")" != 2 ]; then result limits-screen-off-not-counted FAIL "couldn't lower the limit to 2 min: $V"
  elif [ "$OFFP" = true ] || [ "$WAKEP" = true ]; then result limits-screen-off-not-counted FAIL "paused while the screen was off (after 80 s: $OFFP; on waking: $WAKEP)"
  elif [ "$PAUSED" -ge 25 ]; then result limits-screen-off-not-counted PASS "80 s on screen behind a switched-off screen weren't counted; back on, it ran out ~${PAUSED} s later"
  elif [ "$PAUSED" -gt 0 ]; then result limits-screen-off-not-counted FAIL "ran out only ${PAUSED} s after waking"
  else result limits-screen-off-not-counted FAIL "never ran out on screen within 120 s"; fi

  # 4. A restart seconds after it ran out must not give it back its time.
  if [ "$PAUSED" -gt 0 ]; then
    adb reboot; wait_boot; sleep 25
    RP1="$(suspended_state "$LIMA")"; sleep 15; RP2="$(suspended_state "$LIMA")"
    home; sh_ am start -W -n "$LIMA/$TA" > /dev/null; sleep 2; F="$(focus)"; shot limit-after-restart; home
    if [ "$RP1" = true ] && [ "$RP2" = true ] && ! echo "$F" | grep -q "$LIMA/"; then
      result limits-paused-after-restart PASS "restarted seconds after its time ran out: still paused 25 and 40 s after the restart; opening it showed $F"
    else result limits-paused-after-restart FAIL "after the restart: paused=$RP1 then $RP2; opening it showed $F"; fi
  else
    result limits-paused-after-restart INFO "not tested: the app never ran out"
  fi

  # 5. Several apps at once, side by side: B and C get 1 minute each and share the screen in split
  # screen, one of them without the focus. Both must run out at about the same time.
  V="$(set_limits user "$LIMB=1 $LIMC=1")"
  if [ "$(lim_of "$V" "$LIMB")" != 1 ] || [ "$(lim_of "$V" "$LIMC")" != 1 ]; then
    result limits-split-screen FAIL "couldn't set the limits: $V"; result limits-several-apps FAIL "couldn't set the limits: $V"
  elif enter_split "$LIMC" "$LIMB"; then
    T0=$(date +%s)
    sh_ input tap $((SW / 2)) $((SH * 3 / 4)) > /dev/null; sleep 1; FS="$(focus)"
    echo "$FS" | grep -q "$LIMB/" || { sh_ input tap $((SW / 2)) $((SH / 4)) > /dev/null; sleep 1; FS="$(focus)"; }
    shot limits-split
    sh_ dumpsys activity activities | grep -E 'Task\{' > "$OUT/limits-split-tasks.txt"
    PB=0; PC=0; REOPEN=""
    while [ $(( $(date +%s) - T0 )) -lt 120 ]; do
      [ "$PB" = 0 ] && [ "$(suspended_state "$LIMB")" = true ] && PB=$(( $(date +%s) - T0 ))
      [ "$PC" = 0 ] && [ "$(suspended_state "$LIMC")" = true ] && PC=$(( $(date +%s) - T0 ))
      [ "$PB" -gt 0 ] && [ "$PC" -gt 0 ] && break
      # The first to run out is closed by the watchdog, which can take the shared screen with it;
      # the other then isn't on screen, so isn't counted, until it's opened again, as a person would.
      if [ -z "$REOPEN" ] && { [ "$PB" -gt 0 ] || [ "$PC" -gt 0 ]; }; then
        FIRST=$PB; OTHER=$LIMC; [ "$PB" = 0 ] && { FIRST=$PC; OTHER=$LIMB; }
        if [ $(( $(date +%s) - T0 - FIRST )) -ge 6 ] \
          && ! sh_ dumpsys activity activities | grep -E "Task\{.*$OTHER.*visible=true" > /dev/null; then
          sh_ am start -n "$OTHER/$TA" > /dev/null
          REOPEN="; ${OTHER##*.} was opened again after the other ran out and closed the shared screen"
        fi
      fi
      sleep 2
    done
    sh_ am force-stop "$LIMB" > /dev/null; sh_ am force-stop "$LIMC" > /dev/null; home
    D=$(( PB > PC ? PB - PC : PC - PB )); MAXD=15; [ -n "$REOPEN" ] && MAXD=25
    if [ "$PB" -ge 35 ] && [ "$PC" -ge 35 ] && [ "$D" -le "$MAXD" ]; then
      result limits-split-screen PASS "B and C side by side (focus: $FS): both counted at once, out of time after ~${PB} s and ~${PC} s$REOPEN"
    else result limits-split-screen FAIL "side by side (focus: $FS): B paused after ${PB} s, C after ${PC} s (0 = not within 120 s)"; fi
    PL="$(paused_list "$LIMA" "$LIMB" "$LIMC")"
    if [ "$PB" -gt 0 ] && [ "$PC" -gt 0 ] && [ "$(suspended_state "$LIMA")" = true ]; then
      result limits-several-apps PASS "three apps out of time at once, each on its own clock ($PL)"
    else result limits-several-apps FAIL "$PL"; fi
  else
    result limits-split-screen INFO "couldn't put two apps side by side on this image ($SPLIT_HOW)"
    sh_ dumpsys activity service SystemUIService WMShell help > "$OUT/wmshell-help.txt" 2>&1
    sh_ dumpsys activity activities | grep -E 'Task\{' > "$OUT/limits-split-tasks.txt"
    # One after the other instead: C must still have its own minute after B's ran out.
    home; sh_ am start -W -n "$LIMB/$TA" > /dev/null; PB="$(wait_paused "$LIMB" 110)"
    home; sh_ am start -W -n "$LIMC/$TA" > /dev/null; PC="$(wait_paused "$LIMC" 110)"; home
    PL="$(paused_list "$LIMA" "$LIMB" "$LIMC")"
    if [ "$PB" -ge 35 ] && [ "$PC" -ge 35 ] && [ "$(suspended_state "$LIMA")" = true ]; then
      result limits-several-apps PASS "B ran out after ~${PB} s, then C still had its own minute (~${PC} s); three apps out of time at once ($PL)"
    else result limits-several-apps FAIL "B after ${PB} s, C after ${PC} s (0 = not within 110 s): $PL"; fi
  fi
fi

# ============================================================================================
# E4c. A forced restart straight after a lockdown starts (2.9.1). Android keeps a new pause in
# memory for several seconds before writing it down, so after the restart the lockdown must pause
# everything again instead of trusting its own list.
# ============================================================================================
say "E4c: restart straight after a lockdown"
in_lockdown && release_lockdown
sh_ dumpsys deviceidle whitelist -"$BLOCKER" > /dev/null
if wait_lockdown 25; then
  adb reboot; wait_boot
  if wait_lockdown 45; then result lockdown-after-forced-restart PASS "restarted within a second of the lockdown starting; everything was paused again after the restart"
  else result lockdown-after-forced-restart FAIL "the lockdown's pauses were gone after the restart ($LD_APP paused=$(suspended_state "$LD_APP"))"; fi
else
  result lockdown-after-forced-restart FAIL "no lockdown within 25 s of taking the blocker off the battery exemptions"
fi
sh_ dumpsys deviceidle whitelist +"$BLOCKER" > /dev/null; sleep 4
release_lockdown
in_lockdown && { sleep 5; release_lockdown; }
if in_lockdown; then result lockdown-after-forced-restart-release FAIL "still locked down after restoring and releasing"
else result lockdown-after-forced-restart-release PASS "restored, then released with the password"; fi

# ============================================================================================
# E6. Foreground-service log (2.9, information only): the blocker's foreground service starts and
# stops; Blocker status lists both, and no lockdown starts.
# ============================================================================================
say "E6: foreground-service log"
open_status() {
  open_app; tap_scroll id "$PKG:id/blockerStatus" > /dev/null
  for _ in $(seq 1 10); do focus | grep -q StatusActivity && { sleep 3; return 0; }; sleep 0.5; done
  return 1
}
lock_all; in_lockdown && release_lockdown
sh_ am start-foreground-service -n "$BLOCKER/app.sgtest.BlockerFgs" > /dev/null 2>&1; sleep 45
sh_ am stopservice -n "$BLOCKER/app.sgtest.BlockerFgs" > /dev/null 2>&1; sleep 45
if open_status; then
  dump && cp "$DUMP" "$OUT/status-fgs.xml"; shot status-fgs
  SS="$(node_attr id "$PKG:id/statusSummary")"
  SL=""; for _ in 1 2 3 4; do SL="$(node_attr id "$PKG:id/statusLog")" && break; up_swipe; dump > /dev/null; done
  # 2.9.2: battery exemption shown for Settings Gate and each protected app (the setup exempts the blocker).
  SGX=no; sh_ dumpsys deviceidle whitelist | grep -q "app.settingsgate" && SGX=yes
  if echo "$SS" | grep -q "Battery: exempt from optimisation" \
     && { { [ "$SGX" = yes ] && echo "$SS" | grep -q "Settings Gate: exempt"; } || { [ "$SGX" = no ] && echo "$SS" | grep -q "Settings Gate: NOT exempt" && node_attr id "$PKG:id/statusBattery" > /dev/null; }; }; then
    result status-battery PASS "Blocker status shows the blocker exempt from battery optimisation and Settings Gate's own state (exempt: $SGX)"
  else result status-battery FAIL "summary: $(echo "$SS" | grep -o "text='[^']*'" | cut -c1-240)"; fi
  if echo "$SL" | grep -q "foreground service BlockerFgs started" && echo "$SL" | grep -q "foreground service BlockerFgs stopped"; then
    result fgs-log PASS "Blocker status logged the blocker's foreground service starting and stopping; summary: $(echo "$SS" | grep -o 'Foreground service BlockerFgs[^&]*' | head -1 | cut -c1-80)"
  elif echo "$SS$SL" | grep -q "needs usage access"; then result fgs-log FAIL "no usage access"
  else result fgs-log FAIL "log: $(echo "$SL" | grep -o "text='[^']*'" | cut -c1-200)"; fi
else
  result fgs-log FAIL "Blocker status didn't open ($(focus))"
fi
home
if in_lockdown; then result fgs-no-lockdown FAIL "a stopped foreground service started a lockdown"; release_lockdown
else result fgs-no-lockdown PASS "information only: no lockdown"; fi

# 2.9.2: a service that starts and stops over and over gets one line per burst, not one per event.
for _ in $(seq 1 6); do
  sh_ am start-foreground-service -n "$BLOCKER/app.sgtest.BlockerFgs" > /dev/null 2>&1; sleep 1
  sh_ am stopservice -n "$BLOCKER/app.sgtest.BlockerFgs" > /dev/null 2>&1; sleep 1
done
sleep 40
if open_status; then
  SL=""; for _ in 1 2 3 4; do SL="$(node_attr id "$PKG:id/statusLog")" && break; up_swipe; dump > /dev/null; done
  dump && cp "$DUMP" "$OUT/status-fgs-burst.xml"
  BL="$(echo "$SL" | grep -oE "foreground service BlockerFgs started [0-9]+ times? since [0-9:]+" | head -1)"
  NIND="$(echo "$SL" | grep -oE "foreground service BlockerFgs (started|stopped)([^ ]|$)" | wc -l)"
  if [ -n "$BL" ] && [ "$NIND" -le 6 ]; then result fgs-burst-folded PASS "6 quick starts and stops: \"$BL\" ($NIND single lines in all, the earlier test's included)"
  else result fgs-burst-folded FAIL "burst line: ${BL:-none}; single lines: $NIND"; fi
else
  result fgs-burst-folded FAIL "Blocker status didn't open ($(focus))"
fi
home

# 2.9.2: auto-expect. Settings Gate exempted from battery optimisation (as the Blocker status button
# or adb does) gets "Battery: exempt" ticked by itself; losing it while locked starts the lockdown.
say "E6c: Settings Gate's own battery exemption"
lock_all; in_lockdown && release_lockdown
sh_ dumpsys deviceidle whitelist +"$PKG" > /dev/null; sleep 40
if open_status; then
  SL=""; for _ in 1 2 3 4; do SL="$(node_attr id "$PKG:id/statusLog")" && break; up_swipe; done
  if echo "$SL" | grep -q "Settings Gate: exempt from battery optimisation, now expected"; then
    result self-battery-auto-expect PASS "exempted: Blocker status logged that it's now expected"
  else result self-battery-auto-expect FAIL "no auto-expect line: $(echo "$SL" | grep -o "text='[^']*'" | cut -c1-200)"; fi
else result self-battery-auto-expect FAIL "Blocker status didn't open ($(focus))"; fi
home
sh_ dumpsys deviceidle whitelist -"$PKG" > /dev/null
if wait_lockdown 30; then result self-battery-lost-lockdown PASS "Settings Gate's exemption removed while locked: lockdown started"
else result self-battery-lost-lockdown FAIL "exemption removed while locked, no lockdown within 30 s"; fi
sh_ dumpsys deviceidle whitelist +"$PKG" > /dev/null; sleep 4
release_lockdown
in_lockdown && { sleep 5; release_lockdown; }
if in_lockdown; then result self-battery-release FAIL "still locked down after restoring and releasing"
else result self-battery-release PASS "exemption back, lockdown released"; fi

# ============================================================================================
# E7. Running (2.9, ticked by hand). Tick it for the blocker in Admin options, then stop the
# blocker's service (the app disables its own service component). Android may switch it off in
# Settings itself, which is the ordinary switched-off lockdown; either way a lockdown must start,
# Blocker status must show it, and once it can run again the restore session must end it.
# ============================================================================================
say "E7: blocker not running"
lock_all; in_lockdown && release_lockdown
tick_running() {
  enter_password "$PW" admin
  for _ in $(seq 1 20); do focus | grep -q AdminActivity && break; sleep 0.5; done
  focus | grep -q AdminActivity || return 1
  find_scroll_any text '(running: accessibility service.*)' || return 1
  sleep 0.5; dump && find_node text '(running: accessibility service.*)' | grep -q "checked=True\|checked=true" || return 1
  find_scroll "$PKG:id/saveExpected" || return 1
  sleep 1.5; tap_node any '(save anyway)' --clickable > /dev/null; sleep 1
  for _ in $(seq 1 6); do node_attr id "$PKG:id/protectedStatus" | grep -q "running $BLOCKER_A11Y" && return 0; down_swipe; done
  return 1
}
if tick_running; then result running-tick PASS "Running ticked for the blocker in Admin options and saved"; else result running-tick FAIL "couldn't tick and save Running ($(focus))"; fi
home
sh_ am broadcast -n "$BLOCKER/app.sgtest.Control" -a app.sgtest.STOP_A11Y > /dev/null 2>&1
sleep 5
ON0="$(has_a11y "$BLOCKER_A11Y" && echo on || echo off)"
T0=$(date +%s); LD=""
for _ in $(seq 1 80); do in_lockdown && { LD=$(( $(date +%s) - T0 + 5 )); break; }; sleep 5; done
RC="$(timeout 20 adb logcat -d -s SettingsGate:W 2> /dev/null | grep -c "reconnected $BLOCKER")"
if [ "$ON0" = off ] && [ -n "$LD" ]; then result not-running-lockdown PASS "Android switched the stopped service off in Settings itself: the ordinary lockdown after ~${LD} s"
elif [ -n "$LD" ] && [ "$LD" -ge 150 ]; then result not-running-lockdown PASS "service still switched on but not running: reconnected $RC times, lockdown after ~${LD} s (3-minute grace)"
elif [ -n "$LD" ]; then result not-running-lockdown FAIL "lockdown after only ${LD} s with the service still switched on (reconnected $RC times)"
else result not-running-lockdown FAIL "no lockdown within 400 s (service $ON0 in Settings, reconnected $RC times)"; fi
if open_status; then
  dump && cp "$DUMP" "$OUT/status-not-running.xml"; shot status-not-running
  SS="$(node_attr id "$PKG:id/statusSummary")"
  if echo "$SS" | grep -qE "NOT running|switched off"; then result not-running-status PASS "Blocker status shows the service $(echo "$SS" | grep -oE 'NOT running[^\\]*|switched off' | head -1)"
  else result not-running-status FAIL "summary: $(echo "$SS" | grep -o "text='[^']*'" | cut -c1-160)"; fi
fi
home
sh_ dumpsys accessibility > "$OUT/a11y-e7.txt" 2>&1
if [ -n "$LD" ]; then
  open_app
  if tap_scroll id "$PKG:id/restore"; then
    sleep 3; UPR="$(uptime_s)"
    sh_ am broadcast -n "$BLOCKER/app.sgtest.Control" -a app.sgtest.START_A11Y > /dev/null 2>&1; sleep 2
    for _ in 1 2 3; do tap_scroll any '(switch on: (running|accessibility).*)' --clickable > /dev/null || break; sleep 3; quick_rebooted "$UPR" && break
      focus | grep -q RestoreActivity || { sh_ input keyevent KEYCODE_BACK > /dev/null; sleep 1; }; done
    wait_restart "$UPR"
    if [ "$REBOOTED" = 1 ]; then wait_boot
      if in_lockdown; then result not-running-restore FAIL "restarted but still locked down"
      else result not-running-restore PASS "running again: lockdown over, phone restarted"; fi
    else
      sh_ dumpsys accessibility > "$OUT/a11y-e7-restore.txt" 2>&1
      result not-running-restore FAIL "no restart once it could run again (see a11y-e7-restore.txt)"; tap_node id "$PKG:id/restoreLeave" > /dev/null; sleep 2; release_lockdown
    fi
  else
    result not-running-restore FAIL "Restore permissions button not found"; release_lockdown
  fi
fi
sh_ am broadcast -n "$BLOCKER/app.sgtest.Control" -a app.sgtest.START_A11Y > /dev/null 2>&1
in_lockdown && release_lockdown
lock_all

# ============================================================================================
# E8. Diagnostics (2.9): diagnostics mode's notification captures the screen's layout, and Blocker
# status saves one report to Downloads with every section, the capture, and never the password.
# ============================================================================================
say "E8: diagnostics"
diag_files() { sh_ ls -1 /sdcard/Download/ 2> /dev/null | tr -d '\r' | grep '^SettingsGate-diagnostics-'; }
if open_status && tap_scroll id "$PKG:id/statusDiagMode"; then
  sleep 1; MODE="$(node_attr id "$PKG:id/statusDiagMode" | grep -o "text='[^']*'")"
  home; sh_ am start -a android.settings.ACCESSIBILITY_SETTINGS > /dev/null; sleep 3
  sh_ cmd statusbar expand-notifications > /dev/null; sleep 2; shot diag-shade
  if tap_node any '(capture screen)' --clickable; then CAP=1; sleep 4; else CAP=0; dump && cp "$DUMP" "$OUT/diag-shade.xml"; sh_ cmd statusbar collapse > /dev/null; fi
  home
  N0="$(diag_files | wc -l)"
  open_status; tap_scroll id "$PKG:id/statusDiagSave" > /dev/null
  for _ in $(seq 1 30); do [ "$(diag_files | wc -l)" -gt "$N0" ] && break; sleep 1; done
  sleep 3; shot diag-share; home
  F="$(diag_files | tail -1)"
  if [ -n "$F" ] && [ "$(diag_files | wc -l)" -gt "$N0" ]; then
    sh_ cat "/sdcard/Download/$F" > "$OUT/diagnostics-report.txt"
    SZ="$(wc -c < "$OUT/diagnostics-report.txt" | tr -d ' ')"
    MISS=""
    for sec in "==== Device ====" "==== Settings Gate state ====" "==== Android policy now ====" "==== Accessibility ====" \
               "==== Protected apps ====" "==== Usage events" "==== Daily limits ====" "==== Screen captures ====" "==== Settings Gate's kept log ===="; do
      grep -qF "$sec" "$OUT/diagnostics-report.txt" || MISS="$MISS [$sec]"
    done
    if [ -z "$MISS" ] && [ "$SZ" -gt 5000 ]; then result diag-report PASS "Download/$F, ${SZ} bytes, every section present"
    else result diag-report FAIL "Download/$F, ${SZ} bytes, missing:$MISS"; fi
    if [ "$CAP" = 1 ] && grep -q "^=== screen" "$OUT/diagnostics-report.txt" && grep -q "com.android.settings" "$OUT/diagnostics-report.txt"; then
      result diag-screen PASS "the notification's Capture screen wrote down the Accessibility page's views"
    else result diag-screen FAIL "capture button tapped=$CAP; no screen capture of Settings in the report"; fi
    if grep -qF "$PW" "$OUT/diagnostics-report.txt"; then result diag-no-password FAIL "the report contains the password"
    else result diag-no-password PASS "the password isn't in the report"; fi
  else
    result diag-report FAIL "no new report in Downloads ($(diag_files | tr '\n' ' '))"
  fi
  open_status && tap_scroll id "$PKG:id/statusDiagMode" > /dev/null; home
else
  result diag-report FAIL "Blocker status or its diagnostics button not found ($(focus))"
fi

# ============================================================================================
# E5. Idle CPU: Settings Gate's process over 2 minutes with the screen on (home screen), then 2
# minutes with it off. The guard samples the screen every 3 seconds.
# ============================================================================================
say "E5: idle CPU"
cpu_ticks() { local pid; pid="$(sh_ pidof "$PKG" | awk '{print $1}')"; [ -n "$pid" ] && sh_ cat "/proc/$pid/stat" | awk '{print $14 + $15}'; }
home
C0="$(cpu_ticks)"; sleep 120; C1="$(cpu_ticks)"
sh_ svc power stayon false > /dev/null; sh_ input keyevent KEYCODE_SLEEP > /dev/null; sleep 2
C2="$(cpu_ticks)"; sleep 120; C3="$(cpu_ticks)"
sh_ svc power stayon true > /dev/null; sh_ input keyevent KEYCODE_WAKEUP > /dev/null; sh_ wm dismiss-keyguard > /dev/null; sleep 2
if [ -n "$C0" ] && [ -n "$C1" ] && [ -n "$C2" ] && [ -n "$C3" ]; then
  ON=$(( (C1 - C0) * 10 / 2 )); OFF=$(( (C3 - C2) * 10 / 2 ))   # ticks are 10 ms: ms per minute
  MSG="screen on: ${ON} ms of CPU per minute ($(awk -v m="$ON" 'BEGIN{printf "%.2f", m/600}')%); screen off: ${OFF} ms per minute"
  if [ "$ON" -gt 1800 ]; then result idle-cpu FAIL "$MSG"; else result idle-cpu PASS "$MSG"; fi
else
  result idle-cpu INFO "couldn't read the process's CPU time ($C0/$C1/$C2/$C3)"
fi

# ============================================================================================
# E10. Blocked sites (2.10): Chrome's managed block list, other browsers paused while any site is
# blocked, no unblocking without the password.
# ============================================================================================
say "E10: blocked sites"
BROWSER=app.sgtest.browser
CHROME=com.android.chrome
if ! sh_ pm path "$CHROME" | grep -q package:; then
  result sites INFO "no Chrome on this image"
else
  # Chrome's first-run screens would cover the page: skip them (debuggable emulator only).
  sh_ "echo 'chrome --disable-fre --no-default-browser-check --no-first-run' > /data/local/tmp/chrome-command-line" > /dev/null
  sh_ am set-debug-app --persistent "$CHROME" > /dev/null 2>&1
  sh_ pm grant "$CHROME" android.permission.POST_NOTIFICATIONS > /dev/null 2>&1   # no notification prompt
  sh_ am force-stop "$CHROME" > /dev/null
  chrome_page() { # url name -> blocked | open | other: <focus>
    sh_ am start -W -a android.intent.action.VIEW -d "$1" -p "$CHROME" > /dev/null 2>&1; sleep 7
    # Chrome's own first-use prompts (notifications, sign-in) sit over the page: dismiss them.
    for _ in 1 2 3; do
      dump > /dev/null
      tap_node any '(no thanks|not now|skip|use without an account|got it)' --clickable > /dev/null || break
      sleep 2
    done
    dump > /dev/null; cp "$DUMP" "$OUT/sites-$2.xml"; shot "sites-$2"
    if grep -qiE "BLOCKED_BY_ADMINISTRATOR|is blocked|blocked by your|doesn.t allow you to view" "$DUMP"; then echo blocked
    elif focus | grep -q "$CHROME"; then echo open
    else echo "other: $(focus)"; fi
  }
  B0="$(suspended_state "$BROWSER")"
  P0="$(chrome_page https://www.example.com/page before)"; home   # Chrome is running from here on
  open_app; tap_scroll id "$PKG:id/sites" > /dev/null
  for _ in $(seq 1 20); do focus | grep -q SitesActivity && break; sleep 0.5; done
  type_into sitesNew "https://www.example.com/" > /dev/null
  tap_node id "$PKG:id/sitesAdd" > /dev/null; sleep 1.5
  tap_node any '(block)' --clickable > /dev/null; sleep 2   # the question's Block button
  LISTED=""; dump > /dev/null && find_node text '(example\.com)' > /dev/null && LISTED=yes
  NOUN=yes; find_node desc '(unblock example\.com)' > /dev/null && NOUN=""
  home
  if [ -n "$LISTED" ] && [ -n "$NOUN" ]; then result sites-add PASS "typed https://www.example.com/ without the password: listed as example.com, no Unblock button"
  else result sites-add FAIL "listed=${LISTED:-no}, Unblock offered without the password=$([ -n "$NOUN" ] && echo no || echo yes)"; fi
  BP=""; for _ in $(seq 1 12); do [ "$(suspended_state "$BROWSER")" = true ] && { BP=yes; break; }; sleep 2; done
  if [ "$B0" != false ]; then result sites-pause-browsers INFO "the stand-in browser wasn't installed or was already paused ($B0)"
  elif [ -n "$BP" ]; then result sites-pause-browsers PASS "blocking a site paused the other browser (SG test browser)"
  else result sites-pause-browsers FAIL "the other browser stayed unpaused"; fi
  # Chrome was running in the background: the new list must reach it without a restart.
  P1="$(chrome_page https://www.example.com/page blocked)"; home
  P2="$(chrome_page https://example.org/ control)"; home
  if [ "$P0" = blocked ]; then result sites-chrome-blocked FAIL "www.example.com/page was blocked before anything was added"
  elif [ "$P1" = blocked ] && [ "$P2" != blocked ]; then
    result sites-chrome-blocked PASS "Chrome (already running) showed its blocked page for www.example.com/page; example.org opened ($P2)"
  else
    sh_ am force-stop "$CHROME" > /dev/null
    P1B="$(chrome_page https://www.example.com/page blocked-after-restart)"; home
    result sites-chrome-blocked FAIL "www.example.com/page: $P1 (after restarting Chrome: $P1B); example.org: $P2"
  fi
  # 2.11: the same site names are blocked for every app by Settings Gate's DNS-only VPN, which it
  # makes the always-on VPN with VPN settings locked. (adb's shell goes through it like an app.)
  always_on() { sh_ settings get secure always_on_vpn_app | tr -d '\r'; }
  lookup() { sh_ ping -c 1 -W 3 "$1" 2>&1 | head -1 | cut -c1-90; }
  VPN=""; for _ in $(seq 1 15); do [ "$(always_on)" = "$PKG" ] && { VPN=yes; break; }; sleep 2; done
  sleep 3; restrictions
  R1="$(lookup www.example.com)"; R2="$(lookup example.org)"
  { sh_ dumpsys connectivity | grep -iE "VPN|DnsAddresses" | head -20; timeout 20 adb logcat -d -s SettingsGate:W | grep -i "site filter" | tail -20; } > "$OUT/sites-vpn.txt" 2>&1
  if [ -z "$VPN" ]; then result sites-vpn FAIL "Settings Gate didn't become the always-on VPN (always-on: $(always_on))"
  elif ! eff_has no_config_vpn; then result sites-vpn FAIL "always-on VPN on, but VPN settings weren't locked"
  elif echo "$R1" | grep -qiE "unknown host|bad address|not known"; then
    if echo "$R2" | grep -q "^PING"; then result sites-vpn PASS "always-on VPN with VPN settings locked; www.example.com doesn't resolve for other apps ($R1); example.org does"
    else result sites-vpn INFO "www.example.com blocked for other apps, but example.org didn't resolve either ($R2): no network here?"; fi
  else result sites-vpn FAIL "www.example.com still resolves for other apps: $R1"; fi
  # Unblock with the password.
  enter_password "$PW" admin
  for _ in $(seq 1 20); do focus | grep -q AdminActivity && break; sleep 0.5; done
  tap_scroll id "$PKG:id/adminSites" > /dev/null
  for _ in $(seq 1 20); do focus | grep -q SitesActivity && break; sleep 0.5; done
  tap_node desc '(unblock example\.com)' > /dev/null; sleep 2; home
  BU=""; for _ in $(seq 1 12); do [ "$(suspended_state "$BROWSER")" = false ] && { BU=yes; break; }; sleep 2; done
  P3="$(chrome_page https://www.example.com/page unblocked)"; home
  if [ -n "$BU" ] && [ "$P3" != blocked ]; then result sites-unblock PASS "with the password: example.com unblocked in Chrome ($P3), the other browser unpaused"
  else result sites-unblock FAIL "other browser unpaused=${BU:-no}; Chrome: $P3"; fi
  VOFF=""; for _ in $(seq 1 15); do V="$(always_on)"; { [ -z "$V" ] || [ "$V" = null ]; } && { VOFF=yes; break; }; sleep 2; done
  sleep 2; restrictions; R3="$(lookup www.example.com)"
  if [ -z "$VOFF" ]; then result sites-vpn-off FAIL "the always-on VPN stayed on with nothing blocked ($(always_on))"
  elif eff_has no_config_vpn; then result sites-vpn-off FAIL "VPN off, but VPN settings stayed locked"
  elif echo "$R3" | grep -q "^PING"; then result sites-vpn-off PASS "nothing blocked: the VPN went away, VPN settings unlocked, www.example.com resolves ($R3)"
  elif echo "$R2" | grep -q "^PING"; then result sites-vpn-off FAIL "the VPN went away but www.example.com still doesn't resolve: $R3"
  else result sites-vpn-off INFO "the VPN went away; no network to check lookups ($R3)"; fi
  sh_ am force-stop "$CHROME" > /dev/null
fi

# ============================================================================================
# E9. Daily limits across a second restart, in a pop-up window, and at midnight (2.9.1). Last,
# because it restarts with freeform windows switched on and moves the clock forward.
# ============================================================================================
say "E9: daily limits after a restart, in a pop-up, at midnight"
if installed "$LIMA"; then
  sh_ settings put global enable_freeform_support 1 > /dev/null
  sh_ settings put global force_resizable_activities 1 > /dev/null
  if [ "$SDK" = 35 ]; then   # the Android 15 emulator gives phones freeform windows only with desktop windowing on
    adb root > /dev/null 2>&1; sleep 3; timeout 60 adb wait-for-device
    sh_ setprop persist.wm.debug.desktop_mode true > /dev/null
    sh_ setprop persist.wm.debug.desktop_mode_enforce_device_restrictions false > /dev/null
  fi
  PRE="$(paused_list "$LIMA" "$LIMB" "$LIMC")"
  SGW=no; sh_ dumpsys deviceidle whitelist | grep -q "app.settingsgate" && SGW=yes
  adb reboot; wait_boot; sleep 20
  POST="$(paused_list "$LIMA" "$LIMB" "$LIMC")"
  # The battery exemption E6c gave Settings Gate (as adb's deviceidle whitelist does) must survive.
  if [ "$SGW" = yes ]; then
    if sh_ dumpsys deviceidle whitelist | grep -q "app.settingsgate"; then result battery-exemption-survives-restart PASS "Settings Gate was still exempt after the restart"
    else result battery-exemption-survives-restart FAIL "the exemption was gone after the restart"; fi
  fi
  if [ "$POST" = "$PRE" ] && echo "$PRE" | grep -q "=true"; then result limits-second-restart PASS "out-of-time apps stayed paused through another restart: $POST"
  elif [ "$POST" = "$PRE" ]; then result limits-second-restart INFO "nothing was paused before the restart: $PRE"
  else result limits-second-restart FAIL "before: $PRE; after: $POST"; fi

  # Pop-up view: the app in a floating window over the home screen must be counted.
  if [ -n "$LIM_APP" ]; then
    # Warm-up: the emulator's first freeform window after a restart can hang its System UI (seen on
    # 16), and Android then treats the phone as locked, so nothing would count.
    sh_ am start --windowingMode 5 -n "$SETTINGS/.Settings" > /dev/null; sleep 6
    sh_ am force-stop "$SETTINGS" > /dev/null; home; sh_ wm dismiss-keyguard > /dev/null; sleep 3
    V="$(set_limits user "$LIM_APP=2")"
    ACT="$(sh_ cmd package resolve-activity --brief -c android.intent.category.LAUNCHER "$LIM_APP" | tail -1)"
    PP=0; SUI_NOTE=""; TL=""
    for try in 1 2; do
      SUI="$(sh_ pidof com.android.systemui)"
      home; sh_ wm dismiss-keyguard > /dev/null; sh_ am start --windowingMode 5 -n "$ACT" > /dev/null; sleep 3
      [ "$(suspended_state "$LIM_APP")" = true ] && break
      shown_in "$LIM_APP" freeform || break
      [ "$try" = 1 ] && shot limits-popup; TL="$(task_line "$LIM_APP" | cut -c1-160)"
      PP="$(wait_paused "$LIM_APP" 150)"; home
      [ "$PP" -gt 0 ] && break
      # Only worth a second try if System UI restarted meanwhile (the phone counted as locked).
      [ "$(sh_ pidof com.android.systemui)" = "$SUI" ] && break
      SUI_NOTE="; System UI restarted during the first try, so it was tried again"
    done
    if [ "$PP" = 0 ] && [ "$(suspended_state "$LIM_APP")" = true ]; then result limits-popup INFO "already out of time before it opened ($V)"
    elif [ "$PP" -gt 0 ] || shown_in "$LIM_APP" freeform || [ -n "$TL" ]; then
      if [ "$PP" -ge 15 ]; then result limits-popup PASS "counted in a pop-up (freeform) window; out of time ~${PP} s after it opened$SUI_NOTE ($TL)"
      elif [ "$PP" -gt 0 ]; then result limits-popup FAIL "paused only ${PP} s after it opened"
      else result limits-popup FAIL "not paused within 150 s in a pop-up window$SUI_NOTE ($TL)"; fi
    else
      shot limits-popup-not-floating; sh_ dumpsys activity activities > "$OUT/limits-popup-activities.txt"
      result limits-popup INFO "couldn't open a pop-up window on this image: $(task_line "$LIM_APP" | cut -c1-160)"; home
    fi
  fi

  # Midnight: move the clock to 23:59:40 and every app paused for its limit must get its time back.
  unlock_settings   # the date-and-time rule is lifted while Settings is unlocked
  sh_ settings put global auto_time 0 > /dev/null
  adb root > /dev/null 2>&1; sleep 3; timeout 60 adb wait-for-device
  D0="$(sh_ date +%Y-%m-%d)"; PRE="$(paused_list "$LIMA" "$LIMB" "$LIMC" ${LIM_APP:+"$LIM_APP"})"
  SET="$(sh_ date "$(sh_ date +%m%d)2359$(sh_ date +%Y).40" 2>&1 | head -1)"
  CLK="$(sh_ "date '+%Y-%m-%d %H:%M:%S'")"
  for _ in $(seq 1 45); do [ "$(sh_ date +%Y-%m-%d)" != "$D0" ] && break; sleep 1; done
  D1="$(sh_ date +%Y-%m-%d)"; T0=$(date +%s); BACK=0
  while [ $(( $(date +%s) - T0 )) -lt 60 ]; do
    echo "$(paused_list "$LIMA" "$LIMB" "$LIMC" ${LIM_APP:+"$LIM_APP"})" | grep -q "=true" || { BACK=$(( $(date +%s) - T0 )); break; }
    sleep 2
  done
  POST="$(paused_list "$LIMA" "$LIMB" "$LIMC" ${LIM_APP:+"$LIM_APP"})"
  open_limits user > /dev/null; ROW=""
  for _ in $(seq 1 5); do node_attr text ".*$LIMA.*Today: 0 min.*" > /dev/null && { ROW=yes; break; }; up_swipe; done
  [ -z "$ROW" ] && dump && cp "$DUMP" "$OUT/limits-after-midnight.xml"
  home
  sh_ am start -W -n "$LIMA/$TA" > /dev/null; sleep 2; F="$(focus)"; home
  if [ "$D1" = "$D0" ]; then result limits-midnight INFO "couldn't move the clock past midnight (set: ${SET:-ok}; clock read $CLK, date still $D1)"
  elif ! echo "$PRE" | grep -q "=true"; then result limits-midnight INFO "nothing was paused before midnight: $PRE"
  elif [ "$BACK" -gt 0 ] || ! echo "$POST" | grep -q "=true"; then
    if [ "$ROW" = yes ] && echo "$F" | grep -q "$LIMA/"; then
      result limits-midnight PASS "at midnight ($D0 → $D1) every out-of-time app got its time back within ~${BACK} s ($POST); A's count reads 0 min and it opens"
    else result limits-midnight FAIL "unpaused ($POST) but A's row shows 0 min=${ROW:-no}, opening A showed $F"; fi
  else result limits-midnight FAIL "still paused 60 s after midnight ($D0 → $D1): $POST"; fi
  sh_ settings put global auto_time 1 > /dev/null
fi
