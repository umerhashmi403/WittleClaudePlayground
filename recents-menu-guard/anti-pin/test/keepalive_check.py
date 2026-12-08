"""Keep-alive foreground service with device admin, on a fresh CI emulator.

The service must stay off without device admin and run with it. In the Active
apps panel the guard's own row must have no Stop button (Stop force-stops the
whole app) while the probe's row keeps one. App info must not offer Force stop.
The service must come back after a reboot without the app being opened.
"""
import pathlib
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "dev.antipin.menu"
SERVICE = PACKAGE + "/" + PACKAGE + ".MenuGuard"
ADMIN = PACKAGE + "/.AdminReceiver"
PROBE = "dev.antipin.probe"
GUARD_LABEL = "Recents Menu Guard"
PROBE_LABEL = "FGS Probe"
STOP_ID = "com.android.systemui:id/fgs_manager_app_item_stop_button"
EVIDENCE = pathlib.Path("keepalive-evidence")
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
        time.sleep(0.5)
    print("Guard status:", read_status(), flush=True)
    raise AssertionError(description)


def dump(name):
    for attempt in range(6):
        try:
            shell("rm", "-f", "/data/local/tmp/ka-layout.xml")
            shell("uiautomator", "dump", "/data/local/tmp/ka-layout.xml")
            data = shell("cat", "/data/local/tmp/ka-layout.xml")
            root = ET.fromstring(data)
            (EVIDENCE / (name + ".xml")).write_text(data)
            return root
        except (subprocess.CalledProcessError, ET.ParseError):
            if attempt == 5:
                raise
            time.sleep(1.5)


def labels(root):
    return {n.get(k, "").strip().lower() for n in root.iter("node") for k in ("text", "content-desc")} - {""}


def capture(name):
    (EVIDENCE / (name + ".png")).write_bytes(
        subprocess.check_output(["adb", "exec-out", "screencap", "-p"], timeout=30))


def handle_anr(root):
    if not any("isn't responding" in s or "isn’t responding" in s for s in labels(root)):
        return False
    for n in root.iter("node"):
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
        clean = 0 if handle_anr(dump("settle")) else clean + 1
        time.sleep(2)


def keepalive_running():
    out = shell("dumpsys", "activity", "services", PACKAGE + "/.KeepAliveService")
    return "KeepAliveService" in out and "isForeground=true" in out


def process_state(tag):
    out = shell("dumpsys", "activity", "processes", PACKAGE)
    keep = [line.strip() for line in out.splitlines() if re.search(r"oom adj|curProcState|[Ff]rozen", line)]
    print(tag, "| standby bucket:", shell("am", "get-standby-bucket", PACKAGE), "|",
          " ; ".join(keep[:4]), flush=True)


def enable_guard():
    connected = int(read_status().get("connected", 0))
    shell("settings", "put", "secure", "enabled_accessibility_services", SERVICE)
    shell("settings", "put", "secure", "accessibility_enabled", "1")
    wait_for(lambda: int(read_status().get("connected", 0)) > connected, "Guard did not connect", 60)


def footer_button(root):
    for n in root.iter("node"):
        label = (n.get("text", "") + " " + n.get("content-desc", "")).lower()
        if re.search(r"\b\d+ (active apps?|apps? (is|are) active)\b", label):
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
            return (x1 + x2) // 2, (y1 + y2) // 2
    return None


def open_active_apps(name, seconds=60):
    end = time.monotonic() + seconds
    attempt = 0
    while True:
        if attempt % 3 == 0:
            shell("cmd", "statusbar", "collapse")
            time.sleep(0.6)
        shell("cmd", "statusbar", "expand-settings")
        time.sleep(1.5)
        root = dump(name + "-shade")
        if handle_anr(root):
            attempt = 0
            continue
        point = footer_button(root)
        if point is not None:
            shell("input", "tap", *map(str, point))
            return
        if time.monotonic() > end:
            capture(name + "-shade")
            raise AssertionError(name + ": no active-apps footer button")
        attempt += 1


def rows(root):
    """Map each Active apps row label to whether that row has a Stop button."""
    parent = {child: node for node in root.iter("node") for child in node}
    found = {}
    for n in root.iter("node"):
        if n.get("resource-id", "").endswith("fgs_manager_app_item_label"):
            # Climb to the row: the nearest ancestor that also holds the app's
            # icon. Climbing further would reach the list and other rows' Stop.
            row = parent.get(n)
            while row is not None and not any(c.get("resource-id", "").endswith("fgs_manager_app_item_icon")
                                              for c in row.iter("node")):
                row = parent.get(row)
            found[n.get("text", "")] = row is not None and any(
                c.get("resource-id") == STOP_ID for c in row.iter("node"))
    return found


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
enable_guard()

# Without device admin the keep-alive service must stay off.
shell("am", "start", "-W", "-n", PACKAGE + "/.StatusActivity")
time.sleep(2.5)
shell("input", "keyevent", "KEYCODE_HOME")
time.sleep(1)
print("Without admin | keep-alive running:", keepalive_running(),
      "| recorded:", read_status().get("keepAliveResult"), flush=True)
assert not keepalive_running(), "Keep-alive ran without device admin"

# With device admin, opening the app starts it.
print("dpm:", shell("dpm", "set-active-admin", "--user", "0", ADMIN), flush=True)
shell("am", "start", "-W", "-n", PACKAGE + "/.StatusActivity")
wait_for(keepalive_running, "Keep-alive did not start with device admin active", 20)
status = read_status()
print("With admin | keep-alive running: True | started by:", status.get("keepAliveFrom"), flush=True)
shell("input", "keyevent", "KEYCODE_HOME")
time.sleep(1)
process_state("With keep-alive")

# The Active apps panel, with the guard's accessibility off so it stays open.
shell("am", "start", "-W", "-n", PROBE + "/.ProbeActivity")
wait_for(lambda: "isForeground=true" in shell("dumpsys", "activity", "services", PROBE),
         "Probe foreground service did not start")
shell("input", "keyevent", "KEYCODE_HOME")
shell("settings", "delete", "secure", "enabled_accessibility_services")
time.sleep(3)
print("Guard accessibility off | keep-alive still running:", keepalive_running(), flush=True)
open_active_apps("panel")
time.sleep(2.5)
panel = dump("panel-dialog")
capture("panel-dialog")
found = rows(panel)
print("Active apps rows (label: has Stop button):", found, flush=True)
assert GUARD_LABEL in found, "Guard is not listed in Active apps"
assert PROBE_LABEL in found and found[PROBE_LABEL], "Probe row has no Stop button; the check cannot see Stop buttons"
assert not found[GUARD_LABEL], "Active apps offers a Stop button for the guard"
shell("input", "keyevent", "KEYCODE_BACK")
shell("cmd", "statusbar", "collapse")
time.sleep(1)

# App info must not offer Force stop.
shell("am", "start", "-W", "-a", "android.settings.APPLICATION_DETAILS_SETTINGS", "-d", "package:" + PACKAGE)
time.sleep(3)
info = dump("app-info")
capture("app-info")
parent = {child: node for node in info.iter("node") for child in node}
force = [n for n in info.iter("node") if n.get("text", "").strip().lower() == "force stop"]
force_enabled = [n.get("enabled") == "true" and (parent.get(n) is None or parent[n].get("enabled") == "true")
                 for n in force]
print("App info Force stop found:", bool(force), "| enabled:", force_enabled, flush=True)
assert force and not any(force_enabled), "App info offers Force stop"
shell("input", "keyevent", "KEYCODE_HOME")
time.sleep(1)

# Guard back on: it still closes the panel, and records its own row itself.
enable_guard()
time.sleep(1)
before = int(read_status().get("panelRequests", 0))
open_active_apps("guarded")
wait_for(lambda: int(read_status().get("panelRequests", 0)) > before, "Guard did not act on Active apps", 15)
time.sleep(1)
status = read_status()
print("Guard on | panel result:", status.get("panelResult"), "| guard's own row recorded as:",
      status.get("guardRow"), flush=True)
assert status.get("guardRow") == "no Stop button", "Guard did not record its row as having no Stop button"
shell("cmd", "statusbar", "collapse")

# After a reboot the service must come back without the app being opened.
reboot_and_unlock()
wait_for(keepalive_running, "Keep-alive did not come back after reboot", 90)
status = read_status()
print("After reboot | keep-alive running: True | started by:", status.get("keepAliveFrom"),
      "| last attempt:", status.get("keepAliveResult"), flush=True)
process_state("After reboot")
print("Keep-alive check passed", flush=True)
