#!/usr/bin/env bash
# Runs both emulator checks and keeps their logs for the results branch.
out=${1:-results}
mkdir -p "$out"
status=0
python3 -u anti-pin/test/emulator.py > "$out/recents-menu.log" 2>&1 || status=1
python3 -u anti-pin/test/active_apps.py > "$out/active-apps.log" 2>&1 || status=$((status | 2))
cp -r display-evidence active-apps-evidence last-layout.xml "$out/" 2>/dev/null || true
recents=pass; active=pass
[ $((status & 1)) -ne 0 ] && recents=fail
[ $((status & 2)) -ne 0 ] && active=fail
echo "recents_menu=$recents active_apps=$active" > "$out/results.txt"
cat "$out/results.txt"
tail -n 25 "$out/recents-menu.log" "$out/active-apps.log"
exit $status
