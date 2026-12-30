#!/usr/bin/env python3
"""The phone over adb: helpers for the other scripts, and the preflight check.

  python3 tools/perf/phone.py            what is on the phone, and is it ready to be measured? Reads only.

No script in this folder uninstalls the app, clears its data or opens Android Auto's port to look at it.
"""
import json
import os
import re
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
    """Status 0..6 and the temperatures now, from the part that the hardware reports (the cached part can be old)."""
    text = shell("dumpsys thermalservice")
    status = int(re.search(r"Thermal Status: (\d)", text).group(1))
    now = text.split("Current temperatures from HAL:")[-1].split("Current cooling")[0]
    temps = {name: float(value) for value, name in re.findall(r"mValue=([-\d.]+), mType=-?\d+, mName=([\w-]+)", now)}
    return {"status": status, "skin": temps.get("VIRTUAL-SKIN"), "battery": temps.get("battery"), "big": temps.get("BIG")}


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


def count_files(folder):
    """How many files the app has there. Never their content."""
    found = shell(f"run-as {APP} ls {folder} 2>/dev/null | wc -l", check=False).strip()
    return f"{found} files"


if __name__ == "__main__":
    preflight()
