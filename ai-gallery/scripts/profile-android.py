#!/usr/bin/env python3
"""Measure a cold-process traversal of the Photos timeline on an authorized device."""

import argparse
import fcntl
import json
import re
import subprocess
import time
from pathlib import Path

PACKAGE = "studio.luma.gallery"


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True)


def profile():
    size = adb("shell", "wm", "size")
    width, height = map(int, re.findall(r"(\d+)x(\d+)", size)[-1])
    x = int(width * 0.463)
    start, end = int(height * 0.77), int(height * 0.265)
    adb("shell", "am", "force-stop", PACKAGE)
    adb(
        "shell",
        "am",
        "start",
        "-a",
        "android.intent.action.MAIN",
        "-n",
        PACKAGE + "/.MainActivity",
    )
    time.sleep(3)

    def is_focused():
        return any(
            PACKAGE in line
            for line in adb("shell", "dumpsys", "window").splitlines()
            if "mCurrentFocus" in line
        )

    if not is_focused():
        raise SystemExit(
            "Open the gallery, grant library access and keep the phone unlocked."
        )
    adb("shell", "dumpsys", "gfxinfo", PACKAGE, "reset")
    for _ in range(8):
        if not is_focused():
            raise SystemExit(
                "Another window took focus during the sample. Discarding the run."
            )
        adb("shell", "input", "swipe", str(x), str(start), str(x), str(end), "320")
        time.sleep(0.22)
    if not is_focused():
        raise SystemExit("The gallery lost focus. Discarding the run.")
    stats = adb("shell", "dumpsys", "gfxinfo", PACKAGE, "framestats")

    def metric(label):
        match = re.search(r"^" + re.escape(label) + r": (\d+)", stats, re.M)
        if not match:
            raise RuntimeError(f"Android gfxinfo omitted {label}")
        return int(match.group(1))

    display = adb("shell", "dumpsys", "display")
    rate = re.search(r"mActiveRenderFrameRate=([\d.]+)", display)
    return {
        "device": adb("shell", "getprop", "ro.product.model").strip(),
        "android_sdk": int(adb("shell", "getprop", "ro.build.version.sdk")),
        "screen_px": [width, height],
        "active_display_hz_after_test": float(rate.group(1)) if rate else None,
        "workload": "8 upward timeline swipes, 320 ms drag, 220 ms pause",
        "rendered_frames": metric("Total frames rendered"),
        "janky_frames": metric("Janky frames"),
        "missed_vsync": metric("Number Missed Vsync"),
        "frame_time_ms": {
            f"p{p}": metric(f"{p}th percentile") for p in (50, 90, 95, 99)
        },
        "gpu_time_ms": {
            f"p{p}": metric(f"{p}th gpu percentile") for p in (50, 90, 95, 99)
        },
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path)
    parser.add_argument(
        "--install", type=Path, help="Install this APK while holding the device lock"
    )
    args = parser.parse_args()
    with open("/tmp/a55-adb.lock", "a") as device_lock:
        fcntl.flock(device_lock, fcntl.LOCK_EX)
        model = adb("shell", "getprop", "ro.product.model").strip()
        if model != "SM-A556B":
            raise SystemExit("Only the authorized SM-A556B is supported for device tests.")
        if args.install:
            adb("install", "-r", str(args.install))
        result = json.dumps(profile(), indent=2)
    if args.out:
        args.out.write_text(result + "\n")
    print(result)
