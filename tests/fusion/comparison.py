"""Render matched crops from FusionBench's generated PPM output with Pillow."""
from pathlib import Path
import sys
from PIL import Image, ImageDraw, ImageFont

source, output = map(Path, sys.argv[1:])
font_dir = Path("/usr/share/fonts/TTF")
def font(size):
    try:
        return ImageFont.truetype(str(font_dir/"DejaVuSans.ttf"),size)
    except OSError:
        return ImageFont.load_default(size=size)

rows = [
    ("Temporal fusion", [
        ("fusion-reference","Reference exposure"), ("fusion-naive","Aligned mean"),
        ("fusion-result","Luma fusion"), ("fusion-truth","Known target")
    ],(15,107,110,175)),
    ("Subpixel reconstruction", [
        ("sr-interpolation","Bilinear interpolation"), ("sr-result","Luma reconstruction"),
        ("sr-truth","Known target")
    ],(272,50,400,142)),
]
canvas=Image.new("RGB",(4*258+20,550),"#ffffff")
draw=ImageDraw.Draw(canvas)
for index,(title,tiles,box) in enumerate(rows):
    y=12+index*268
    draw.text((12,y),title,fill="#101010",font=font(23))
    for j,(filename,label) in enumerate(tiles):
        im=Image.open(source/(filename+".ppm")).crop(box)
        im=im.resize((240,172),Image.Resampling.NEAREST)
        x=12+j*258
        canvas.paste(im,(x,y+40))
        draw.text((x,y+216),label,fill="#161616",font=font(16))
canvas.save(output,optimize=True)
