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
log_since() { echo "$(sh_ date '+%m-%d %H:%M:%S').000"; }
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
    if timeout 10 adb logcat -d -T "$since" -s SettingsGate:W 2> /dev/null | grep -q "re-enabled accessibility services"; then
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
  result restore-buttons FAIL "no lockdown with four items off"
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
            { tap_node any '(unrestricted.*)' --up || tap_node class '.*' --checkable; } > /dev/null && { sleep 1.5; HOW=ui; }
          fi ;;
        "Pause app"*)
          if tap_scroll any '(.*pause app activity if unused.*|.*manage app if unused.*|.*remove permissions.*)' --up; then sleep 1.5; HOW=ui; fi ;;
      esac
      case "$LBL" in
        Display*) race_on overlay || { race_fix overlay; HOW="adb (ui didn't switch it)"; } ;;
        Usage*) race_on usage || { race_fix usage; HOW="adb (ui didn't switch it)"; } ;;
        "Battery"*) race_on battery || { race_fix battery; HOW="adb (ui didn't switch it)"; } ;;
        "Pause app"*) race_on unused || { race_fix unused; HOW="adb (ui didn't switch it)"; } ;;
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
for _ in 1 2 3; do unlock_apps; restrictions; has_restriction no_install_apps || break; sleep 3; done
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
      find_scroll "$PKG:id/saveProtected" || { cp "$DUMP" "$OUT/protect-two-nosave.xml"; echo "save not found"; return 1; }
      sleep 2; dump && cp "$DUMP" "$OUT/protect-two-dialog.xml"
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
    for _ in 1 2 3; do unlock_apps; restrictions; has_restriction no_install_apps || break; sleep 3; done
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
  SL="$(node_attr id "$PKG:id/statusLog")"; SS="$(node_attr id "$PKG:id/statusSummary")"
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
