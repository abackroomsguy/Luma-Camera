#!/usr/bin/env python3
"""Measure desktop JPEG-to-JPEG processing on reproducible synthetic bursts."""
import argparse
import json
from pathlib import Path
import platform
import tempfile

import cv2
import numpy as np
import torch

from pipeline import Restorer

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--size",default="4000x3000")
    parser.add_argument("--crop",type=float,default=10)
    parser.add_argument("--frames",type=int,default=3)
    parser.add_argument("--repeats",type=int,default=2)
    parser.add_argument("--modes",nargs="+",default=["OFF","NATURAL","EXTREME"])
    parser.add_argument("--models",type=Path,default=Path(__file__).parent/"models")
    args = parser.parse_args()
    w,h = map(int,args.size.split("x"))
    scene = np.random.default_rng(953).integers(20,235,(h,w,3),dtype=np.uint8)
    processor = Restorer(args.models)
    print(json.dumps({"input":"deterministic synthetic JPEG burst","device":
        torch.cuda.get_device_name() if torch.cuda.is_available() else "CPU","platform":platform.platform(),
        "torch":str(torch.__version__),"opencv":cv2.__version__,"frames":args.frames,"crop":args.crop,
        "image_size":[w,h]}),flush=True)
    with tempfile.TemporaryDirectory() as work:
        paths = []
        for i in range(args.frames):
            shifted = cv2.warpAffine(scene,np.float32([[1,0,i*.43],[0,1,-i*.35]]),(w,h),
                                     borderMode=cv2.BORDER_REPLICATE)
            path = Path(work)/f"{i}.jpg"
            cv2.imwrite(str(path),shifted,[cv2.IMWRITE_JPEG_QUALITY,90])
            paths.append(path)
        for mode in args.modes:
            for run in range(args.repeats):
                if torch.cuda.is_available():
                    torch.cuda.reset_peak_memory_stats()
                stats = processor.process(paths,Path(work)/"result.jpg",mode,args.crop,"auto",lambda *_:None)
                stats["iteration"] = run+1
                stats["peak_allocated_MiB"] = (round(torch.cuda.max_memory_allocated()/2**20,1)
                                               if torch.cuda.is_available() else None)
                stats["model_dtype"] = str(processor.model.dtype) if mode!="OFF" else None
                print(json.dumps(stats),flush=True)
if __name__=="__main__":
    main()
