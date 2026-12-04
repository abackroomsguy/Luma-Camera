"""Run an isolated localhost TLS instance and exercise the phone's media protocol."""
import argparse
import contextlib
import io
import json
import socket
import ssl
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from pathlib import Path

import cv2
import httpx
import numpy as np
from PIL import Image, ImageOps
import torch
import uvicorn
from websockets.sync.client import connect

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "desktop"))
from server import Store, create_app


def jpeg(mat):
    ok, buf = cv2.imencode(".jpg", mat, [cv2.IMWRITE_JPEG_QUALITY, 94])
    assert ok
    return buf.tobytes()


def fixtures():
    random = np.random.default_rng(42)
    texture = random.integers(30, 200, (300, 400, 3), dtype=np.uint8)
    base = cv2.resize(texture, (1600, 1200), interpolation=cv2.INTER_CUBIC)
    cv2.putText(base, "A55  CAMERA2", (420, 645), cv2.FONT_HERSHEY_DUPLEX, 3, (20, 220, 220), 5)
    moved = cv2.warpAffine(base, np.float32([[1, 0, .6], [0, 1, -.4]]), (1600, 1200), borderMode=cv2.BORDER_REFLECT)
    return list(map(jpeg, (base, moved, cv2.GaussianBlur(base, (19, 19), 4))))


@contextlib.contextmanager
def local_server(home):
    cert, key = home / "cert.pem", home / "key.pem"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=localhost", "-addext", "subjectAltName=IP:127.0.0.1",
                    "-keyout", str(key), "-out", str(cert)], check=True, capture_output=True)
    store = Store(home / "test-state")
    app = create_app(store.home, ROOT / "desktop/models")
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
        cfg = uvicorn.Config(app, ssl_keyfile=key, ssl_certfile=cert, log_level="warning",
                             access_log=False, ws="websockets-sansio")
        server = uvicorn.Server(cfg)
        thread = threading.Thread(target=server.run, kwargs={"sockets": [sock]}, daemon=True)
        thread.start()
        for _ in range(250):
            if server.started:
                break
            if not thread.is_alive():
                raise RuntimeError("Test server exited during startup")
            time.sleep(.04)
        assert server.started
        try:
            yield store, "127.0.0.1:" + str(port), ssl.create_default_context(cafile=str(cert))
        finally:
            server.should_exit = True
            thread.join(30)
            assert not thread.is_alive(), "Test server did not stop"


def exercise(client, store, endpoint, tls, camera_file):
    report = {"torch": torch.__version__, "cuda": torch.version.cuda, "gpu": torch.cuda.get_device_name(),
              "input": "A55 JPEG plus generated three-frame alignment fixture" if camera_file else "generated fixture",
              "stills": []}
    first = store.pair_code()
    assert client.get("/jobs/unknown").status_code == 401
    assert client.post("/pair", json={"code": "invalid"}).status_code == 403
    response = client.post("/pair", json={"code": first})
    response.raise_for_status()
    token = response.json()["token"]
    assert client.post("/pair", json={"code": first}).status_code == 403
    headers = {"Authorization": f"Bearer {token}"}
    other = client.post("/pair", json={"code": store.pair_code()}).json()["token"]
    frames = fixtures()
    original = camera_file.read_bytes() if camera_file else frames[0]
    with Image.open(io.BytesIO(original)) as image:
        expected = ImageOps.exif_transpose(image).size

    def send(mode, packets, crop, ident=None):
        data = {"mode": mode, "model": "auto", "crop": str(crop), "request_id": ident or str(uuid.uuid4())}
        parts = [("frames", ("capture.jpg", f, "image/jpeg")) for f in packets]
        r = client.post("/jobs", data=data, files=parts, headers=headers)
        r.raise_for_status()
        return r.json()["id"]

    for mode, packets, crop in [("OFF", [original], 9.5346), ("NATURAL", frames, 4), ("EXTREME", [original], 9.5346)]:
        start = time.monotonic()
        ident = str(uuid.uuid4())
        if mode == "EXTREME":
            spec = {"request_id":ident, "mode":mode, "model":"auto", "crop":crop, "sizes":[len(x) for x in packets]}
            def begin():
                return client.post("/transfers", json=spec, headers=headers).raise_for_status().json()["id"]
            jid = begin()
            assert begin() == jid
            for i, packet in enumerate(packets):
                at = client.get("/transfers/"+jid, headers=headers).raise_for_status().json()["offsets"][i]
                while at < len(packet):
                    chunk = packet[at:at+(384<<10)]
                    ack = client.put(f"/transfers/{jid}/{i}", params={"offset":at}, content=chunk, headers=headers)
                    at = ack.raise_for_status().json()["offset"]
            client.post(f"/transfers/{jid}/finish",headers=headers).raise_for_status()
        else:
            jid = send(mode, packets, crop, ident)
            assert send(mode, packets, crop, ident) == jid
        assert client.get("/jobs/" + jid, headers={"Authorization": f"Bearer {other}"}).status_code == 404
        values = set()
        while time.monotonic() - start < 240:
            state = client.get("/jobs/" + jid, headers=headers).raise_for_status().json()
            values.add(state["progress"])
            if state["status"] in ("done", "cancelled", "failed"):
                break
            time.sleep(.12)
        assert state["status"] == "done", state
        media = client.get(f"/jobs/{jid}/result", headers=headers).raise_for_status()
        with Image.open(io.BytesIO(media.content)) as enhanced:
            enhanced.load()
            tags = json.loads(enhanced.getexif()[270])
            assert enhanced.size == ((1600, 1200) if mode == "NATURAL" else expected)
        assert tags["mode"] == mode and tags["generative"] == (mode == "EXTREME")
        if mode == "NATURAL":
            assert tags["frames_fused"] == 2, tags
        entry = state["metadata"] | {"wall_ms": round(1000*(time.monotonic()-start)), "jpeg_bytes": len(media.content),
                                     "distinct_progress_values_polled": len(values)}
        report["stills"].append(entry)

    jid = send("NATURAL", [original], 1)
    assert client.delete("/jobs/" + jid, headers=headers).raise_for_status().json()["status"] == "cancelled"
    assert client.get(f"/jobs/{jid}/result", headers=headers).status_code == 409
    report["auth_replay_owner_isolation_retry_and_cancel"] = "passed"

    packet = jpeg(cv2.resize(cv2.imdecode(np.frombuffer(frames[0], np.uint8), cv2.IMREAD_COLOR), (256, 192)))
    intervals, inference, sizes = [], [], []
    from websockets.exceptions import ConnectionClosedError
    deadline = time.monotonic() + 30
    while True:
        try:
            with connect(f"wss://{endpoint}/preview?metrics=1&width=256&quality=75", additional_headers=headers,
                         ssl=tls, open_timeout=10, proxy=None) as ws:
                for i in range(8):
                    start = time.monotonic()
                    ws.send(packet)
                    metrics = json.loads(ws.recv(timeout=30))
                    data = ws.recv(timeout=30)
                    assert isinstance(data, bytes)
                    with Image.open(io.BytesIO(data)) as decoded:
                        assert decoded.size == (512, 384)
                    if i:
                        intervals.append((time.monotonic()-start)*1000)
                        inference.append(metrics["inference_ms"])
                        sizes.append(len(packet)+len(data))
            break
        except ConnectionClosedError as exc:
            if not exc.rcvd or exc.rcvd.code != 1013 or time.monotonic() >= deadline:
                raise
            intervals.clear()
            inference.clear()
            sizes.clear()
            time.sleep(.25)
    report["preview"] = {"transport": "desktop loopback WSS", "model": metrics["model"], "input": [256,192],
                         "output": [512,384], "warmup_frames": 1, "measured_frames": len(intervals),
                         "median_roundtrip_ms": round(statistics.median(intervals),1),
                         "median_inference_ms": round(statistics.median(inference),1),
                         "serialized_fps": round(1000/statistics.mean(intervals),2),
                         "mean_payload_bytes_per_frame_bidirectional": round(statistics.mean(sizes))}
    return report


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--camera-jpeg", type=Path)
    p.add_argument("--report", type=Path)
    args = p.parse_args()
    with tempfile.TemporaryDirectory(prefix="lens-accept-") as directory, local_server(Path(directory)) as (s, ep, tls):
        with httpx.Client(base_url="https://" + ep, verify=tls, timeout=30, trust_env=False) as client:
            result = exercise(client, s, ep, tls, args.camera_jpeg)
    output = json.dumps(result, indent=2)
    if args.report:
        args.report.write_text(output + "\n")
    print(output)
