"""Reproduce Luma's desktop benchmark on generated, non-personal images."""
import argparse
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import resource
import tempfile
import time
import threading

import cv2
import numpy as np
from PIL import Image

from gpu_lease import claim_gpu
from pipeline import Restorer


def fixture(width, height):
    y = np.linspace(0,1,height,dtype=np.float32)[:,None]
    x = np.linspace(0,1,width,dtype=np.float32)[None,:]
    field = np.zeros((height,width,3),np.uint8)
    field[:,:,0] = 125-30*y+8*x
    field[:,:,1] = 127-47*y+22*x
    field[:,:,2] = 143-24*y+60*x
    cv2.rectangle(field,(width//8,height//6),(width//4,3*height//4),(43,72,93),-1)
    cv2.ellipse(field,(width//2,height//2),(width//5,height//9),25,0,300,(197,203,212),-1)
    cv2.putText(field,"LUMA 100", (width//3,height//2),cv2.FONT_HERSHEY_SIMPLEX,width/700,(32,39,46),7)
    noise = np.random.default_rng(42).integers(-4,5,(height,width,1),dtype=np.int16)
    return np.clip(field.astype(np.int16)+noise,0,255).astype(np.uint8)


@contextmanager
def process_gpu_peak():
    """Sample per-process NVML memory, including CUDA and TensorRT allocations."""
    import pynvml as nvml

    state = {"peak": None}
    stop = threading.Event()
    pid = os.getpid()

    def sample():
        try:
            nvml.nvmlInit()
            try:
                devices = [nvml.nvmlDeviceGetHandleByIndex(i) for i in range(nvml.nvmlDeviceGetCount())]
                while not stop.is_set():
                    processes = [p for d in devices for p in nvml.nvmlDeviceGetComputeRunningProcesses(d)]
                    memory = [p.usedGpuMemory for p in processes if p.pid == pid and p.usedGpuMemory is not None]
                    if memory:
                        state["peak"] = max(state["peak"] or 0,sum(memory))
                    stop.wait(.025)
            finally:
                nvml.nvmlShutdown()
        except nvml.NVMLError:
            pass

    thread = threading.Thread(target=sample,daemon=True)
    thread.start()
    try:
        yield state
    finally:
        stop.set()
        thread.join()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--models",type=Path,default=Path(__file__).parent/"models")
    parser.add_argument("--output",type=Path,help="Save clean JSON independently of backend logs")
    parser.add_argument("--gpu",action="store_true",help="Include the installed SwinIR and Real-ESRGAN")
    parser.add_argument("--width",type=int,default=4080)
    parser.add_argument("--height",type=int,default=3060)
    options = parser.parse_args()
    w,h = options.width,options.height
    image = fixture(w,h)
    restorer = Restorer(options.models)
    results = []
    with tempfile.TemporaryDirectory() as work:
        sources = [Path(work)/f"original-{i}.jpg" for i in range(3)]
        for idx,(path,ev) in enumerate(zip(sources,(0,-.55,.42))):
            frame = cv2.convertScaleAbs(image,alpha=2**ev)
            frame = cv2.warpAffine(frame,np.float32([[1,0,idx*.7],[0,1,idx*-.5]]),(w,h),borderMode=cv2.BORDER_REPLICATE)
            assert cv2.imwrite(str(path),frame,[cv2.IMWRITE_JPEG_QUALITY,96])
        original_hashes = [hashlib.sha256(path.read_bytes()).hexdigest() for path in sources]
        for mode,style,crop in [("SIGNATURE","signature",1),("SIGNATURE","aviation",2)] + (
                [("NATURAL","signature",3),("EXTREME","signature",3)] if options.gpu else []):
            path = Path(work)/"developed.jpg"
            torch = None
            if mode != "SIGNATURE":
                import torch
                torch.cuda.reset_peak_memory_stats()
            start = time.perf_counter()
            if torch is None:
                result = restorer.process(sources,path,mode,crop,"auto",lambda *_:None,style=style,strength=75)
            else:
                with claim_gpu(), process_gpu_peak() as memory:
                    result = restorer.process(sources,path,mode,crop,"auto",lambda *_:None,style=style,strength=75)
            elapsed_ms = round((time.perf_counter()-start)*1000,1)
            with Image.open(path) as output:
                assert output.size == (w,h)
            result.update(elapsed_ms=elapsed_ms,jpeg_bytes=path.stat().st_size)
            if torch is not None:
                result.update(gpu=torch.cuda.get_device_name(),
                              torch_peak_allocated_mib=round(torch.cuda.max_memory_allocated()/2**20,1),
                              nvml_sampled_process_peak_mib=round(memory["peak"]/2**20,1) if memory["peak"] else None)
            results.append(result)
        assert [hashlib.sha256(path.read_bytes()).hexdigest() for path in sources] == original_hashes
    payload = json.dumps({"input":"generated translated and exposure-varied 3-frame JPEG burst",
                          "size":[w,h],"peak_process_rss_mib":round(resource.getrusage(resource.RUSAGE_SELF).ru_maxrss/1024,1),
                          "results":results},indent=2)
    if options.output:
        options.output.write_text(payload+"\n")
    else:
        print(payload)


if __name__ == "__main__":
    main()
