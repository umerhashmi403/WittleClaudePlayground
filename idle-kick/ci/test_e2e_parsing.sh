#!/usr/bin/env bash
# Offline check of ci/e2e.sh's parsing helpers against canned emulator output (ci/fake/adb).
set -u
cd "$(dirname "$0")/.." || exit 1
export PATH="$PWD/ci/fake:$PATH" E2E_SOURCE_ONLY=1 E2E_OUT=/tmp/e2e-parse FAKE_ADB_LOG=/tmp/e2e-parse-adb.log
rm -f "$FAKE_ADB_LOG"
# shellcheck source=ci/e2e.sh
source ci/e2e.sh
bad=0
expect() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: got '$2' want '$3'"; bad=1; fi; }
find_touch_device >/dev/null
expect "touch device is multi_touch_1 even when listed after event12" "$TOUCH_DEV" "/dev/input/event1"
expect "touch max X" "$MAXX" "1079"
expect "touch max Y" "$MAXY" "2399"
expect "top resumed package" "$(top_pkg)" "app.idlekick.testtarget"
expect "home package" "$(home_pkg)" "com.google.android.apps.nexuslauncher"
has_log "touch real dev=[1-9]" && r=yes || r=no; expect "log match: real touch" "$r" "yes"
has_log "KICK pkg=app.idlekick.testtarget engine=accessibility" && r=yes || r=no; expect "log match: kick" "$r" "yes"
has_log "touch synthetic" && r=yes || r=no; expect "log no-match" "$r" "no"
real_tap 500 500
grep -q "sendevent /dev/input/event1 3 53 539; sendevent /dev/input/event1 3 54 1199" "$FAKE_ADB_LOG" && r=yes || r=no
expect "tap at screen centre in device units" "$r" "yes"
exit $bad
