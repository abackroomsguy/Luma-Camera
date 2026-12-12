import io
import os
from pathlib import Path
import tempfile
import time
import unittest

from fastapi.testclient import TestClient
from PIL import Image, ImageDraw
from server import Store, create_app
from zoom_guide import views


class ZoomGuideTest(unittest.TestCase):
    def setUp(self):
        image = Image.new("RGB",(1200,900),"skyblue")
        ImageDraw.Draw(image).ellipse((520,370,680,530),fill="red")
        self.photo = io.BytesIO()
        image.save(self.photo,"JPEG")

    def test_nested_views(self):
        patches = views(self.photo,4)
        counts = [sum(r>200 and b<100 for r,g,b in patch.getdata()) for patch in patches]
        self.assertTrue(counts[0]<counts[1]<counts[2])

    @unittest.skipUnless(os.getenv("LUMA_GPU_TEST"), "requires downloaded models and CUDA")
    def test_guided_restore(self):
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp)
            store = Store(state)
            with TestClient(create_app(state,Path(__file__).parent/"models")) as api:
                photo = self.photo.getvalue()
                endpoint = "/zoom/describe?crop=4"
                self.assertEqual(api.post(endpoint,content=photo).status_code,401)
                token = api.post("/pair",json={"code":store.pair_code()}).json()["token"]
                api.headers["Authorization"]="Bearer "+token
                caption = api.post(endpoint,content=photo).raise_for_status().json()["description"]
                self.assertTrue(caption)
                print("Three-view description",caption)
                spec = dict(request_id="chart",sizes=[len(photo)],mode="GUIDED",model="swinir",
                            crop=4,style="signature",strength=85,guidance="A red ball on a blue sky, preserve the colors")
                jid = api.post("/transfers",json=spec).raise_for_status().json()["id"]
                api.put(f"/transfers/{jid}/0?offset=0",content=photo).raise_for_status()
                api.post(f"/transfers/{jid}/finish").raise_for_status()
                for _ in range(600):
                    job=api.get(f"/jobs/{jid}").json()
                    if job["status"] in ("failed","done"):
                        break
                    time.sleep(.1)
                print(job)
                self.assertEqual(job["status"],"done")
                output = api.get(f"/jobs/{jid}/result").raise_for_status()
                self.assertEqual(Image.open(io.BytesIO(output.content)).size,(1200,900))
