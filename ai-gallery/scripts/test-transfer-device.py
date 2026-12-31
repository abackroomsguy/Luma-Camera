#!/usr/bin/env python3
"""Exercise the installed app on a paired A55 with a generated photograph."""

import argparse
import fcntl
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET
from PIL import Image, ImageDraw

PACKAGE = "studio.luma.gallery"


def adb(*args, binary=False, input=None):
    raw = subprocess.check_output(["adb", *args], input=input)
    return raw if binary else raw.decode()


def controls():
    text = adb("exec-out", "uiautomator", "dump", "/dev/tty")
    return list(
        ET.fromstring(text.split("</hierarchy>")[0] + "</hierarchy>").iter("node")
    )


def click(label):
    for _ in range(12):
        nodes = [
            n
            for n in controls()
            if n.get("package") == PACKAGE
            and label in (n.get("text"), n.get("content-desc"))
        ]
        if nodes:
            win = adb("shell", "dumpsys", "window")
            if not any(
                PACKAGE in line for line in win.splitlines() if "mFocusedApp" in line
            ):
                raise RuntimeError("Gallery lost focus")
            x, y, r, b = map(int, re.findall(r"\d+", nodes[-1].get("bounds")))
            adb("shell", "input", "tap", str((x + r) // 2), str((y + b) // 2))
            return
        time.sleep(0.5)
    raise RuntimeError("Gallery control unavailable: " + label)


def test(model, apk, browse):
    if apk:
        adb("install", "-r", str(apk))
    file = "Luma_transfer_test_" + uuid.uuid4().hex[:8]
    img = Image.new("RGB", (271, 193), "#233b30")
    ImageDraw.Draw(img).ellipse((25, 45, 165, 155), fill="#e1c47b")
    stream = io.BytesIO()
    img.save(stream, "JPEG", quality=95)
    data = stream.getvalue()
    original_sha = hashlib.sha256(data).hexdigest()
    collection = "content://media/external_primary/images/media"
    fixture = "/sdcard/Pictures/LumaTests/" + file + ".jpg"
    adb("shell", "mkdir", "-p", "/sdcard/Pictures/LumaTests")
    adb("shell", "cat > " + fixture, input=data)
    adb(
        "shell",
        "am",
        "broadcast",
        "-a",
        "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
        "-d",
        "file://" + fixture,
    )
    uri = None
    result_paths = []
    try:
        for _ in range(25):
            query = adb(
                "shell",
                "content query --uri "
                + collection
                + " --projection _id --where \"_display_name='"
                + file
                + ".jpg'\"",
            )
            match = re.search(r"_id=(\d+)", query)
            if match:
                uri = collection + "/" + match[1]
                break
            time.sleep(0.4)
        assert uri is not None, "MediaStore did not index the generated photograph"
        adb("shell", "pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
        adb(
            "shell",
            "am",
            "start",
            "-W",
            "-a",
            "android.intent.action.VIEW",
            "-d",
            uri,
            "-t",
            "image/jpeg",
            "-n",
            PACKAGE + "/.MainActivity",
        )
        click("Enhance")
        # A paired server exposes the restoration chooser once capabilities load.
        for _ in range(15):
            if any("Restoration   " in n.get("text", "") for n in controls()):
                break
            time.sleep(0.75)
        else:
            raise RuntimeError("The paired desktop did not supply model capabilities")
        if model != "opencv":
            click("Restoration   Natural  ⌄")
            click(
                {
                    "swinir": "Super resolution · SwinIR",
                    "supir": "Prompt-guided · SUPIR",
                }[model]
            )
        click("Enhance")
        out = "/sdcard/Pictures/Luma/Enhanced"
        meta = "/sdcard/Download/Luma/Metadata"
        for _ in range(300):
            hits = adb(
                "shell", f"find {out} -name '{file}_*.png' 2>/dev/null || true"
            ).splitlines()
            if hits:
                jpeg = hits[0]
                side = meta + "/" + Path(jpeg).stem + ".json"
                result_paths = [jpeg, side]
                report = json.loads(adb("exec-out", "cat", side))
                assert (
                    report["original_hash"] == original_sha
                    and report["model"].lower() == model
                )
                assert (
                    hashlib.sha256(
                        adb("exec-out", "content", "read", "--uri", uri, binary=True)
                    ).hexdigest()
                    == original_sha
                )
                output = Image.open(
                    io.BytesIO(adb("exec-out", "cat", jpeg, binary=True))
                )
                assert list(output.size) == report["output_resolution"]
                if browse:
                    adb("shell", "am", "force-stop", PACKAGE)
                    adb("shell", "am", "start", "-W", "-n", PACKAGE + "/.MainActivity")
                    click("More")
                    click("Desktop studio")
                    click("Browse desktop results")
                    click(file + ".jpg")
                    for _ in range(25):
                        nodes = controls()
                        if any(n.get("text") == "Share" for n in nodes):
                            break
                        time.sleep(0.5)
                    else:
                        raise RuntimeError(
                            "Full-resolution desktop stream did not finish"
                        )
                return {
                    "desktop_result_streamed": browse,
                    "device": adb("shell", "getprop", "ro.product.model").strip(),
                    "model": report["model"],
                    "original_untouched": True,
                    "source_sha256": original_sha,
                    "output_resolution": report["output_resolution"],
                    "json_downloaded": True,
                    "desktop_processing_seconds": report["processing_seconds"],
                }
            time.sleep(1)
        raise TimeoutError("Result did not appear")
    finally:
        if uri:
            adb("shell", "content", "delete", "--uri", uri)
        else:
            adb("shell", "rm", "-f", fixture)
        # Exact test outputs are owned by this test, guarded by its unique basename.
        for path in result_paths:
            if Path(path).name.startswith(file + "_"):
                adb("shell", "rm", "-f", path)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--out", type=Path)
    p.add_argument("--model", choices=["opencv", "swinir", "supir"], default="opencv")
    p.add_argument("--install", type=Path)
    p.add_argument("--browse", action="store_true")
    args = p.parse_args()
    with open("/tmp/a55-adb.lock", "a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if adb("shell", "getprop", "ro.product.model").strip() != "SM-A556B":
            raise SystemExit("Only the authorized SM-A556B is supported for device tests.")
        result = test(args.model, args.install, args.browse)
    serialized = json.dumps(result, indent=2)
    if args.out:
        args.out.write_text(serialized + "\n")
    print(serialized)
