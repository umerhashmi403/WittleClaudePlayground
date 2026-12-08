"""Exercise the stock API 34 launcher on a disposable CI emulator."""
import pathlib
import re
import struct
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "dev.antipin.menu"
SERVICE = PACKAGE + "/" + PACKAGE + ".MenuGuard"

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
    print("System lock-task state:", [line for line in shell("dumpsys", "activity", "activities").splitlines()
                                      if "locktask" in line.lower()][-25:], flush=True)
    print("Accessibility state:", shell("dumpsys", "accessibility")[:14000], flush=True)
    print("App diagnostics:", shell("logcat", "-d", "-s", "AndroidRuntime:E", "AccessibilityManagerService:W")[-5000:], flush=True)
    raise AssertionError(description)

def nodes():
    # UIAutomator can be killed by the emulator while the launcher is starting.
    for attempt in range(8):
        try:
            shell("rm", "-f", "/data/local/tmp/guard-layout.xml")
            shell("uiautomator", "dump", "/data/local/tmp/guard-layout.xml")
            data = shell("cat", "/data/local/tmp/guard-layout.xml")
            ET.fromstring(data)
            break
        except (subprocess.CalledProcessError, ET.ParseError):
            if attempt == 7: raise
            time.sleep(1.5)

    pathlib.Path("last-layout.xml").write_text(data)
    return list(ET.fromstring(data).iter("node"))

def menu_is_open():
    labels = {n.get(k, "").lower() for n in nodes() for k in ("text", "content-desc")}
    return "app info" in labels and "split screen" in labels and "pin" not in labels

def read_status():
    result = subprocess.run(["adb", "shell", "run-as", PACKAGE, "cat", "shared_prefs/status.xml"],
                            text=True, capture_output=True, timeout=15)
    if result.returncode and "No such file" in result.stderr + result.stdout:
        return {}
    result.check_returncode()
    # SharedPreferences may be between its backup rename and fsync.
    # Retry a partial read, including an empty file during first unlock.
    try:
        items = ET.fromstring(result.stdout)
    except ET.ParseError:
        return {}
    return {item.get("name"): item.get("value", item.text) for item in items}

def open_recents():
    shell("input", "keyevent", "KEYCODE_HOME")
    time.sleep(1)
    shell("am", "start", "-W", "-a", "android.settings.SETTINGS")
    time.sleep(1.5)
    shell("input", "keyevent", "KEYCODE_APP_SWITCH")
    time.sleep(2)

def tap(point):
    shell("input", "tap", *map(str, point))

def find_icon():
    for node in nodes():
        name = node.get("resource-id", "").split("/")[-1]
        if name in {"icon", "task_icon", "icon_view"} and node.get("clickable") == "true":
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
            return ((x1+x2)//2, (y1+y2)//2)
    raise AssertionError("No clickable task icon in the emulator overview")

def capture(name):
    folder = pathlib.Path("display-evidence")
    folder.mkdir(exist_ok=True)
    path = folder / (name + ".png")
    path.write_bytes(subprocess.check_output(["adb", "exec-out", "screencap", "-p"], timeout=30))
    return path

def visible_text(name):
    import unicodedata
    capture(name)
    # Read only the rectangle where UIAutomator positively identified the
    # baseline menu. On this launcher whole-screen OCR misses the popup rows.
    data = subprocess.check_output(["adb", "exec-out", "screencap"], timeout=30)
    width, height, fmt = struct.unpack_from("<III", data)
    assert fmt in (1, 2)
    offset = len(data) - 4 * width * height
    assert offset in (12, 16)
    left, top, right, bottom = menu_bounds
    rgb = bytearray()
    for y in range(top, bottom):
        row = data[offset + 4*(y*width+left):offset + 4*(y*width+right)]
        pixels = bytearray(3*(right-left))
        for channel in range(3):
            pixels[channel::3] = row[channel::4]
        rgb.extend(pixels)
    ppm = f"P6\n{right-left} {bottom-top}\n255\n".encode() + rgb
    text = subprocess.check_output(["tesseract", "stdin", "stdout", "--psm", "11"], input=ppm).decode()
    result = [" ".join(unicodedata.normalize("NFKC", row).lower().split()) for row in text.splitlines() if row.strip()]
    print("Visible text", name, result, flush=True)
    return result

def has_menu_text(rows):
    return any("app info" in row for row in rows) and any(row == "pin" or "split screen" in row for row in rows)

def check_display_after_back(stage):
    # Back can close a popup to Overview, Settings, or Home. The outcome under
    # test is that the controls disappear. Save the images for visual review.
    for index in range(3):
        time.sleep(0.7)
        rows = visible_text(stage + "-after-back-" + str(index))
        if rows and not has_menu_text(rows):
            return True
    return False

apk, = pathlib.Path("anti-pin/build/outputs/apk/debug").glob("*.apk")
adb("install", "-r", str(apk))
# From 1.3 the guard closes the whole Recents screen by default. This test
# exercises the app-icon menu backstop, so turn the screen block off before
# the app's process first starts and loads its settings.
config = pathlib.Path("rmg-config.xml")
config.write_text("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
                  "<map><boolean name=\"blockRecents\" value=\"false\" /></map>\n")
adb("push", str(config), "/data/local/tmp/rmg-config.xml")
shell("chmod", "644", "/data/local/tmp/rmg-config.xml")
shell("run-as " + PACKAGE + " sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/rmg-config.xml shared_prefs/config.xml'")
print("Recents screen block turned off for the menu test:",
      shell("run-as", PACKAGE, "cat", "shared_prefs/config.xml"), flush=True)
shell("am", "start", "-W", "-n", PACKAGE + "/.StatusActivity")
shell("settings", "put", "system", "lock_to_app_enabled", "0")
shell("wm", "dismiss-keyguard")
# Pixel Launcher shows first-run coaching bubbles over Overview. A tap
# dismisses each bubble. Reopen a known task for each control attempt.
for attempt in range(5):
    open_recents()
    tree = nodes()
    if any("select text and images" in n.get("text", "").lower() for n in tree):
        tap((80, 400))
        continue
    try:
        point = find_icon()
    except AssertionError:
        tap((80, 400))
        continue
    capture("overview-control")
    tap(point)
    time.sleep(0.65)
    if menu_is_open():
        break
    print("Control layout:", [(n.get("text"), n.get("content-desc")) for n in nodes()
                              if n.get("text") or n.get("content-desc")], flush=True)
    tap((80, 400))
else:
    raise AssertionError("Baseline could not open a menu containing App info and Split screen with Pin absent")
layout = ET.parse("last-layout.xml")
menu = next(node for node in layout.iter("node") if node.get("resource-id", "").endswith("/menu_option_layout"))
menu_bounds = tuple(map(int, re.findall(r"\d+", menu.get("bounds"))))
baseline_ocr = visible_text("open-control")
print("OCR recognized baseline menu:", has_menu_text(baseline_ocr), flush=True)
print("Control passed with screen pinning disabled, Pin absent, and guard off", flush=True)
# First attach to a menu known to be open. This verifies detection separately
# from the timing of tapping the icon on an already-running service.
def enable_service():
    shell("settings", "put", "secure", "enabled_accessibility_services", SERVICE)
    shell("settings", "put", "secure", "accessibility_enabled", "1")

enable_service()
wait_for(lambda: read_status().get("connected"), "No connection callback after enabling service", 60)
wait_for(lambda: int(read_status().get("requests", 0)) > 0, "No Back request on a known open menu")
time.sleep(0.5)
closed = check_display_after_back("initial")
print("Display evidence for initial dismissal:", closed, flush=True)
# Seed a known pinned Settings task using the emulator's system test shell.
# Verify PINNED separately to exclude enterprise LOCKED mode.
shell("am", "start", "-W", "-a", "android.settings.SETTINGS")
time.sleep(1)
dump = shell("dumpsys", "activity", "activities")
resumed = [line for line in dump.splitlines() if "ResumedActivity" in line and "com.android.settings/" in line]
assert resumed, "Settings must be resumed before pinning the test task"
task = re.search(r"\bt(\d+)\b", resumed[0])
assert task, resumed[0]
shell("am", "task", "lock", task.group(1))
wait_for(lambda: "mLockTaskModeState=PINNED" in shell("dumpsys", "activity", "activities"),
         "No system-confirmed pinned task")
outcome = wait_for(lambda: read_status().get("pinResult"), "No post-pin result")
print("Real pinned task result:", outcome, flush=True)

def reboot_and_unlock():
    connected = int(read_status()["connected"])
    adb("reboot")
    adb("wait-for-device")
    wait_for(lambda: shell("getprop", "sys.boot_completed") == "1", "Reboot failed", 180)
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    shell("wm", "dismiss-keyguard")
    wait_for(lambda: int(read_status().get("connected", 0)) > connected,
             "No fresh service connection after reboot", 60)
    print("Service reconnected after reboot with no new grant", flush=True)

reboot_and_unlock()
print("Confirmed system reconnect after the post-pin test", flush=True)
# Reproduce a fresh icon tap without attaching a second accessibility client.
# A separate calibrated baseline at the same display size supplies the tap point.
for attempt in range(6):
    open_recents()
    capture("trial-overview-" + str(attempt))
    before = int(read_status().get("requests", 0))
    tap(point)
    time.sleep(1.5)
    if int(read_status().get("requests", 0)) > before:
        assert read_status().get("accepted") == "true"
        live_closed = check_display_after_back("live")
        print("Fresh icon tap, Back accepted, dismissal observed:", live_closed, flush=True)
        assert live_closed and closed and has_menu_text(baseline_ocr), "Check display evidence"
        break
else:
    raise AssertionError("No Back request on post-reboot icon taps; check captured displays")

