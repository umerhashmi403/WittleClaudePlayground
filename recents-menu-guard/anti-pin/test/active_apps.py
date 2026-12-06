"""Exercise the stock Active apps dialog on a fresh, disposable CI emulator.

Runs on its own emulator (API 35 and 36 in CI). A test-only probe app holds
a real foreground service so System UI lists an active app with a Stop button.
"""
import pathlib
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "dev.antipin.menu"
SERVICE = PACKAGE + "/" + PACKAGE + ".MenuGuard"
PROBE = "dev.antipin.probe"
STOP_ID = "com.android.systemui:id/fgs_manager_app_item_stop_button"
EVIDENCE = pathlib.Path("active-apps-evidence")
EVIDENCE.mkdir(exist_ok=True)


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True, timeout=90).strip()


def shell(*args):
    return adb("shell", *args)


def wait_for(check, description, seconds=35):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        value = check()
        if value:
            return value
        time.sleep(0.25)
    print("Guard status:", read_status(), flush=True)
    print("Accessibility state:", shell("dumpsys", "accessibility")[:6000], flush=True)
    raise AssertionError(description)


def nodes(name):
    for attempt in range(5):
        try:
            shell("rm", "-f", "/data/local/tmp/aa-layout.xml")
            shell("uiautomator", "dump", "/data/local/tmp/aa-layout.xml")
            data = shell("cat", "/data/local/tmp/aa-layout.xml")
            tree = list(ET.fromstring(data).iter("node"))
            (EVIDENCE / (name + ".xml")).write_text(data)
            return tree
        except (subprocess.CalledProcessError, ET.ParseError):
            if attempt == 4:
                raise
            time.sleep(1)


def labels(tree):
    return {n.get(k, "").strip().lower() for n in tree for k in ("text", "content-desc")} - {""}


def capture(name):
    path = EVIDENCE / (name + ".png")
    path.write_bytes(subprocess.check_output(["adb", "exec-out", "screencap", "-p"], timeout=30))
    return path


def screen_text(name):
    path = capture(name)
    text = subprocess.check_output(["tesseract", str(path), "stdout", "--psm", "11"],
                                   text=True, stderr=subprocess.DEVNULL)
    return " ".join(text.lower().split())


def read_status():
    result = subprocess.run(["adb", "shell", "run-as", PACKAGE, "cat", "shared_prefs/status.xml"],
                            text=True, capture_output=True, timeout=15)
    if result.returncode:
        return {}
    try:
        items = ET.fromstring(result.stdout)
    except ET.ParseError:
        return {}
    return {item.get("name"): item.get("value", item.text) for item in items}


def panel_count():
    return int(read_status().get("panelRequests", 0))


def dialog_state(name):
    """Return (open, details) using the accessibility tree and OCR of the screen."""
    tree = nodes(name)
    stop_row = any(n.get("resource-id") == STOP_ID for n in tree)
    title = "active apps" in labels(tree)
    ocr = screen_text(name)
    ocr_title = re.search(r"(?<!\d )active apps\b", ocr) is not None
    details = {"stop_row": stop_row, "title": title, "ocr_title": ocr_title,
               "done_label": "done" in labels(tree)}
    return stop_row or title or ocr_title, details


def handle_anr(tree):
    """Tap Wait on a 'System UI isn't responding' dialog. Returns True if one was shown."""
    if not any("isn't responding" in label or "isn’t responding" in label for label in labels(tree)):
        return False
    for n in tree:
        if n.get("text", "").strip().lower() == "wait":
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
            shell("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
            break
    print("Dismissed an emulator 'isn't responding' dialog with Wait", flush=True)
    time.sleep(3)
    return True


def settle(seconds=90):
    """Wait until two consecutive screen dumps show no 'not responding' dialog."""
    end = time.monotonic() + seconds
    clean = 0
    while clean < 2 and time.monotonic() < end:
        clean = 0 if handle_anr(nodes("settle")) else clean + 1
        time.sleep(2)


def footer_button(tree):
    for n in tree:
        label = (n.get("text", "") + " " + n.get("content-desc", "")).lower()
        # API 34 labels the footer "1 app is active"; older builds "1 active app".
        if re.search(r"\b\d+ (active apps?|apps? (is|are) active)\b", label):
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
            return (x1 + x2) // 2, (y1 + y2) // 2
    return None


def device_ms():
    value = shell("date", "+%s%N")
    return int(value) // 1_000_000 if value.isdigit() else None


def find_footer(name, seconds=30):
    """Expand Quick Settings until the 'N apps are active' button shows.

    The shade can stop half-open, and System UI can take a moment to list a
    newly started foreground service, so keep re-expanding for a while.
    """
    end = time.monotonic() + seconds
    attempt = 0
    while True:
        if attempt % 3 == 0:
            shell("cmd", "statusbar", "collapse")
            time.sleep(0.6)
        shell("cmd", "statusbar", "expand-settings")
        time.sleep(1.5)
        tree = nodes(name + "-shade")
        if handle_anr(tree):
            if time.monotonic() > end:
                return tree, None
            attempt = 0
            continue
        point = footer_button(tree)
        if point is not None or time.monotonic() > end:
            return tree, point
        attempt += 1


def open_active_apps(name):
    tree, point = find_footer(name)
    if point is None:
        capture(name + "-shade")
        print("Shade labels:", sorted(labels(tree)), flush=True)
        print("Probe services:", shell("dumpsys", "activity", "services", PROBE)[:3000], flush=True)
        raise AssertionError("No active-apps footer button in expanded Quick Settings")
    start = device_ms()
    shell("input", "tap", *map(str, point))
    return start


def close_everything():
    shell("input", "keyevent", "KEYCODE_BACK")
    time.sleep(0.4)
    shell("cmd", "statusbar", "collapse")
    time.sleep(0.6)


print("Android", shell("getprop", "ro.build.version.release"),
      "API", shell("getprop", "ro.build.version.sdk"), flush=True)
guard, = pathlib.Path("anti-pin/build/outputs/apk/debug").glob("*.apk")
adb("install", "-r", str(guard))
# A real foreground service, started while the probe is in the foreground.
probe, = pathlib.Path("fgs-probe/build/outputs/apk/debug").glob("*.apk")
adb("install", "-r", str(probe))
subprocess.run(["adb", "shell", "pm", "grant", PROBE, "android.permission.POST_NOTIFICATIONS"],
               capture_output=True, timeout=30)
shell("input", "keyevent", "KEYCODE_WAKEUP")
shell("wm", "dismiss-keyguard")
settle()
shell("am", "start", "-W", "-n", PROBE + "/.ProbeActivity")
wait_for(lambda: "isForeground=true" in shell("dumpsys", "activity", "services", PROBE),
         "Probe foreground service did not start")
print("Probe foreground service running", flush=True)

# Control: guard off, the dialog opens and stays open.
shell("settings", "delete", "secure", "enabled_accessibility_services")
time.sleep(3)
open_active_apps("control")
time.sleep(2.5)
is_open, details = dialog_state("control-dialog")
print("Control (guard off) dialog:", details, flush=True)
print("Control dialog labels:", sorted(labels(nodes("control-labels"))), flush=True)
assert is_open, "Control: Active apps dialog did not open with the guard off"
print("Control passed: Active apps dialog stayed open for 2.5 s with the guard off", flush=True)
close_everything()

# Turn the guard back on and wait for a fresh connection.
connected = int(read_status().get("connected", 0))
shell("settings", "put", "secure", "enabled_accessibility_services", SERVICE)
shell("settings", "put", "secure", "accessibility_enabled", "1")
wait_for(lambda: int(read_status().get("connected", 0)) > connected,
         "Guard did not reconnect after re-enabling", 60)
time.sleep(1)

# False positive check: Quick Settings with the footer visible must stay open.
before = panel_count()
tree, point = find_footer("guarded-shade")
assert point is not None, "Quick Settings footer missing for the false-positive check"
time.sleep(2.5)
tree = nodes("guarded-shade-later")
still_open = footer_button(tree) is not None
capture("guarded-shade-later")
print("Quick Settings left open with guard on:", still_open,
      "requests during check:", panel_count() - before, flush=True)
assert still_open and panel_count() == before, "Guard acted on Quick Settings without the dialog"
shell("cmd", "statusbar", "collapse")
time.sleep(0.6)

# Live trials: open the dialog from the footer and require the guard to close it.
latencies = []
guard_latencies = []
for trial in range(5):
    before = panel_count()
    start = open_active_apps("trial-" + str(trial))
    wait_for(lambda: panel_count() > before, "No guard request after opening Active apps", 10)
    time.sleep(1.0)
    is_open, details = dialog_state("trial-" + str(trial) + "-after")
    status = read_status()
    latency = int(status["lastPanelRequest"]) - start if start else None
    guard_ms = int(status.get("panelLatencyMs", -1))
    latencies.append(latency)
    guard_latencies.append(guard_ms)
    print("Trial", trial, "result:", status.get("panelResult"), "| via:", status.get("panelTrigger"),
          "| dialog still open:", is_open,
          "| window-change-to-request ms:", guard_ms,
          "| tap-command-to-request ms (includes adb input start-up):", latency, "|", details, flush=True)
    assert not is_open, "Active apps dialog still open after the guard's request"
    shell("cmd", "statusbar", "collapse")
    time.sleep(0.8)

print("Active apps trials passed:", len(latencies), "of 5", flush=True)
print("Window-change-to-request ms (measured by the guard):", guard_latencies, flush=True)
print("Tap-command-to-request ms (includes adb input start-up):", latencies, flush=True)
