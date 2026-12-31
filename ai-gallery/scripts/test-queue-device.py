#!/usr/bin/env python3
"""Check pairing, hashes, variant links and cancellation in the separate probe APK."""

import argparse
import fcntl
import re
import socket
import subprocess
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--apk",
        type=Path,
        default=ROOT / "app/build/outputs/apk/networkProbe/app-networkProbe.apk",
    )
    args = parser.parse_args()
    with (
        tempfile.TemporaryDirectory() as state,
        socket.socket() as sock,
        open("/tmp/a55-adb.lock", "a") as lock,
    ):
        sock.bind(("127.0.0.1", 0))
        port = str(sock.getsockname()[1])
        sock.close()
        cmd = [str(ROOT / "desktop/start.sh")]
        fcntl.flock(lock, fcntl.LOCK_EX)
        model = subprocess.check_output(
            ["adb", "shell", "getprop", "ro.product.model"], text=True
        ).strip()
        if model != "SM-A556B":
            raise RuntimeError("Only the authorized SM-A556B is supported for device tests.")
        proc = subprocess.Popen(
            [*cmd, "serve", "--state", state, "--port", port],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        try:
            for _ in range(90):
                if proc.poll() is not None:
                    raise RuntimeError("Probe desktop stopped")
                try:
                    with socket.create_connection(("127.0.0.1", int(port)), timeout=1):
                        break
                except OSError:
                    time.sleep(0.4)
            credentials = subprocess.check_output(
                [*cmd, "pair", "--state", state], text=True
            )
            pin = re.search(r"Fingerprint (\w+)", credentials)[1]
            code = re.search(r"code (\d+)", credentials)[1]
            subprocess.run(["adb", "reverse", "tcp:" + port, "tcp:" + port], check=True)
            subprocess.run(["adb", "install", "-r", "-t", str(args.apk)], check=True)
            result = subprocess.check_output(
                [
                    "adb",
                    "shell",
                    "am",
                    "instrument",
                    "-w",
                    "-e",
                    "address",
                    "127.0.0.1:" + port,
                    "-e",
                    "pin",
                    pin,
                    "-e",
                    "pair",
                    code,
                    "studio.luma.gallery.networkprobe/studio.luma.gallery.TransferProbe",
                ],
                text=True,
            )
            print(result)
            if "PASS pinned pairing" not in result:
                raise RuntimeError("Network instrumentation failed")
        finally:
            subprocess.run(
                ["adb", "reverse", "--remove", "tcp:" + port], stdout=subprocess.DEVNULL
            )
            subprocess.run(
                ["adb", "uninstall", "studio.luma.gallery.networkprobe"],
                stdout=subprocess.DEVNULL,
            )
            proc.terminate()
            proc.wait(timeout=30)


if __name__ == "__main__":
    main()
