"""Prints a Markdown summary of JUnit XML results (for $GITHUB_STEP_SUMMARY)."""
import glob
import html
import os
import re
import sys

d = sys.argv[1] if len(sys.argv) > 1 else "."
tot = fail = 0
rows, bad = [], []
for f in sorted(glob.glob(os.path.join(d, "*.xml"))):
    s = open(f, encoding="utf-8").read()
    m = re.search(r'tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"', s)
    if not m:
        continue
    t, _, fa, er = map(int, m.groups())
    tot += t
    fail += fa + er
    name = os.path.basename(f).replace("TEST-", "").replace(".xml", "").split(".")[-1]
    rows.append(f"| {name} | {t} | {fa + er} |")
    for mm in re.finditer(r'<testcase name="([^"]+)"[^>]*>\s*<(?:failure|error) message="([^"]*)"', s):
        bad.append(f"- `{name}.{mm.group(1)}`: {html.unescape(mm.group(2))[:200]}")
print(f"### Unit tests: {tot - fail}/{tot} passed\n")
print("| Suite | Tests | Failed |\n|---|---|---|")
print("\n".join(rows))
if bad:
    print("\n**Failures**\n")
    print("\n".join(bad))
