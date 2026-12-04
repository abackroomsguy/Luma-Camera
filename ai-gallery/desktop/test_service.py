"""Integration tests with the real persistent queue and CPU renderer."""

import hashlib
import io
import json
from pathlib import Path
import tempfile
import time
import unittest
from uuid import uuid4
from fastapi.testclient import TestClient
from PIL import Image, ImageDraw
from pairing import Store
from service import app_for
from models import prompts, NEGATIVE
from models.supir import mask_for


class GalleryTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.home = Path(self.temp.name)
        self.store = Store(self.home)
        self.client = TestClient(
            app_for(self.home, "127.0.0.1", 8766, "test-admin")
        ).__enter__()
        self.addCleanup(self.client.__exit__, None, None, None)

    def pair(self):
        code = self.store.pair_code()
        token = self.client.post("/pair", json={"code": code}).json()["token"]
        self.assertEqual(
            self.client.post("/pair", json={"code": code}).status_code, 403
        )
        return {"Authorization": "Bearer " + token}

    def test_prompts(self):
        clean, neg = prompts({})
        self.assertNotIn("text reading", clean)
        self.assertEqual(neg, NEGATIVE)
        text, _ = prompts({"context": "Canon camera", "text_hint": "EOS R50"})
        self.assertIn('Canon camera, text reading "EOS R50"', text)

    def test_mask(self):
        m = mask_for(
            (30, 30),
            {
                "shapes": [
                    {"tool": "rectangle", "points": [[0.2, 0.2], [0.8, 0.8]]},
                    {"tool": "eraser", "width": 0.2, "points": [[0.5, 0.5]]},
                ],
                "feather": 0,
            },
        )
        self.assertEqual(m.getpixel((0, 0)), 0)
        self.assertEqual(m.getpixel((15, 15)), 0)
        self.assertEqual(m.getpixel((9, 9)), 255)

    def test_cancel_before_upload(self):
        headers = self.pair()
        request = str(uuid4())
        self.assertEqual(
            self.client.delete("/requests/" + request, headers=headers).status_code, 200
        )
        data = {"options": json.dumps({"model": "opencv"}), "request_id": request}
        response = self.client.post(
            "/jobs",
            headers=headers,
            data=data,
            files={"images": ("fixture.png", b"fixture", "image/png")},
        )
        self.assertEqual(response.status_code, 200)
        jid = response.json()["id"]
        self.assertEqual(
            self.client.get("/jobs/" + jid, headers=headers).json()["status"],
            "cancelled",
        )
        self.assertEqual(
            self.client.get(
                "/jobs/" + jid + "/result.png", headers=headers
            ).status_code,
            404,
        )

    def test_signature_development(self):
        headers = self.pair()
        if "signature" not in self.client.get("/models", headers=headers).json()["models"]:
            self.skipTest("Camera Signature module is unavailable")
        source = io.BytesIO()
        Image.new("RGB", (81, 52), "#7496ae").save(source, "PNG")
        pixels = source.getvalue()
        options = {"model": "signature", "style": "aviation", "strength": 65}
        def submit(opts):
            return self.client.post(
                "/jobs",
                headers=headers,
                data={"options": json.dumps(opts), "request_id": str(uuid4())},
                files={"images": ("dedicated-fixture.png", pixels, "image/png")},
            )
        self.assertEqual(submit(options | {"strength": "strong"}).status_code, 422)
        begin = {"sizes": [len(pixels)], "request_id": str(uuid4())}
        invalid = self.client.post(
            "/uploads", headers=headers, json=begin | {"options": options | {"style": "invalid"}},
        )
        self.assertEqual(invalid.status_code, 422)
        response = self.client.post("/uploads", headers=headers, json=begin | {"options": options})
        self.assertEqual(response.status_code, 200, response.text)
        job = response.json()["id"]
        self.assertEqual(
            self.client.put(f"/uploads/{job}/0?offset=0", headers=headers, content=pixels).status_code, 200,
        )
        self.assertEqual(
            self.client.post(
                f"/uploads/{job}/finish", headers=headers,
                json={"hashes": [hashlib.sha256(pixels).hexdigest()]},
            ).status_code,
            200,
        )
        path = "/jobs/" + job
        with self.client.websocket_connect(path + "/progress", headers=headers) as ws:
            for _ in range(120):
                status = ws.receive_json()
                if status["status"] not in ("running", "queued"):
                    break
            self.assertEqual(status["status"], "done", status)
        self.assertEqual(self.client.get(path, headers=self.pair()).status_code, 404)
        metadata = self.client.get(path + "/result.json", headers=headers).json()
        self.assertEqual(metadata["original_hash"], hashlib.sha256(pixels).hexdigest())
        developed = self.client.get(path + "/result.png", headers=headers).content
        with Image.open(io.BytesIO(developed)) as image:
            self.assertEqual(image.size, (81, 52))
            self.assertNotEqual(image.getpixel((40, 26)), (116, 150, 174))

    def test_queue(self):
        headers = self.pair()
        self.assertEqual(self.client.get("/models").status_code, 401)
        self.assertEqual(
            self.client.get("/studio/metrics", headers=headers).status_code, 403
        )
        image = Image.new("RGB", (93, 71), "#65ab98")
        ImageDraw.Draw(image).ellipse((11, 12, 52, 48), fill="#18291f")
        stream = io.BytesIO()
        image.save(stream, "PNG")
        source = stream.getvalue()

        def submit(model, count, scale):
            data = {
                "options": json.dumps(
                    {
                        "model": model,
                        "scale": scale,
                        "original_capture_identifier": "test",
                    }
                ),
                "request_id": str(uuid4()),
            }
            args = dict(
                headers=headers,
                data=data,
                files=[("images", ("frame.png", source, "image/png"))] * count,
            )
            response = self.client.post("/jobs", **args)
            self.assertEqual(response.status_code, 200, response.text)
            jid = response.json()["id"]
            self.assertEqual(self.client.post("/jobs", **args).json()["id"], jid)
            return jid

        for model, count, scale in [("opencv", 1, 1), ("fusion", 2, 2)]:
            jid = submit(model, count, scale)
            with self.client.websocket_connect(
                f"/jobs/{jid}/progress", headers=headers
            ) as ws:
                for _ in range(120):
                    status = ws.receive_json()
                    if status["status"] not in ("running", "queued"):
                        break
                self.assertEqual(status["status"], "done", status)
            path = f"/jobs/{jid}"
            report = self.client.get(path + "/result.json", headers=headers).json()
            self.assertEqual(
                report["original_hash"], hashlib.sha256(source).hexdigest()
            )
            self.assertEqual(report["output_resolution"], [93 * scale, 71 * scale])
            result = self.client.get(path + "/result.png", headers=headers)
            self.assertEqual(
                Image.open(io.BytesIO(result.content)).size, (93 * scale, 71 * scale)
            )
            self.assertEqual(
                self.client.get(path, headers=self.pair()).status_code, 404
            )
        admin = {"Authorization": "Bearer test-admin"}
        metrics = self.client.get("/studio/metrics", headers=admin).json()
        self.assertGreaterEqual(len(metrics["jobs"]), 2)
        cfg = metrics["config"] | {"tile_size": 256}
        self.assertEqual(
            self.client.post("/studio/config", json=cfg, headers=admin).json()[
                "tile_size"
            ],
            256,
        )
        self.assertEqual(
            self.client.post(
                "/studio/config", json=cfg | {"vram_budget_gib": 400}, headers=admin
            ).status_code,
            422,
        )


if __name__ == "__main__":
    unittest.main()
