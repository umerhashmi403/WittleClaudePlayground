#!/usr/bin/env python3
"""Find a node in a `uiautomator dump` file.

usage: ui.py <dump.xml> <id|text|desc|any|class> <regex> [--clickable] [--checkable] [--up] [--nth N]
  --checkable: only switches, check boxes and radio buttons.
  --up: report the nearest clickable ancestor (or the node itself) of each match, for
        Compose layouts where the label sits on a child of the clickable tile.
prints: "<cx> <cy> <x1> <y1> <x2> <y2> enabled=<bool> checked=<bool> focused=<bool> text=<text> desc=<desc>",
or nothing (exit 1) when there is none. Regex is case-insensitive and must match the
whole attribute (use .* for partial matches).
"""
import re
import sys
import xml.etree.ElementTree as ET


def main():
    if len(sys.argv) < 4:
        print(__doc__, file=sys.stderr)
        return 2
    path, mode, pattern = sys.argv[1:4]
    clickable = "--clickable" in sys.argv
    checkable = "--checkable" in sys.argv
    up = "--up" in sys.argv
    with_id = None
    if "--with-id" in sys.argv:
        with_id = re.compile(sys.argv[sys.argv.index("--with-id") + 1], re.I)
    nth = 0
    if "--nth" in sys.argv:
        nth = int(sys.argv[sys.argv.index("--nth") + 1])
    try:
        root = ET.parse(path).getroot()
    except Exception as e:  # noqa: BLE001 - an empty or partial dump is just "no match"
        print(f"bad dump: {e}", file=sys.stderr)
        return 1
    rx = re.compile(pattern, re.I | re.S)
    parent = {c: p for p in root.iter() for c in p}
    hits = []
    for n in root.iter("node"):
        a = n.attrib
        fields = {
            "id": [a.get("resource-id", "")],
            "text": [a.get("text", "")],
            "desc": [a.get("content-desc", "")],
            "class": [a.get("class", "")],
        }
        fields["any"] = fields["id"] + fields["text"] + fields["desc"]
        if not any(rx.fullmatch(v or "") for v in fields.get(mode, [])):
            continue
        if with_id is not None and not with_id.fullmatch(a.get("resource-id", "")):
            continue
        if checkable and a.get("checkable") != "true":
            continue
        if up:
            t = n
            while t is not None and t.attrib.get("clickable") != "true":
                t = parent.get(t)
            if t is None:
                continue
            a = dict(t.attrib, text=a.get("text", ""), **{"content-desc": a.get("content-desc", "")})
            a["bounds"] = t.attrib.get("bounds", "")
        elif clickable and a.get("clickable") != "true":
            continue
        m = re.match(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", a.get("bounds", ""))
        if not m:
            continue
        x1, y1, x2, y2 = map(int, m.groups())
        if x2 <= x1 or y2 <= y1:
            continue
        hits.append(
            f"{(x1 + x2) // 2} {(y1 + y2) // 2} {x1} {y1} {x2} {y2} enabled={a.get('enabled')} "
            f"checked={a.get('checked')} focused={a.get('focused')} text={a.get('text', '')!r} desc={a.get('content-desc', '')!r}"
        )
    if len(hits) <= nth:
        return 1
    print(hits[nth])
    return 0


if __name__ == "__main__":
    sys.exit(main())
