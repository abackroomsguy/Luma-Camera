"""Sensor-domain calibration and resumable DNG job ownership regressions."""
import hashlib
from io import BytesIO
from pathlib import Path
import tempfile
import time
import unittest

from fastapi.testclient import TestClient
import numpy as np
from PIL import Image
import rawpy
import tifffile

from benchmark_raw import write_chart
from raw_develop import decode_linear
from server import Store,create_app


class RawTest(unittest.TestCase):
    def test_gain_map_and_demosaicing(self):
        with tempfile.TemporaryDirectory() as work:
            folder=Path(work)
            plain=folder/"plain.dng"
            shaded=folder/"shaded.dng"
            truth=write_chart(plain,360,240)
            write_chart(shaded,360,240,gain_map=True)
            plain_rgb,meta,_=decode_linear(plain,rawpy.DemosaicAlgorithm.AHD,lambda *_:None)
            self.assertEqual(meta["calibrated_gain_maps"],0)
            shaded_rgb,meta,_=decode_linear(shaded,rawpy.DemosaicAlgorithm.AHD,lambda *_:None)
            self.assertEqual(meta["calibrated_gain_maps"],1)
            inner=np.s_[8:-8,8:-8,:]
            np.testing.assert_allclose(np.mean(shaded_rgb[inner],axis=(0,1)),np.mean(plain_rgb[inner],axis=(0,1)),atol=15)
            self.assertLess(float(np.mean(np.abs(shaded_rgb[inner].astype(float)/65535-truth[inner]))),.01)

    def test_checked_type(self):
        with tempfile.TemporaryDirectory() as work:
            path=Path(work)/"fake.dng"
            tifffile.imwrite(path,np.zeros((100,100),np.uint16))
            with self.assertRaisesRegex(ValueError,"DNGVersion"):
                decode_linear(path,rawpy.DemosaicAlgorithm.AHD,lambda *_:None)

    def test_separate_paired_transfer_with_resume(self):
        with tempfile.TemporaryDirectory() as work:
            root=Path(work)
            original=root/"chart.dng"
            write_chart(original,288,192)
            content=original.read_bytes()
            digest=hashlib.sha256(content).digest()
            store=Store(root)
            with TestClient(create_app(root,root/"models")) as api:
                def pair():
                    token=api.post("/pair",json={"code":store.pair_code()}).json()["token"]
                    return {"Authorization":"Bearer "+token}
                mine,other=pair(),pair()
                spec={"mode":"RAW","crop":1.5,"request_id":"raw-test","sizes":[len(content)],"style":"natural","strength":72}
                self.assertEqual(api.post("/transfers",json=spec).status_code,401)
                self.assertEqual(api.post("/transfers",headers=mine,json=spec|{"sizes":[10,20]}).status_code,422)
                self.assertEqual(api.post("/transfers",headers=mine,json=spec|{"model":"realesrgan"}).status_code,422)
                self.assertEqual(api.post("/transfers",headers=mine,json=spec|{"style":"invalid"}).status_code,422)
                jid=api.post("/transfers",headers=mine,json=spec).json()["id"]
                base="/transfers/"+jid
                status="/jobs/"+jid
                self.assertEqual(api.put(base+"/0?offset=0",headers=other,content=content[:333]).status_code,404)
                self.assertEqual(api.put(base+"/0?offset=0",headers=mine,content=content[:333]).status_code,200)
            with TestClient(create_app(root,root/"models")) as api:
                self.assertEqual(api.get(base,headers=mine).json()["offsets"],[333])
                self.assertEqual(api.post(base+"/finish",headers=mine).status_code,409)
                self.assertEqual(api.put(base+"/0?offset=333",headers=mine,content=content[333:]).status_code,200)
                self.assertEqual(api.post(base+"/finish",headers=mine).status_code,200)
                for _ in range(160):
                    result=api.get(status,headers=mine).json()
                    if result["status"] in ("done","failed"): break
                    time.sleep(.025)
                self.assertEqual(result["status"],"done",result)
                self.assertEqual(result["metadata"]["source_format"],"Bayer DNG")
                self.assertFalse(result["metadata"]["generative"])
                self.assertEqual(api.get(status+"/result",headers=other).status_code,404)
                derivative=Image.open(BytesIO(api.get(status+"/result",headers=mine).content))
                self.assertEqual(derivative.size,(288,192))
                self.assertEqual(derivative.getexif()[271],"Luma test")
                self.assertEqual(hashlib.sha256(original.read_bytes()).digest(),digest)


if __name__=="__main__":
    unittest.main()
