"""Decode the actual AVC stream and measure roll, orientation, scale and coverage."""
import sys
import cv2
import numpy as np

reader = cv2.VideoCapture(sys.argv[1])
angles, diameters = [], []
while True:
    ok, frame = reader.read()
    if not ok:
        break
    gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
    assert gray.shape == (720,1280)
    for x in (0,-12):
        for y in (0,-12):
            assert gray[y:y+12 or None,x:x+12 or None].min() > 200, "Exposed corner"
    y, x = np.where(gray[280:440,:] < 80)
    assert len(y)>20000
    slope, offset = np.polyfit(x,y+280,1)
    angles.append(np.degrees(np.arctan(slope)))
    assert abs(offset-360)<4 and abs(angles[-1])<.5, "Line moved"
    y, x = np.where(gray[:280,:] < 80)
    assert len(y)>2000 and abs(x.mean()-640)<4, "Missing upright marker"
    diameters.append(int(x.max()-x.min()+1))
reader.release()
assert len(angles)>=60 and max(diameters)-min(diameters)<=4
print(f"PASS {len(angles)} frames, maximum absolute tilt {max(map(abs,angles)):.3f} degrees, marker width {min(diameters)}–{max(diameters)} px, upright, no exposed corners")
