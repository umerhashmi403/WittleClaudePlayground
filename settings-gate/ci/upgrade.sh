# Upgrade scenario. Sourced by e2e.sh after setting up with the OLD Settings Gate APK (password
# set, blocker protected). Updates in place to the new APK the way the README says (unlock app
# installs, install over it) and checks that nothing was lost and the upgrade steps ran.

OLDV="$(sh_ dumpsys package "$PKG" | grep -m1 -oE 'versionName=[^ ]+' | cut -d= -f2)"
result upgrade-from INFO "set up with Settings Gate $OLDV"
# Save the guard list once, as someone who had edited it would have (the upgrade adds Digital
# Wellbeing to a saved list).
enter_password "$PW" admin
for _ in $(seq 1 20); do focus | grep -q AdminActivity && break; sleep 0.5; done
find_scroll "$PKG:id/savePackages" > /dev/null; sleep 1.5; home
guard_attempt upgrade-before-settings -a android.settings.SETTINGS

unlock_apps_wait; home
UPO="$(adb install -r "$SG_APK" 2>&1 | tail -1)"
NEWV="$(sh_ dumpsys package "$PKG" | grep -m1 -oE 'versionName=[^ ]+' | cut -d= -f2)"
if echo "$UPO" | grep -q Success && [ "$NEWV" != "$OLDV" ]; then result upgrade-install PASS "$OLDV -> $NEWV installed over it"
else result upgrade-install FAIL "$UPO (version $NEWV)"; fi
sleep 5; lock_all

OWN="$(sh_ dpm list-owners | tr '\n' ' ')"
if echo "$OWN" | grep -q "$PKG"; then result upgrade-still-owner PASS "still device owner"; else result upgrade-still-owner FAIL "$OWN"; fi
sleep 3
if has_a11y "$GUARD"; then result upgrade-watchdog-on PASS "the accessibility service (now the watchdog) still on"; else result upgrade-watchdog-on FAIL "$(a11y)"; fi
# 2.8 no longer closes Settings.
settings_stays upgrade-settings-opens -a android.settings.SETTINGS
restrictions
MISSING=""
for r in no_install_unknown_sources_globally no_uninstall_apps no_control_apps no_safe_boot no_factory_reset no_add_user; do has_restriction "$r" || MISSING="$MISSING $r"; done
if [ -z "$MISSING" ]; then result upgrade-rules-kept PASS "rules still set"; else result upgrade-rules-kept FAIL "missing:$MISSING"; fi
# 2.11: app updates are allowed by default, so after the upgrade the installing rule is lifted
# (sideloading stays blocked).
for _ in $(seq 1 10); do eff_has no_install_apps || break; sleep 2; done
if eff_has no_install_apps; then result upgrade-updates-allowed FAIL "the installing rule is still on after upgrading"
elif eff_has no_install_unknown_sources_globally; then result upgrade-updates-allowed PASS "installing rule lifted for updates; sideloading still blocked"
else result upgrade-updates-allowed FAIL "the sideloading rule went off"; fi

enter_password "$PW" admin
for _ in $(seq 1 20); do focus | grep -q AdminActivity && break; sleep 0.5; done
if focus | grep -q AdminActivity; then
  result upgrade-password-kept PASS "the old password opens Admin options"
  ST="$(node_attr id "$PKG:id/protectedStatus" | tr '\n' ' ')"
  if echo "$ST" | grep -q "not paused $BLOCKER"; then result upgrade-not-paused-added PASS "the protected blocker is now expected not paused"
  else result upgrade-not-paused-added FAIL "$(echo "$ST" | grep -o "text='[^']*'" | cut -c1-200)"; fi
  if echo "$ST" | grep -q "accessibility service" && echo "$ST" | grep -q "unrestricted battery"; then result upgrade-expectations-kept PASS "earlier expectations kept"
  else result upgrade-expectations-kept FAIL "$(echo "$ST" | grep -o "text='[^']*'" | cut -c1-200)"; fi
  for _ in $(seq 1 10); do node_attr id "$PKG:id/packages" > /dev/null && break; up_swipe; done
  GL="$(node_attr id "$PKG:id/packages")"
  if echo "$GL" | grep -q "wellbeing" && echo "$GL" | grep -q "forest"; then result upgrade-guard-list PASS "Digital Wellbeing added to the saved list"
  else result upgrade-guard-list FAIL "$(echo "$GL" | grep -o "text='[^']*'" | cut -c1-200)"; fi
else
  result upgrade-password-kept FAIL "Admin options didn't open ($(focus))"
fi
home
expect_lockdown upgrade-lockdown "dumpsys deviceidle whitelist -$BLOCKER" "dumpsys deviceidle whitelist +$BLOCKER"
open_app; tap_scroll id "$PKG:id/limits" > /dev/null; sleep 2
if focus | grep -q LimitsActivity; then result upgrade-limits-screen PASS "Daily limits opens"; else result upgrade-limits-screen FAIL "$(focus)"; fi
home
