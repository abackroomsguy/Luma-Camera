"""Regression coverage for serial, isolated photographic development."""
from io import BytesIO
from pathlib import Path
import tempfile
import time
import unittest

import cv2
import numpy as np
from PIL import Image
from fastapi.testclient import TestClient

from server import Store, create_app
from signature import STYLES, grade


class SignatureTest(unittest.TestCase):
    def setUp(self):
        y, x = np.indices((221,341))
        self.photo = np.stack((141-((y+x)//4), 123+(x//9), 138+(y//8)),axis=-1).astype(np.uint8)

    def test_styles_keep_geometry_and_leave_input_unchanged(self):
        original = self.photo.copy()
        amounts, _ = grade(self.photo,"film",0)
        np.testing.assert_array_equal(amounts,original)
        results = set()
        for style in STYLES:
            rendered, details = grade(self.photo,style,70)
            self.assertEqual(rendered.shape,original.shape)
            self.assertEqual(rendered.dtype,np.uint8)
            self.assertEqual(details["style"],style)
            self.assertEqual(details["strength"],70)
            results.add(rendered.tobytes())
        self.assertEqual(len(results),len(STYLES))
        np.testing.assert_array_equal(self.photo,original)

    def test_paired_devices_can_submit_same_request_id_without_mixing(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            store = Store(folder)
            with TestClient(create_app(folder,folder/"models")) as client:
                devices = [{"Authorization":"Bearer "+client.post("/pair",json={"code":store.pair_code()}).json()["token"]}
                           for _ in range(2)]
                images = [self._image(phase) for phase in (0,25)]
                jobs = []
                for i, headers in enumerate(devices):
                    manifest = dict(mode="SIGNATURE",crop=1.0,request_id="same-on-two-phones",
                                    sizes=[len(images[i])],style=STYLES[i],strength=65)
                    invalid = client.post("/transfers",headers=headers,json=manifest | {"strength":True})
                    self.assertEqual(invalid.status_code,422)
                    response = client.post("/transfers",headers=headers,json=manifest)
                    self.assertEqual(response.status_code,200,response.text)
                    job = response.json()["id"]
                    jobs.append(job)
                    self.assertEqual(client.post("/transfers",headers=headers,json=manifest).json()["id"],job)
                    self.assertEqual(client.post("/transfers",headers=headers,json=manifest | {"style":"film"}).status_code,409)
                    self.assertEqual(client.put(f"/transfers/{job}/0?offset=0",headers=headers,content=images[i]).status_code,200)
                    self.assertEqual(client.post(f"/transfers/{job}/finish",headers=headers).status_code,200)
                self.assertNotEqual(*jobs)
                for i, job in enumerate(jobs):
                    status = f"/jobs/{job}"
                    for _ in range(80):
                        result = client.get(status,headers=devices[i]).json()
                        if result["status"] in ("done","failed"):
                            break
                        time.sleep(.025)
                    self.assertEqual(result["status"],"done",result)
                    self.assertEqual(result["metadata"]["style"],STYLES[i])
                    self.assertEqual(result["metadata"]["strength"],65)
                    self.assertFalse(result["metadata"]["generative"])
                    self.assertEqual(client.get(status+"/result",headers=devices[1-i]).status_code,404)
                    result = client.get(status+"/result",headers=devices[i])
                    self.assertEqual(result.status_code,200)
                    with Image.open(BytesIO(result.content)) as jpg:
                        self.assertEqual(jpg.size,(341,221))
                        self.assertEqual(jpg.getexif().get_ifd(34665)[36867],"2026:12:04 12:00:00")

    def _image(self, gain):
        rgb = cv2.cvtColor(self.photo+gain,cv2.COLOR_BGR2RGB)
        exif = Image.Exif()
        exif[34665] = {36867:"2026:12:04 12:00:00"}
        dest = BytesIO()
        Image.fromarray(rgb).save(dest,"JPEG",quality=96,exif=exif)
        return dest.getvalue()


if __name__ == "__main__":
    unittest.main()
