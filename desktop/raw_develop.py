"""Sensor-mosaic DNG development. Keep the unpacked source file immutable."""
import json
import struct
import time

import cv2
import numpy as np
from PIL import Image, TiffImagePlugin
import rawpy
import tifffile

from signature import grade, encode_linear

_GAIN_MAP = struct.Struct(">10I4dI")

MAX_RAW_PIXELS = 52_000_000
MAX_RAW_BYTES = 96 << 20
RAW_STYLES = ("natural", "neutral", "signature", "vivid")


def _calibration(source):
    if not 0 < source.stat().st_size <= MAX_RAW_BYTES:
        raise ValueError("DNG exceeds the 96 MiB input budget")
    with tifffile.TiffFile(source) as tif:
        root = tif.pages[0]
        if 50706 not in root.tags:
            raise ValueError("Expected a sensor DNG with DNGVersion")
        pending = [root]
        if root.pages is not None:
            pending.extend(root.pages[:8])
        pending.extend(tif.pages[1:8])
        sensor = next((p for p in pending if p.photometric == 32803),None)
        if (sensor is None or sensor.samplesperpixel != 1 or max(sensor.imagewidth,sensor.imagelength)>16384 or
                sensor.imagewidth*sensor.imagelength > MAX_RAW_PIXELS):
            raise ValueError("Expected a single-plane Bayer DNG of at most 52 megapixels")

        def tag(code, default=None):
            field = sensor.tags.get(code) or root.tags.get(code)
            return field.value if field is not None else default

        ops = {}
        for code in (51008,51009,51022):
            field = sensor.tags.get(code) or root.tags.get(code)
            if field is not None:
                if field.valuebytecount > 8<<20:
                    raise ValueError("DNG correction map exceeds size budget")
                ops[code] = bytes(field.value)
        noise = np.asarray(tag(51041,()),dtype=float).reshape(-1)
        if noise.size not in (2,6) or not np.all(np.isfinite(noise)) or np.any(noise<0):
            noise=np.array([],dtype=float)
        # Camera2 DngCreator stores timing and optical data in the EXIF sub-IFD.
        exif=Image.Exif()
        for code in (271,272,306):
            value=tag(code)
            if isinstance(value,str):
                exif[code]=value[:128]
        exif_data=tag(34665,{})
        if isinstance(exif_data,dict):
            sub={}
            for name,code in (("ExposureTime",33434),("FNumber",33437),("ISOSpeedRatings",34855),
                              ("DateTimeOriginal",36867),("FocalLength",37386)):
                v=exif_data.get(name)
                if isinstance(v,tuple) and len(v)==2 and all(isinstance(n,int) for n in v) and v[1]>0:
                    sub[code]=TiffImagePlugin.IFDRational(*v)
                elif isinstance(v,(str,int,float)):
                    sub[code]=v
            if sub: exif[34665]=sub
        return ops,noise,exif


def _opcodes(data):
    if not data:
        return
    if len(data)<4:
        raise ValueError("Truncated DNG opcode header")
    count,=struct.unpack_from(">I",data)
    if count>128:
        raise ValueError("Too many DNG calibration operations")
    offset=4
    for _ in range(count):
        code,version,flags,length=struct.unpack_from(">4I",data,offset)
        offset+=16
        end=offset+length
        if end>len(data): raise ValueError("Truncated DNG calibration operation")
        if version>0x01070000 and not flags&1:
            raise ValueError("Newer mandatory DNG calibration operation")
        yield code,flags,memoryview(data)[offset:end]
        offset=end
    if offset!=len(data):
        raise ValueError("Unexpected trailing DNG opcode data")


def _gain_map(raw, data):
    # List 2 coordinates refer to the active image. A single-plane Bayer gain map
    # can use row/column pitch 2 to address one color filter of each Bayer cell.
    top,left,bottom,right,plane,nplanes,ystep,xstep,ny,nx,dy,dx,y0,x0,channels=_GAIN_MAP.unpack_from(data)
    image=raw.raw_image_visible
    h,w=image.shape
    if not (0<=top<bottom<=h and 0<=left<right<=w and 0<ystep<=2 and 0<xstep<=2 and
            plane==0 and nplanes==channels==1 and 1<=nx<=1024 and 1<=ny<=1024 and
            len(data)==_GAIN_MAP.size+4*nx*ny and all(np.isfinite([dx,dy,x0,y0])) and dx>0 and dy>0):
        raise ValueError("Unsupported DNG Bayer gain map geometry")
    grid=np.frombuffer(data[_GAIN_MAP.size:],dtype=">f4").astype(np.float32).reshape(ny,nx)
    if not np.all(np.isfinite(grid)) or grid.min()<=0 or grid.max()>32:
        raise ValueError("Invalid DNG shading gains")
    # Bilinear interpolation uses pixel centers and clamps to the tabulated range.
    xp=np.clip(((np.arange(left,right,xstep,dtype=np.float32)+.5)/w-x0)/dx,0,nx-1)
    ix=xp.astype(np.intp)
    sx=xp-ix
    ix2=np.minimum(ix+1,nx-1)
    sx=sx.astype(np.float32)
    cols=np.arange(left,right,xstep)+raw.sizes.left_margin
    # Only two interpolated map rows are live even for very fine calibration grids.
    cache_index=-1
    black=np.asarray(raw.black_level_per_channel,np.float32)
    pattern=raw.raw_pattern
    pedestals=[black[pattern[k,cols%2]] for k in (0,1)]
    for r in range(top,bottom,ystep):
        yp=float(np.clip(((r+.5)/h-y0)/dy,0,ny-1))
        iy=int(yp)
        if cache_index!=iy:
            jy=min(iy+1,ny-1)
            row0=grid[iy,ix]*(1-sx)+grid[iy,ix2]*sx
            row1=grid[jy,ix]*(1-sx)+grid[jy,ix2]*sx
            cache_index=iy
        gains=row0*(1-(yp-iy))+row1*(yp-iy)
        row=image[r,left:right:xstep]
        pedestal=pedestals[(r+raw.sizes.top_margin)%2]
        row[:]=np.clip(np.rint((row.astype(np.float32)-pedestal)*gains+pedestal),0,65535).astype(np.uint16)


def _defects(raw,data):
    if len(data)<12: raise ValueError("Truncated DNG bad-pixel list")
    _,points,rectangles=struct.unpack_from(">3I",data)
    if rectangles or points>32768 or len(data)!=12+points*8:
        raise ValueError("Unsupported DNG bad-pixel map")
    image=raw.raw_image
    h,w=image.shape
    defective={struct.unpack_from(">2I",data,12+i*8) for i in range(points)}
    for y,x in defective:
        if y>=h or x>=w: raise ValueError("Invalid DNG defect coordinate")
        nearby=[image[yy,xx] for yy in (y-2,y,y+2) for xx in (x-2,x,x+2)
                if 0<=yy<h and 0<=xx<w and (yy,xx) not in defective]
        if nearby: image[y,x]=np.median(nearby)
    return len(defective)


def _noise_measurement(raw,profile):
    # DNG NoiseProfile gives variance = slope * normalized_signal + offset.
    if len(profile):
        coefficients=profile.reshape(-1,2)
        return "DNG NoiseProfile",float(np.sqrt(np.median(coefficients[:,0]*.18+coefficients[:,1])))
    # Same-color Laplacian MAD in low-gradient, unclipped green patches.
    # This is image-dependent and is recorded separately from calibrated coefficients.
    mosaic=raw.raw_image_visible
    h,w=mosaic.shape
    row,col=np.argwhere(raw.raw_pattern==1)[0]
    green=mosaic[(row-raw.sizes.top_margin)%2::2,(col-raw.sizes.left_margin)%2::2]
    black=raw.black_level_per_channel[1]
    span=max(1,raw.white_level-black)
    readings=[]
    for y in np.linspace(0,max(0,green.shape[0]-28),6,dtype=int):
        for x in np.linspace(0,max(0,green.shape[1]-28),6,dtype=int):
            tile=(green[y:y+28,x:x+28].astype(np.float32)-black)/span
            if min(tile.shape)<8 or not .03<float(np.median(tile))<.8:
                continue
            smooth=cv2.GaussianBlur(tile,(5,5),1.2)
            grad=float(np.mean(np.abs(np.diff(smooth,axis=0)))+np.mean(np.abs(np.diff(smooth,axis=1))))
            lap=cv2.Laplacian(tile,cv2.CV_32F)[1:-1,1:-1]
            sigma=float(np.median(np.abs(lap-np.median(lap)))/(.67449*np.sqrt(20.0)))
            readings.append((grad,sigma))
    if len(readings)<5:
        return "unavailable",0.
    readings.sort()
    return "low-gradient green patches",float(np.median([s for _,s in readings[:max(5,len(readings)//3)]]))


def decode_linear(source, algorithm, mark, denoise_strength=0):
    ops,noise,exif=_calibration(source)
    raw=rawpy.RawPy()
    try:
        # Validate decoder dimensions before LibRaw allocates its full sensor planes.
        raw.open_file(str(source))
        sz=raw.sizes
        if not (0<sz.raw_width*sz.raw_height<=MAX_RAW_PIXELS and 0<sz.width*sz.height<=MAX_RAW_PIXELS):
            raise ValueError("Unsupported sensor dimensions")
        mark(6,"Unpacking sensor mosaic")
        raw.unpack()
        pattern=raw.raw_pattern
        if pattern is None or pattern.shape!=(2,2) or raw.color_desc[:3]!=b"RGB":
            raise ValueError("This developer supports two-by-two RGB Bayer mosaics")
        maps=defects=0
        skipped=[]
        for stage,blob in ops.items():
            for code,flags,payload in _opcodes(blob):
                if stage==51008 and code==5:
                    defects+=_defects(raw,payload)
                elif stage==51009 and code==9:
                    _gain_map(raw,payload)
                    maps+=1
                elif flags&1:
                    skipped.append([stage,code])
                else:
                    raise ValueError(f"Unsupported mandatory DNG correction {code} at {stage}")
        noise_source,sigma=_noise_measurement(raw,noise)
        fbdd=denoise_strength>0 and sigma*denoise_strength/100>.004
        meta={"noise_measurement":noise_source,"noise_sigma_estimate":round(sigma,6),
              "cfa_denoise":"LibRaw FBDD Light" if fbdd else "off","source_format":"Bayer DNG","black_level":list(raw.black_level_per_channel),
              "white_level":raw.white_level,"as_shot_wb":list(raw.camera_whitebalance),
              "calibrated_gain_maps":maps,"mapped_bad_pixels":defects,"skipped_optional_opcodes":skipped,
              "noise_profile":noise.tolist(),"demosaic":algorithm.name,
              "sensor_dimensions":[sz.raw_width,sz.raw_height]}
        mark(22,"Black correction, white balance and demosaicing")
        frame=raw.postprocess(demosaic_algorithm=algorithm,use_camera_wb=True,output_color=rawpy.ColorSpace.sRGB,
                              output_bps=16,gamma=(1,1),no_auto_bright=True,adjust_maximum_thr=0,
                              fbdd_noise_reduction=(rawpy.FBDDNoiseReductionMode.Light if fbdd else rawpy.FBDDNoiseReductionMode.Off),
                              highlight_mode=rawpy.HighlightMode.Blend)
        return frame,meta,exif
    finally:
        raw.close()


def develop_dng(source,output,crop,style,strength,mark,models):
    start=time.monotonic()
    rgb,meta,exif=decode_linear(source,rawpy.DemosaicAlgorithm.AHD,mark,0 if style=="neutral" else strength)
    h,w=rgb.shape[:2]
    cw,ch=max(1,round(w/crop)),max(1,round(h/crop))
    x,y=(w-cw)//2,(h-ch)//2
    bgr=cv2.cvtColor(rgb[y:y+ch,x:x+cw],cv2.COLOR_RGB2BGR)
    del rgb
    mark(48,"Developing linear sensor color")
    style_id="authentic" if style=="natural" else style
    if style=="neutral" or strength==0:
        if style=="neutral" and strength:
            # A neutral adjustable shoulder gently rolls bright values towards white.
            # A 16-bit-to-sRGB LUT needs no full-frame float copy.
            t=np.linspace(0,1,65536,dtype=np.float32)
            t-=np.maximum(t-.65,0)**2*(strength/100)*.36
            bgr=np.rint(encode_linear(t)*255).astype(np.uint8)[bgr]
        else:
            bgr=np.rint(encode_linear(np.linspace(0,1,65536,dtype=np.float32))*255).astype(np.uint8)[bgr]
        grading={"style":style,"strength":strength}
    else:
        bgr,grading=grade(bgr,style_id,strength,lambda p,d:mark(49+p*.44,d),models,linear16=True)
        grading["style"]=style
    mark(94,"Encoding developed JPEG")
    if (cw,ch)!=(w,h): bgr=cv2.resize(bgr,(w,h),interpolation=cv2.INTER_CUBIC)
    meta.update(grading,mode="RAW",model=None,generative=False,backend="LibRaw CPU / OpenCV",
                frames_received=1,frames_fused=1,digital_crop=crop,width=w,height=h,
                working_color="linear sRGB 16-bit; float32 rendering",output_color="sRGB")
    exif[270]=json.dumps(meta,separators=(",",":"))
    exif[305]="Luma RAW development"
    Image.fromarray(cv2.cvtColor(bgr,cv2.COLOR_BGR2RGB)).save(output,"JPEG",quality=95,exif=exif)
    meta["processing_ms"]=round((time.monotonic()-start)*1000,1)
    return meta
