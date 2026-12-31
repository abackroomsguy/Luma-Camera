#!/usr/bin/env python3
"""Exercise the public ingress on cellular with a temporary gallery identity."""

import argparse
import fcntl
import hashlib
import json
from pathlib import Path
import secrets
import shutil
import sqlite3
import ssl
import subprocess
import datetime as dt


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--state", type=Path, default=Path.home() / ".local/state/luma-gallery"
    )
    parser.add_argument("--out", type=Path)
    opt = parser.parse_args()
    state = opt.state
    address = json.loads((state / "config.json").read_text())["public_endpoint"]
    assert address
    app = "studio.luma.gallery.networkprobe"
    apk = (
        Path(__file__).resolve().parents[1]
        / "app/build/outputs/apk/networkProbe/app-networkProbe.apk"
    )
    token = secrets.token_urlsafe(32)
    owner = hashlib.sha256(token.encode()).hexdigest()
    pin = hashlib.sha256(
        ssl.PEM_cert_to_DER_cert((state / "cert.pem").read_text())
    ).hexdigest()
    with (
        open("/tmp/a55-adb.lock", "a") as lock,
        sqlite3.connect(state / "service.sqlite") as db,
    ):
        fcntl.flock(lock, fcntl.LOCK_EX)
        model = subprocess.check_output(
            ["adb", "shell", "getprop", "ro.product.model"], text=True
        ).strip()
        if model != "SM-A556B":
            raise RuntimeError("Only the authorized SM-A556B is supported for device tests.")
        subprocess.run(["adb", "install", "-r", "-t", str(apk)], check=True)
        try:
            db.execute("INSERT INTO phones VALUES (?)", (owner,))
            db.commit()
            config = json.dumps(dict(address=address, pin=pin, token=token)).encode()
            subprocess.run(
                [
                    "adb",
                    "shell",
                    f"run-as {app} sh -c 'mkdir -p files && cat > files/probe.json'",
                ],
                input=config,
                check=True,
            )
            result = subprocess.check_output(
                [
                    "adb",
                    "shell",
                    "am",
                    "instrument",
                    "-w",
                    app + "/studio.luma.gallery.CellularProbe",
                ],
                text=True,
            )
            print(result)
            if "PASS cellular DNS and TCP" not in result:
                raise RuntimeError("Cellular probe did not pass")
            if opt.out:
                opt.out.write_text(
                    json.dumps(
                        {
                            "timestamp": dt.datetime.now(dt.timezone.utc).isoformat(),
                            "device": model,
                            "transport": "Android TRANSPORT_CELLULAR, network-specific DNS and sockets",
                            "external_port": int(address.rsplit(":", 1)[1]),
                            "verified": [
                                "pinned TLS",
                                "authenticated resumable upload",
                                "processing",
                                "owner-scoped listing",
                                "JPEG preview",
                                "PNG result",
                                "HTTP Range",
                            ],
                        },
                        indent=2,
                    )
                    + "\n"
                )
        finally:
            subprocess.run(["adb", "uninstall", app], stdout=subprocess.DEVNULL)
            rows = db.execute("SELECT id FROM jobs WHERE owner=?", (owner,)).fetchall()
            db.execute("DELETE FROM phones WHERE owner=?", (owner,))
            db.execute("DELETE FROM jobs WHERE owner=?", (owner,))
            db.commit()
            for (jid,) in rows:
                shutil.rmtree(state / "jobs" / jid, ignore_errors=True)


if __name__ == "__main__":
    main()
