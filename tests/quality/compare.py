#!/usr/bin/env python3
"""Compare two explicitly supplied, independently captured photographs at matched output scale."""
import argparse
from dataclasses import dataclass
import json
import math
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageOps

@dataclass
class Photo:
    image: np.ndarray
    meta: dict


def read_photo(path):
    with Image.open(path) as src:
        if src.width*src.height > 64_000_000: raise ValueError("Photo exceeds 64 MP comparison budget")
        ex=src.getexif()
        e=ex.get_ifd(34665)
        def number(tag):
            try:
                value=float(e.get(tag,ex.get(tag,0)))
                return value if math.isfinite(value) and value>0 else None
            except (TypeError,ValueError,ZeroDivisionError): return None
        image=ImageOps.exif_transpose(src).convert("RGB")
        image.thumbnail((1600,1600),Image.Resampling.LANCZOS)
        return Photo(np.asarray(image),dict(focal_mm=number(37386),iso=number(34855),seconds=number(33434),
                                           aperture=number(33437),source_pixels=[src.width,src.height]))


def eligible_metadata(a,b):
    if not all(a.get(k) and b.get(k) for k in ("iso","seconds","focal_mm","aperture")):
        return "Missing focal length, ISO, shutter or aperture."
    if abs(math.log2(a["focal_mm"]/b["focal_mm"]))>.06: return "Physical focal lengths differ."
    if abs(math.log2(a["seconds"]/b["seconds"]))>1.: return "Shutter speeds differ by more than one stop."
    if abs(math.log2(a["iso"]/b["iso"]))>1.: return "ISO differs by more than one stop."
    q=lambda m:m["seconds"]*m["iso"]/m["aperture"]**2
    if abs(math.log2(q(a)/q(b)))>.65: return "Nominal exposures differ by more than 0.65 EV."
    return None


def align(a,b):
    g=lambda im:cv2.cvtColor(im,cv2.COLOR_RGB2GRAY)
    x,y=g(a),g(b)
    detector=cv2.ORB_create(2500,fastThreshold=12)
    ka,da=detector.detectAndCompute(x,None)
    kb,db=detector.detectAndCompute(y,None)
    if da is None or db is None: return None,"Insufficient scene texture."
    pairs=cv2.BFMatcher(cv2.NORM_HAMMING).knnMatch(db,da,k=2)
    good=[pair[0] for pair in pairs if len(pair)==2 and pair[0].distance<.74*pair[1].distance]
    if len(good)<24: return None,"Too few consistent scene features."
    src=np.float32([kb[m.queryIdx].pt for m in good])
    dst=np.float32([ka[m.trainIdx].pt for m in good])
    mat,mask=cv2.estimateAffinePartial2D(src,dst,method=cv2.RANSAC,ransacReprojThreshold=2.5)
    if mat is None: return None,"Registration failed."
    keep=mask.ravel()!=0
    inliers=int(keep.sum())
    if inliers<20 or inliers/len(good)<.45: return None,"Inconsistent geometry or scene movement."
    scale=float(math.hypot(*mat[0,:2]))
    rotate=float(math.degrees(math.atan2(mat[1,0],mat[0,0])))
    h,w=a.shape[:2]
    coverage=cv2.contourArea(cv2.convexHull(dst[keep]))/(w*h)
    if not .92<=scale<=1.09 or abs(rotate)>5 or coverage<.13:
        return None,"Framing, rotation or feature coverage differs."
    fit=cv2.transform(src[None,:,:],mat)[0]
    error=np.sqrt(np.sum((fit-dst)**2,axis=1))
    med=float(np.median(error[keep]))
    if med>1.3: return None,"Registration residual is too large."
    target=cv2.warpAffine(b,mat,(w,h),flags=cv2.INTER_LINEAR,borderMode=cv2.BORDER_CONSTANT)
    valid=cv2.warpAffine(np.full(b.shape[:2],255,np.uint8),mat,(w,h),flags=cv2.INTER_NEAREST)>0
    valid=cv2.erode(valid.astype(np.uint8),np.ones((7,7),np.uint8)).astype(bool)
    if valid.mean()<.86: return None,"Shared field of view is too small."
    # Large contiguous disagreements in high-pass structure can indicate local
    # subject movement, parallax, or different focus. Reject the pair in each case.
    p=cv2.GaussianBlur(x.astype(np.float32),(0,0),1.1)
    q=cv2.GaussianBlur(g(target).astype(np.float32),(0,0),1.1)
    p-=cv2.GaussianBlur(p,(0,0),4)
    q-=cv2.GaussianBlur(q,(0,0),4)
    corr=float(np.corrcoef(p[valid],q[valid])[0,1])
    if not np.isfinite(corr) or corr<.78: return None,"Registered local structures disagree."
    local=[]
    for row in range(4):
        for col in range(4):
            region=np.s_[row*h//4:(row+1)*h//4,col*w//4:(col+1)*w//4]
            mask=valid[region]
            if mask.mean()<.85: continue
            lhs,rhs=p[region][mask],q[region][mask]
            if min(np.std(lhs),np.std(rhs))<2.8: continue
            local.append(float(np.corrcoef(lhs,rhs)[0,1]))
    if len(local)<4 or min(local)<.50 or np.median(local)<.78:
        return None,"Local subject movement or incompatible texture."
    return (target,valid,dict(inliers=inliers,matches=len(good),scale=scale,rotation_deg=rotate,
                              median_reprojection_px=med,overlap=float(valid.mean()),structure_correlation=corr,minimum_textured_tile_correlation=min(local))),None


def compare(first,second,crops=None):
    a=first.image
    out=dict(reference=first.meta,candidate=second.meta,comparison="declined")
    reason=eligible_metadata(first.meta,second.meta)
    if reason: return out|dict(reason=reason)
    if abs(math.log((a.shape[1]/a.shape[0])/(second.image.shape[1]/second.image.shape[0])))>.045:
        return out|dict(reason="Upright aspect ratios differ.")
    result,reason=align(a,second.image)
    if reason: return out|dict(reason=reason)
    b,valid,reg=result
    ga=cv2.cvtColor(a,cv2.COLOR_RGB2GRAY).astype(np.float32)
    gb=cv2.cvtColor(b,cv2.COLOR_RGB2GRAY).astype(np.float32)
    smooth=cv2.GaussianBlur(ga,(0,0),2)
    magnitude=cv2.magnitude(cv2.Sobel(smooth,cv2.CV_32F,1,0),cv2.Sobel(smooth,cv2.CV_32F,0,1))
    flat=valid&(ga>28)&(ga<215)&(magnitude<5)
    edge=valid&(magnitude>50)
    def metrics(im,gray):
        residual=gray-cv2.GaussianBlur(gray,(0,0),.9)
        noise=float(np.median(np.abs(residual[flat]-np.median(residual[flat])))*1.4826) if flat.sum()>100 else None
        detail=cv2.magnitude(cv2.Sobel(gray,cv2.CV_32F,1,0),cv2.Sobel(gray,cv2.CV_32F,0,1))
        return dict(clipped_channel_pixels_pct=float(np.mean(im[valid].max(axis=1)>=254)*100),
                    near_black_luma_pct=float(np.mean(gray[valid]<=3)*100),flat_residual_MAD=noise,
                    edge_gradient_median=float(np.median(detail[edge])) if edge.sum()>100 else None)
    if crops:
        # A fixed centered crop is reproducible and both images use the same transformed region.
        h,w=ga.shape
        span=max(12,min(480,w//2,h//2))
        yy=(h-span)//2;xx=(w-span)//2
        if valid[yy:yy+span,xx:xx+span].all():
            Image.fromarray(np.hstack([a[yy:yy+span,xx:xx+span],b[yy:yy+span,xx:xx+span]])).save(crops)
    return out|dict(comparison="accepted",sampled_size=[a.shape[1],a.shape[0]],registration=reg,
                    flat_pixels=int(flat.sum()),edge_pixels=int(edge.sum()),stock=metrics(a,ga),luma_registered=metrics(b,gb))


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reference",type=Path)
    parser.add_argument("candidate",type=Path)
    parser.add_argument("--out",type=Path,required=True)
    parser.add_argument("--crops",type=Path,help="Explicit destination for a shared aligned image crop")
    args=parser.parse_args()
    args.out.write_text(json.dumps(compare(read_photo(args.reference),read_photo(args.candidate),args.crops),indent=2)+"\n")
