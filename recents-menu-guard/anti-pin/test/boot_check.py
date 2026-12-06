"""After-reboot responsiveness and device admin, on a fresh CI emulator.

Phase A: after a reboot, app never opened since boot (nudge turned off).
Phase B: the same boot, after opening the app once.
Phase C: after another reboot with the nudge on (the guard opens itself).
Each phase records Android's view of the guard's process and times
Active apps dismissals. Then device admin must block uninstall.
"""
import pathlib
import re
import statistics
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "dev.antipin.menu"
SERVICE = PACKAGE + "/" + PACKAGE + ".MenuGuard"
ADMIN = PACKAGE + "/.AdminReceiver"
PROBE = "dev.antipin.probe"
EVIDENCE = pathlib.Path("boot-evidence")
EVIDENCE.mkdir(exist_ok=True)


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True, timeout=120).strip()


def shell(*args):
    return adb("shell", *args)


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


def wait_for(check, description, seconds=35):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        value = check()
        if value:
            return value
        time.sleep(0.25)
    print("Guard status:", read_status(), flush=True)
    raise AssertionError(description)


def nodes(name):
    for attempt in range(6):
        try:
            shell("rm", "-f", "/data/local/tmp/bc-layout.xml")
            shell("uiautomator", "dump", "/data/local/tmp/bc-layout.xml")
            data = shell("cat", "/data/local/tmp/bc-layout.xml")
            tree = list(ET.fromstring(data).iter("node"))
            (EVIDENCE / (name + ".xml")).write_text(data)
            return tree
        except (subprocess.CalledProcessError, ET.ParseError):
            if attempt == 5:
                raise
            time.sleep(1.5)


def labels(tree):
    return {n.get(k, "").strip().lower() for n in tree for k in ("text", "content-desc")} - {""}


def handle_anr(tree):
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
    end = time.monotonic() + seconds
    clean = 0
    while clean < 2 and time.monotonic() < end:
        clean = 0 if handle_anr(nodes("settle")) else clean + 1
        time.sleep(2)


def focus():
    match = re.search(r"mCurrentFocus=Window\{\S+ \S+ ([^}]+)\}", shell("dumpsys", "window"))
    return match.group(1) if match else ""


def device_ms():
    value = shell("date", "+%s%N")
    return int(value) // 1_000_000 if value.isdigit() else None


def write_config(xml_body):
    path = pathlib.Path("rmg-config.xml")
    path.write_text("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>" + xml_body + "</map>\n")
    adb("push", str(path), "/data/local/tmp/rmg-config.xml")
    shell("chmod", "644", "/data/local/tmp/rmg-config.xml")
    shell("run-as " + PACKAGE + " sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/rmg-config.xml shared_prefs/config.xml'")


def reboot_and_unlock():
    before = int(read_status().get("connected", 0))
    adb("reboot")
    time.sleep(5)
    adb("wait-for-device")
    wait_for(lambda: shell("getprop", "sys.boot_completed") == "1", "Emulator did not finish booting", 240)
    time.sleep(5)
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    shell("wm", "dismiss-keyguard")
    wait_for(lambda: int(read_status().get("connected", 0)) > before, "Guard did not reconnect after reboot", 120)
    settle()


def start_probe():
    shell("am", "start", "-W", "-n", PROBE + "/.ProbeActivity")
    wait_for(lambda: "isForeground=true" in shell("dumpsys", "activity", "services", PROBE),
             "Probe foreground service did not start")
    shell("input", "keyevent", "KEYCODE_HOME")
    time.sleep(1)


def process_state(tag):
    out = shell("dumpsys", "activity", "processes", PACKAGE)
    keep = [line.strip() for line in out.splitlines()
            if re.search(r"oom adj|SchedGroup|curProcState|hasShownUi|[Ff]rozen", line)]
    bucket = shell("am", "get-standby-bucket", PACKAGE)
    print(tag, "| standby bucket:", bucket, "|", " ; ".join(keep[:6]), flush=True)


def footer_button(tree):
    for n in tree:
        label = (n.get("text", "") + " " + n.get("content-desc", "")).lower()
        if re.search(r"\b\d+ (active apps?|apps? (is|are) active)\b", label):
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
            return (x1 + x2) // 2, (y1 + y2) // 2
    return None


def find_footer(name, seconds=60):
    end = time.monotonic() + seconds
    attempt = 0
    while True:
        if attempt % 3 == 0:
            shell("cmd", "statusbar", "collapse")
            time.sleep(0.6)
        shell("cmd", "statusbar", "expand-settings")
        time.sleep(1.5)
        tree = nodes(name)
        if handle_anr(tree):
            attempt = 0
            if time.monotonic() > end:
                return None
            continue
        point = footer_button(tree)
        if point is not None or time.monotonic() > end:
            return point
        attempt += 1


def panel_count():
    return int(read_status().get("panelRequests", 0))


def trials(tag, count=4):
    taps = []
    delays = []
    for trial in range(count):
        point = find_footer(tag + "-shade")
        assert point is not None, tag + ": no active-apps footer button"
        before = panel_count()
        start = device_ms()
        shell("input", "tap", *map(str, point))
        wait_for(lambda: panel_count() > before, tag + ": no guard request after opening Active apps", 15)
        status = read_status()
        tap = int(status["lastPanelRequest"]) - start if start else None
        taps.append(tap)
        delays.append(int(status.get("eventDelayMs", -1)))
        print(tag, "trial", trial, "| result:", status.get("panelResult"), "| via:", status.get("panelTrigger"),
              "| event delivery ms:", status.get("eventDelayMs"), "| longest poll gap ms:", status.get("pollGapMs"),
              "| tap command to request ms:", tap, flush=True)
        shell("cmd", "statusbar", "collapse")
        time.sleep(1)
    valid = [t for t in taps if t is not None]
    print(tag, "SUMMARY | median tap command to request ms:", statistics.median(valid) if valid else None,
          "| event delivery ms:", delays, flush=True)


print("Android", shell("getprop", "ro.build.version.release"),
      "API", shell("getprop", "ro.build.version.sdk"), flush=True)
guard, = pathlib.Path("anti-pin/build/outputs/apk/debug").glob("*.apk")
probe, = pathlib.Path("fgs-probe/build/outputs/apk/debug").glob("*.apk")
adb("install", "-r", str(guard))
adb("install", "-r", str(probe))
subprocess.run(["adb", "shell", "pm", "grant", PROBE, "android.permission.POST_NOTIFICATIONS"],
               capture_output=True, timeout=30)
shell("input", "keyevent", "KEYCODE_WAKEUP")
shell("wm", "dismiss-keyguard")
settle()
# Nudge off for phase A; written before the guard's process first starts.
write_config('<boolean name="bootNudge" value="false" />')
shell("settings", "put", "secure", "enabled_accessibility_services", SERVICE)
shell("settings", "put", "secure", "accessibility_enabled", "1")
wait_for(lambda: int(read_status().get("connected", 0)) > 0, "Guard did not connect", 60)

# Phase A: after a reboot, app not opened since boot.
reboot_and_unlock()
start_probe()
process_state("A (after reboot, app not opened)")
print("A nudge result:", read_status().get("nudgeResult"), flush=True)
trials("A")

# Phase B: open the app once, as the user does by hand.
shell("am", "start", "-W", "-n", PACKAGE + "/.StatusActivity")
time.sleep(2)
shell("input", "keyevent", "KEYCODE_HOME")
time.sleep(1.5)
process_state("B (after opening the app once)")
trials("B")

# Phase C: nudge on (default), reboot; the guard opens itself after unlock.
shell("run-as", PACKAGE, "rm", "-f", "shared_prefs/config.xml")
reboot_and_unlock()
boot = shell("settings", "get", "global", "boot_count")
wait_for(lambda: read_status().get("nudgedBoot") == boot and int(read_status().get("nudgeResumed", 0)) > 0,
         "Nudge did not run after the reboot", 30)
status = read_status()
print("C nudge:", status.get("nudgeResult"), "| boot", boot, "| requested", status.get("nudgeRequested"),
      "| resumed", status.get("nudgeResumed"), flush=True)
time.sleep(1)
current = focus()
print("C focus after nudge:", current, flush=True)
assert "NudgeActivity" not in current, "Nudge activity is still on screen"
start_probe()
process_state("C (after reboot, nudged)")
trials("C")

# Device admin: once active, uninstall must be refused.
print("dpm:", shell("dpm", "set-active-admin", "--user", "0", ADMIN), flush=True)
result = subprocess.run(["adb", "uninstall", PACKAGE], text=True, capture_output=True, timeout=60)
print("Uninstall with admin active:", (result.stdout + result.stderr).strip(), flush=True)
assert PACKAGE in shell("pm", "list", "packages", PACKAGE), "Uninstall succeeded despite device admin"
process_state("D (device admin active)")
shell("am", "start", "-W", "-n", PACKAGE + "/.StatusActivity")
time.sleep(1.5)
screen = labels(nodes("status-with-admin"))
print("Status screen shows admin active:", any("device admin: active" in s for s in screen),
      "| button:", [s for s in screen if "device admin" in s], flush=True)
assert any("device admin: active" in s for s in screen), "Status screen does not show device admin active"
print("Boot check passed", flush=True)
