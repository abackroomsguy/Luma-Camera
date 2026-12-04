"""Generate an uncompressed calibrated DNG, evaluate linear demosaicing against known RGB."""
import argparse
import hashlib
import json
from pathlib import Path
import tempfile
import time

import cv2
import numpy as np
import rawpy
import tifffile
from PIL import Image

# XYZ(D65) to linear sRGB; the generated camera primaries equal sRGB.
XYZ_TO_CAM = np.array([[3.2404542,-1.5371385,-0.4985314],
                       [-0.9692660,1.8760108,0.0415560],
                       [0.0556434,-0.2040259,1.0572252]])


def write_chart(path, width=1024, height=768, gain_map=False):
    yy,xx=np.mgrid[:height,:width].astype(np.float32)
    y,x=yy/height,xx/width
    lum=.06+.42*x+.17*y
    stripe=(y>.30)&(y<.56)
    lum+=stripe*(.12*np.sin(xx*(.07+x*.8)+yy*.27))
    rgb=np.stack([lum+.12*(1-x),lum+.06*x,lum+.12*y],axis=-1)
    rgb += ((y>.62)&(y<.8))[:,:,None]*(((xx+yy*.43)%26<13)[:,:,None]-.5)*.24
    ink=np.zeros((height,width),np.uint8)
    cv2.putText(ink,"LUMA 123",(int(width*.06),int(height*.22)),cv2.FONT_HERSHEY_SIMPLEX,
                max(.5,width/600),255,max(1,width//410),cv2.LINE_AA)
    ink=ink[:,:,None]/255.
    rgb=(rgb*(1-ink)+ink*np.float32([.80,.72,.56])).astype(np.float32)
    rgb=np.clip(rgb,0,1)
    # Quasimonochromatic geometric detail stays distinguishable from color ramps.
    mosaic=np.empty((height,width),np.float32)
    for row,col,channel in [(0,0,0),(0,1,1),(1,0,1),(1,1,2)]:
        mosaic[row::2,col::2]=rgb[row::2,col::2,channel]
    scale=4095-64
    tags=[(50706,'B',4,(1,4,0,0),False),(50707,'B',4,(1,1,0,0),False),
          (50708,'s',0,'Luma synthetic sRGB sensor',False),(271,'s',0,'Luma test',False),
          (272,'s',0,'Reference mosaic',False),(33421,'H',2,(2,2),False),
          (33422,'B',4,(0,1,1,2),False),(50714,'H',1,64,False),
          (50717,'I',1,4095,False),(50778,'H',1,21,False),
          (50721,'2i',9,tuple(v for n in XYZ_TO_CAM.flat for v in (int(round(n*100000)),100000)),False),
          (50728,'2I',3,(1,1,1,1,1,1),False)]
    if gain_map:
        import struct
        # A calibrated falloff in horizontal direction. Sensor samples have reciprocal rolloff.
        ramp=1+np.clip((xx+.5)/width,0,1)*.5
        mosaic/=ramp
        details=struct.pack('>10I4dI4f',0,0,height,width,0,1,1,1,2,2,1.,1.,0.,0.,1,1.,1.5,1.,1.5)
        blob=struct.pack('>5I',1,9,0x01030000,0,len(details))+details
        tags.append((51009,'B',len(blob),blob,False))
    tifffile.imwrite(path,np.rint(mosaic*scale+64).astype(np.uint16),photometric=32803,
                     extratags=tags,metadata=None)
    return rgb


if __name__=="__main__":
    from raw_develop import develop_dng,decode_linear
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out",type=Path,required=True)
    parser.add_argument("--comparison",type=Path,required=True)
    args=parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        path=Path(tmp)/"source.dng"
        truth=write_chart(path)
        original=hashlib.sha256(path.read_bytes()).hexdigest()
        comparison=[truth]
        metrics={}
        for alg in ("LINEAR","AHD","DCB"):
            times=[]
            for _ in range(4):
                t=time.monotonic()
                frame,_,_=decode_linear(path,getattr(rawpy.DemosaicAlgorithm,alg),lambda *_:None)
                times.append((time.monotonic()-t)*1000)
            prediction=frame.astype(np.float32)/65535
            err=prediction[8:-8,8:-8]-truth[8:-8,8:-8]
            metrics[alg]={"cold_ms":round(times[0],2),"median_warm_ms":round(float(np.median(times[1:])),2),
                          "psnr_linear_rgb_db":round(float(-10*np.log10(np.mean(err**2))),3),
                          "mae_linear_rgb":float(np.abs(err).mean())}
            comparison.append(prediction)
        t=time.monotonic()
        result=develop_dng(path,Path(tmp)/"result.jpg",1,"natural",65,lambda *_:None,None)
        assert original==hashlib.sha256(path.read_bytes()).hexdigest()
        # Same central texture region, exact size to compare the actual sampled detail.
        tiles=[]
        for title,view in zip(("Linear ground truth","Bilinear","AHD","DCB"),comparison):
            patch=np.rint(np.clip(view[240:455,360:600],0,1)**(1/2.2)*255).astype(np.uint8)
            tile=np.pad(patch,((29,0),(0,0),(0,0)),constant_values=27)
            cv2.putText(tile,title,(9,20),cv2.FONT_HERSHEY_SIMPLEX,.51,(235,235,235),1,cv2.LINE_AA)
            tiles.append(tile)
        Image.fromarray(np.hstack(tiles)).save(args.comparison)
        report={"fixture":"Noiseless calibrated synthetic Bayer DNG. Linear RGB reference at pixel centers.",
                "dimensions":[1024,768],"libraw_version":list(rawpy.libraw_version),"rawpy_version":rawpy.__version__,
                "demosaic":metrics,"original_sha256":original,"result":result}
        args.out.write_text(json.dumps(report,indent=2)+"\n")
        print(json.dumps(report,indent=2))
