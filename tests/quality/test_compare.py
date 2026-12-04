import tempfile
import unittest
from pathlib import Path
import cv2
import numpy as np
from compare import Photo,compare

META={"iso":100,"seconds":.01,"focal_mm":5.54,"aperture":1.8,"source_pixels":[800,600]}


def chart(seed):
    rng=np.random.default_rng(seed)
    img=np.full((600,800,3),70,np.uint8)
    for _ in range(220):
        center=tuple(map(int,rng.integers([0,0],[800,600])))
        col=tuple(map(int,rng.integers(30,235,3)))
        cv2.circle(img,center,int(rng.integers(4,42)),col,-1,cv2.LINE_AA)
    cv2.putText(img,'LUMA chart',(250,300),cv2.FONT_HERSHEY_SIMPLEX,2,(233,240,235),3,cv2.LINE_AA)
    return img


class CompareTest(unittest.TestCase):
    def test_matched_chart(self):
        a=chart(213)
        b=cv2.warpAffine(a,np.float32([[1,0,2],[0,1,-1]]),(800,600))
        with tempfile.TemporaryDirectory() as work:
            crop=Path(work)/'crop.png'
            report=compare(Photo(a,META),Photo(b,META),crop)
            self.assertEqual(report["comparison"],"accepted",report)
            self.assertGreater(report["registration"]["structure_correlation"],.97)
            self.assertTrue(crop.exists())
    def test_exposure_and_structure(self):
        base=Photo(chart(9),META)
        for other in (Photo(chart(999),META),Photo(base.image,META|{"iso":650}),Photo(base.image,META|{"focal_mm":2.4})):
            self.assertEqual(compare(base,other)["comparison"],"declined")

if __name__=="__main__": unittest.main()
