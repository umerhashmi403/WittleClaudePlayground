"""Detailed diagnostics on a fresh CI emulator.

1. Freeze the guard's own process for 3 s (as a system freezer would): the
   log must record a whole-process pause.
2. Freeze a foreground app for 7 s: the guard's main thread must never wait
   on that app's window (fixed in 1.7). Stalls while reading launcher or
   System UI windows are reported: the system itself can be slow while it
   handles a hung foreground app.
3. Save the report from the status screen: it must reach Downloads with its
   sections, the exit record and the log.
"""
import pathlib
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "dev.antipin.menu"
SERVICE = PACKAGE + "/" + PACKAGE + ".MenuGuard"
PROBE = "dev.antipin.probe"
EVIDENCE = pathlib.Path("diagnostics-evidence")
EVIDENCE.mkdir(exist_ok=True)


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True, timeout=120).strip()


def shell(*args):
    return adb("shell", *args)


def run(*args):
    result = subprocess.run(["adb", "shell", *args], text=True, capture_output=True, timeout=60)
    return result.returncode, (result.stdout + result.stderr).strip()


def read_status():
    code, out = run("run-as", PACKAGE, "cat", "shared_prefs/status.xml")
    if code:
        return {}
    try:
        return {item.get("name"): item.get("value", item.text) for item in ET.fromstring(out)}
    except ET.ParseError:
        return {}


def log_text():
    code, out = run("run-as", PACKAGE, "cat", "files/diag.log")
    return out if code == 0 else ""


def wait_for(check, description, seconds=35):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        value = check()
        if value:
            return value
        time.sleep(0.5)
    raise AssertionError(description)


def dump(name):
    for attempt in range(6):
        try:
            shell("rm", "-f", "/data/local/tmp/dg-layout.xml")
            shell("uiautomator", "dump", "/data/local/tmp/dg-layout.xml")
            data = shell("cat", "/data/local/tmp/dg-layout.xml")
            root = ET.fromstring(data)
            (EVIDENCE / (name + ".xml")).write_text(data)
            return root
        except (subprocess.CalledProcessError, ET.ParseError):
            if attempt == 5:
                raise
            time.sleep(1.5)


def labels(root):
    return {n.get(k, "").strip().lower() for n in root.iter("node") for k in ("text", "content-desc")} - {""}


def settle(seconds=90):
    end = time.monotonic() + seconds
    clean = 0
    while clean < 2 and time.monotonic() < end:
        root = dump("settle")
        if any("isn't responding" in s or "isn’t responding" in s for s in labels(root)):
            for n in root.iter("node"):
                if n.get("text", "").strip().lower() == "wait":
                    x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
                    shell("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
            clean = 0
            time.sleep(3)
        else:
            clean += 1
            time.sleep(2)


def tap_text(text, name):
    root = dump(name)
    for n in root.iter("node"):
        if n.get("text", "").strip().lower() == text.lower():
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
            shell("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
            return True
    return False


def new_log_lines(before, tag):
    return [line for line in log_text()[before:].splitlines() if "[" + tag + "]" in line]


print("Android", shell("getprop", "ro.build.version.release"),
      "API", shell("getprop", "ro.build.version.sdk"), flush=True)
guard, = pathlib.Path("anti-pin/build/outputs/apk/debug").glob("*.apk")
probe, = pathlib.Path("fgs-probe/build/outputs/apk/debug").glob("*.apk")
adb("install", "-r", str(guard))
adb("install", "-r", str(probe))
shell("input", "keyevent", "KEYCODE_WAKEUP")
shell("wm", "dismiss-keyguard")
settle()

# Detailed diagnostics on before the guard's process first starts.
config = pathlib.Path("rmg-config.xml")
config.write_text("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
                  "<map><boolean name=\"diagnostics\" value=\"true\" /></map>\n")
adb("push", str(config), "/data/local/tmp/rmg-config.xml")
shell("chmod", "644", "/data/local/tmp/rmg-config.xml")
shell("run-as " + PACKAGE + " sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/rmg-config.xml shared_prefs/config.xml'")
shell("settings", "put", "secure", "enabled_accessibility_services", SERVICE)
shell("settings", "put", "secure", "accessibility_enabled", "1")
wait_for(lambda: "watchdog started" in log_text(), "Watchdog did not start with diagnostics on", 60)
print("Watchdog running; first snapshot:",
      next((l for l in log_text().splitlines() if "[snapshot]" in l), "none")[:300], flush=True)

# A Recents block, so the log has an action in it.
shell("am", "start", "-W", "-n", "com.android.settings/.Settings")
time.sleep(1.5)
shell("input", "keyevent", "KEYCODE_APP_SWITCH")
time.sleep(3)
print("Recents lines:", new_log_lines(0, "recents")[-3:], flush=True)

# 1. Freeze the guard's process for 3 s.
pid = shell("pidof", PACKAGE)
before = len(log_text())
code, out = run("run-as", PACKAGE, "kill", "-STOP", pid)
print("Freeze guard pid", pid, "->", code, out, flush=True)
time.sleep(3)
run("run-as", PACKAGE, "kill", "-CONT", pid)
time.sleep(2)
pauses = new_log_lines(before, "pause")
print("Pause lines after freezing the guard:", pauses, flush=True)
if code == 0:
    assert pauses, "Diagnostics did not record a 3 s process freeze"

# 2. Freeze a foreground app for 7 s and see whether the guard's main thread waits on it.
shell("am", "start", "-W", "-n", PROBE + "/.HoldActivity")
time.sleep(2)
probe_pid = shell("pidof", PROBE)
before = len(log_text())
code, out = run("run-as", PROBE, "kill", "-STOP", probe_pid)
print("Freeze foreground probe pid", probe_pid, "->", code, out, flush=True)
time.sleep(7)
run("run-as", PROBE, "kill", "-CONT", probe_pid)
time.sleep(2)
stalls = [l for l in log_text()[before:].split("\n20") if "[stall]" in l or "[slow]" in l]
print("Main-thread stall/slow entries while a foreground app was frozen:", len(stalls), flush=True)
for entry in stalls[:4]:
    print("  ", entry[:1500].replace("\n", "\n   "), flush=True)
probes = [line for line in log_text()[before:].splitlines() if "[probe]" in line]
print("Slow window reads moved off the main thread:", probes[:3], flush=True)
on_frozen_app = []
system_side = []
for entry in stalls:
    stuck = re.search(r"main thread stuck for (\d+) ms", entry)
    step = re.search(r"guard step: (.*?) \(for \d+ ms\)", entry)
    if not stuck or not step:
        continue
    if PROBE in step.group(1) or "FGS Probe" in step.group(1):
        on_frozen_app.append(entry[:300])
    elif int(stuck.group(1)) >= 1500:
        system_side.append(entry[:240])
print("Stalls of 1.5 s or more while reading launcher/System UI windows (system side):", len(system_side), flush=True)
for entry in system_side[:2]:
    print("  ", entry, flush=True)
assert not on_frozen_app, "Guard's main thread waited on the frozen app's window: " + str(on_frozen_app)
print("The guard's main thread never waited on the frozen app's window", flush=True)
shell("input", "keyevent", "KEYCODE_HOME")
time.sleep(1)

# 3. Save and share the report from the status screen.
shell("am", "start", "-W", "-n", PACKAGE + "/.StatusActivity")
time.sleep(2)
screen = labels(dump("status"))
print("Status screen diagnostics line:", [s for s in screen if s.startswith("accessibility:") or "detailed diagnostics" in s][:3], flush=True)
existing = set(shell("ls", "/sdcard/Download").split())
assert tap_text("Save & share diagnostics report", "status-buttons") or (
    shell("input", "swipe", "500", "1500", "500", "500") is not None
    and tap_text("Save & share diagnostics report", "status-buttons-scrolled")), "Report button not found"
wait_for(lambda: [f for f in shell("ls", "/sdcard/Download").split()
                  if f.startswith("RecentsMenuGuard-diagnostics-") and f not in existing],
         "Report was not saved to Downloads", 30)
time.sleep(2)
dump("share-sheet")
shell("input", "keyevent", "KEYCODE_BACK")
name = [f for f in shell("ls", "/sdcard/Download").split()
        if f.startswith("RecentsMenuGuard-diagnostics-") and f not in existing][0]
adb("pull", "/sdcard/Download/" + name, str(EVIDENCE / name))
report = (EVIDENCE / name).read_text(errors="replace")
print("Report", name, len(report), "bytes", flush=True)
for section in ("== Current state ==", "== Process exits recorded by Android", "== Status values ==",
                "== Log (oldest first) =="):
    assert section in report, "Report is missing " + section
    print("Report has", section, flush=True)
assert "[service] connected" in report, "Report log is missing guard entries"
print("Report log has a Recents block entry:", "[recents]" in report, flush=True)
print(report[report.index("== Current state =="):report.index("== Status values ==")][:2500], flush=True)
print("Diagnostics check passed", flush=True)
