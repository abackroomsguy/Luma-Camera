"""Activate only a labeled shutter/confirmation on the Samsung camera intent UI."""
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

serial,kind=sys.argv[1:]
if serial!="RZCX90L84PH": sys.exit(2)
base=["adb","-s",serial]
xml=subprocess.check_output([*base,"exec-out","uiautomator","dump","/dev/tty"],timeout=8)
start=xml.find(b"<?xml")
end=xml.rfind(b"</hierarchy>")
if start<0 or end<start: sys.exit(1)
tree=ET.fromstring(xml[start:end+len(b"</hierarchy>")])
options={"shutter":{"take picture","take photo","shutter","shutter button","prendre une photo","prendre une image"},
         "confirm":{"ok","done","save","use photo","confirm","terminé","enregistrer"}}[kind]
for node in tree.iter("node"):
    if node.get("package")!="com.sec.android.app.camera": continue
    labels={node.get("text","").lower(),node.get("content-desc","").lower()}
    if not labels.intersection(options): continue
    if kind=="shutter" and any("gallery" in s for s in labels): continue
    left,top,right,bottom=map(int,re.findall(r'\d+',node.get("bounds","")))
    if right<=left or bottom<=top: continue
    resumed=subprocess.check_output([*base,"shell","dumpsys","activity","activities"],text=True)
    top_activity=next((x for x in resumed.splitlines() if "topResumedActivity=" in x),"")
    if "com.sec.android.app.camera/" not in top_activity: sys.exit(1)
    subprocess.run([*base,"shell","input","tap",str((left+right)//2),str((top+bottom)//2)],check=True)
    sys.exit(0)
sys.exit(1)
