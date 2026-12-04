"""Verify clean resume, authorization and HTTP range streaming across worker restarts."""

from hashlib import sha256
import io
import json
from pathlib import Path
import tempfile
import time
import unittest
from uuid import uuid4
from fastapi.testclient import TestClient
from PIL import Image
from pairing import Store
from service import app_for


class RemoteTest(unittest.TestCase):
    def test_resume_and_stream(self):
        with tempfile.TemporaryDirectory() as work:
            home = Path(work)
            store = Store(home)
            image = Image.new("RGB", (1011, 791), "#654632")
            buf = io.BytesIO()
            image.save(buf, "PNG", compress_level=0)
            raw = buf.getvalue()
            spec = {
                "options": {"model": "opencv", "source_names": ["Sample.png"]},
                "request_id": str(uuid4()),
                "sizes": [len(raw)],
            }

            def open_app():
                return TestClient(app_for(home, "127.0.0.1", 8766, "private"))

            with open_app() as client:
                self.assertEqual(client.get("/library").status_code, 401)
                token = client.post("/pair", json={"code": store.pair_code()}).json()[
                    "token"
                ]
                headers = {"Authorization": "Bearer " + token}
                new = client.post("/uploads", json=spec, headers=headers)
                self.assertEqual(new.status_code, 200, new.text)
                data = new.json()
                url = "/uploads/" + data["id"]
                chunk = data["chunk_size"]
                self.assertEqual(
                    client.put(
                        url + "/0?offset=0", content=raw[:chunk], headers=headers
                    ).json()["offset"],
                    chunk,
                )
                self.assertEqual(
                    client.post(url + "/finish", headers=headers).status_code, 409
                )
            with open_app() as client:
                data = client.post("/uploads", headers=headers, json=spec).json()
                self.assertEqual(data["offsets"], [chunk])
                self.assertEqual(
                    client.put(
                        url + "/0?offset=0", headers=headers, content=b"stale"
                    ).status_code,
                    409,
                )
                for off in range(chunk, len(raw), chunk):
                    reply = client.put(
                        url + "/0?offset=" + str(off),
                        headers=headers,
                        content=raw[off : off + chunk],
                    )
                    self.assertEqual(reply.status_code, 200, reply.text)
                self.assertEqual(
                    client.post(url + "/finish", headers=headers).status_code, 200
                )
                with client.websocket_connect(
                    "/jobs/" + data["id"] + "/progress", headers=headers
                ) as ws:
                    while True:
                        state = ws.receive_json()
                        if state["status"] not in ("queued", "running"):
                            break
                self.assertEqual(state["status"], "done", state)
                listing = client.get("/library", headers=headers).json()
                self.assertEqual(listing["items"][0]["id"], data["id"])
                self.assertEqual(listing["items"][0]["name"], "Sample.png")
                base = "/jobs/" + data["id"]
                report = client.get(base + "/result.json", headers=headers).json()
                self.assertEqual(report["original_hash"], sha256(raw).hexdigest())
                thumb = client.get(
                    "/library/" + data["id"] + "/preview", headers=headers
                )
                self.assertLessEqual(
                    max(Image.open(io.BytesIO(thumb.content)).size), 480
                )
                part = client.get(
                    base + "/result.png", headers=headers | {"Range": "bytes=0-63"}
                )
                self.assertEqual((part.status_code, len(part.content)), (206, 64))
                second = {
                    "Authorization": "Bearer "
                    + client.post("/pair", json={"code": store.pair_code()}).json()[
                        "token"
                    ]
                }
                self.assertFalse(client.get("/library", headers=second).json()["items"])
                self.assertEqual(
                    client.get(
                        "/library/" + data["id"] + "/preview", headers=second
                    ).status_code,
                    404,
                )


if __name__ == "__main__":
    unittest.main()
