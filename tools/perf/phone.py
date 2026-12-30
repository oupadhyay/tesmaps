#!/usr/bin/env python3
"""The phone over adb: helpers for the other scripts, and the preflight check.

  python3 tools/perf/phone.py                  what is on the phone, and is it ready to be measured? Reads only.
  python3 tools/perf/phone.py wait <what>      says what a person has to do, and returns when it is done:
      phone       connected over USB                    stopped    tesmaps does not stream
      server      Android Auto's head unit server runs  streaming  tesmaps streams
      new-server  it was started again since the call   link       this Mac reaches the app's page

No script in this folder uninstalls the app, clears its data or opens Android Auto's port to look at it.
"""
import json
import os
import re
import select
import shutil
import subprocess
import sys
import time
from pathlib import Path

APP = "com.tesmaps.app"
GEARHEAD = "com.google.android.projection.gearhead"
SDK = Path("/opt/homebrew/share/android-commandlinetools")
OUT = Path(__file__).resolve().parents[2] / ".perf"
# -d: only a phone on USB, never an emulator that somebody else runs. Set the variable to try the scripts on one.
TARGET = os.environ.get("TESMAPS_ADB_TARGET", "-d").split()
THERMAL = ["none", "light", "moderate", "severe", "critical", "emergency", "shutdown"]


def out_dir(name):
    """A folder for results. .perf/ ignores itself, so nothing in it can reach git."""
    folder = OUT / name
    folder.mkdir(parents=True, exist_ok=True)
    (OUT / ".gitignore").write_text("*\n")
    return folder


def adb_path():
    return shutil.which("adb") or str(SDK / "platform-tools/adb")


def adb(*args, check=True, **kwargs):
    result = subprocess.run([adb_path(), *TARGET, *args], capture_output=True, text=True, **kwargs)
    if check and result.returncode:
        raise SystemExit(f"adb {args[0]} failed: {result.stderr.strip() or result.stdout.strip()}")
    return result.stdout.replace("\r", "")


def shell(command, **kwargs):
    return adb("shell", command, **kwargs)


def require_phone():
    state = subprocess.run([adb_path(), *TARGET, "get-state"], capture_output=True, text=True)
    if state.stdout.strip() != "device":
        raise SystemExit(f"No phone over USB: {state.stderr.strip() or state.stdout.strip()}")


def thermal():
    """Status 0..6 and the temperatures now."""
    text = shell("dumpsys thermalservice")
    # First the cached values, which can be old, then over them what the hardware reports now.
    temps = {name: float(value) for value, name in re.findall(r"mValue=([-\d.]+), mType=-?\d+, mName=([\w-]+)", text.split("Temperature static")[0])}
    return {"status": int(re.search(r"Thermal Status: (\d)", text).group(1)), "skin": temps.get("VIRTUAL-SKIN", 0.0),
            "battery": temps.get("battery"), "big": temps.get("BIG")}


def table(rows, head):
    rows = [[str(c) for c in row] for row in rows]
    widths = [max(len(r[i]) for r in [head, *rows]) for i in range(len(head))]
    for row in [head, ["-" * w for w in widths], *rows]:
        print("  ".join(c.ljust(w) if i == 0 else c.rjust(w) for i, (c, w) in enumerate(zip(row, widths))).rstrip())


def field(text, pattern, default="?"):
    found = re.search(pattern, text)
    return found.group(1) if found else default


def preflight():
    require_phone()
    package = shell(f"dumpsys package {APP}")
    gearhead = shell(f"dumpsys package {GEARHEAD}")
    battery = shell("dumpsys battery")
    wifi = shell("cmd wifi status")
    power = shell("dumpsys power")
    apk = shell(f"pm path {APP}", check=False).strip().removeprefix("package:")
    apk_hash = shell(f"sha256sum {apk}").split()[0] if apk else "not installed"
    heat = thermal()
    now = {
        "phone": shell("getprop ro.product.model").strip(),
        "android": shell("getprop ro.build.version.release").strip() + " " + shell("getprop ro.build.id").strip(),
        "app version": field(package, r"versionName=(\S+)"),
        "app sha256": apk_hash,
        "app signer": field(package, r"signatures:\[([0-9A-F]+)").lower()[:16] + "...",
        "app debuggable": "DEBUGGABLE" in package,
        "app installed": field(package, r"lastUpdateTime=(.+)"),
        "app running": bool(shell(f"pidof {APP}", check=False).strip()),
        "head unit server": "runs" if head_unit_server() else "not seen",
        "android auto": field(gearhead, r"versionName=(\S+)"),
        "battery": f"{field(battery, r' level: (\d+)')}%, {int(field(battery, r'temperature: (\d+)', '0')) / 10} C, "
                   + ("charging" if re.search(r"powered: true", battery) else "not charging"),
        "thermal": f"{heat['status']} ({THERMAL[heat['status']]}), skin {heat['skin']} C",
        # The network's name and addresses are private: only what matters for the measurement.
        "wifi": f"{'on' if 'enabled' in wifi.splitlines()[0] else 'off'}, {field(wifi, r'Frequency: (\d+)MHz', '-')} MHz, "
                f"RSSI {field(wifi, r'RSSI: (-?\d+)', '-')}",
        "hotspot": hotspot(),
        "screen": field(power, r"mWakefulness=(\w+)"),
        "vpn always on": shell("settings get secure always_on_vpn_app").strip(),
        "head unit files": count_files("files/headunit"),
        "web certificate": count_files("files/tls"),
    }
    table(now.items(), ["", "now"])
    warnings = []
    if heat["status"]:
        warnings.append("The phone is warm. Wait for thermal status 0 before an A/B run.")
    if not now["app signer"].startswith("4b4a3c7e"):
        warnings.append("The app is not signed by the PC. An APK from the PC will not install over it.")
    if now["head unit files"] != "2 files":
        warnings.append("No head unit files in the app: Android Auto cannot start from it.")
    if now["vpn always on"] not in ("null", "", APP):
        warnings.append(f"{now['vpn always on']} is the always-on VPN, which blocks the app's own address.")
    print("\n" + "\n".join(f"! {w}" for w in warnings) if warnings else "\nReady.")
    path = out_dir("preflight") / time.strftime("%Y%m%d-%H%M%S.json")
    path.write_text(json.dumps(now, indent=1))
    print(f"saved {path}")


def hotspot():
    return "on" if re.search(r"^\s*(ap_br_\S+|wlan1|ap0|swlan0)", shell("ls /sys/class/net | tr ' ' '\\n'"), re.M) else "off"


SERVICE = "SmokeTestForegroundService"
MINUTES_TO_WAIT = 45


def streaming():
    """The app's service is up. Asks Android, not the app's ports."""
    return SERVICE in shell(f"dumpsys activity services {APP}", check=False)


def head_unit_server():
    """The id of Android Auto's running server, or None. Asks Android: a look at the port would make the server deaf."""
    found = re.search(r"ServiceRecord\{(\w+) [^}]*HeadUnit\w*Service", shell(f"dumpsys activity services {GEARHEAD}", check=False))
    return found and found.group(1)


def app_address():
    prefs = shell(f"run-as {APP} cat shared_prefs/tesmaps_phase0_prefs.xml", check=False)
    return field(prefs, r'name="virtual_ip">([^<]*)<', "169.254.77.1")


def link():
    return subprocess.run(["nc", "-z", "-G", "3", app_address(), "8443"], capture_output=True).returncode == 0


def connected():
    return subprocess.run([adb_path(), *TARGET, "get-state"], capture_output=True, text=True).stdout.strip() == "device"


def wait(what):
    """
    Prints one clear line, and looks every 5 s whether it is done. Exit code 3 if nobody came. Enter, or a file
    .perf/go, goes on without looking, in case Android names things in another way than expected.
    """
    if what not in ("phone", "link"):
        require_phone()
    old = head_unit_server() if what == "new-server" else None
    route = ('on this Mac: sudo route -n add -host %s "$(adb -d shell ip -4 -o addr show | grep -E \' (wlan|ap_br|swlan)\' '
             "| head -1 | awk '{print $4}' | cut -d/ -f1)\"") % (app_address() if what == "link" else "")
    done, text = {
        "phone": (connected, "plug the phone in and unlock it"),
        "server": (head_unit_server, "on the phone: Android Auto settings > three dots > Start head unit server"),
        "new-server": (lambda: head_unit_server() not in (None, old), "on the phone: Android Auto settings > three dots > STOP head unit server, then start it again"),
        "stopped": (lambda: not streaming(), "on the phone: tap 'Stop streaming' in tesmaps"),
        "streaming": (streaming, "on the phone: open tesmaps and tap 'Start streaming'"),
        "link": (link, f"this Mac does not reach the app. Same Wi-Fi as the phone? Then, {route}"),
    }[what]
    if done():
        return
    go = OUT / "go"
    go.unlink(missing_ok=True)
    print(f"\n>>> PERSON NEEDED, {text}\n    (goes on by itself when done; or press Enter, or: touch {go})\n", flush=True)
    end = time.time() + MINUTES_TO_WAIT * 60
    while time.time() < end:
        if sys.stdin.isatty():
            forced = bool(select.select([sys.stdin], [], [], 5)[0] and sys.stdin.readline())
        else:
            time.sleep(5)
            forced = False
        if forced or go.exists():
            return print("    going on", flush=True)
        if done():
            return print("    done, thank you", flush=True)
    raise SystemExit(3)


def count_files(folder):
    """How many files the app has there. Never their content."""
    found = shell(f"run-as {APP} ls {folder} 2>/dev/null | wc -l", check=False).strip()
    return f"{found} files"


if __name__ == "__main__":
    if sys.argv[1:2] == ["wait"]:
        wait(sys.argv[2])
    else:
        preflight()
