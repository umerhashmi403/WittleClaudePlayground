#!/usr/bin/env bash
# Usage: run.sh <script in anti-pin/test> <results dir>
# Runs one emulator check and keeps its log and evidence for the results branch.
test=$1
out=$2
mkdir -p "$out"
if python3 -u "anti-pin/test/$test" > "$out/log.txt" 2>&1; then result=pass; status=0; else result=fail; status=1; fi
cp -r display-evidence active-apps-evidence recents-evidence boot-evidence keepalive-evidence diagnostics-evidence last-layout.xml "$out/" 2>/dev/null || true
echo "$(basename "$out"): $result" > "$out/results.txt"
cat "$out/results.txt"
tail -n 30 "$out/log.txt"
exit $status
