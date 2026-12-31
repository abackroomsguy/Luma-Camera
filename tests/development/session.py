"""Run clients against a disposable HTTPS service over a serial-targeted ADB relay."""
from contextlib import ExitStack
import fcntl
from pathlib import Path
import socket
import os
import sqlite3
import subprocess
import sys
import time

root = Path(__file__).resolve().parents[2]
sys.path.insert(0,str(root/"desktop"))
from run import identity
from server import Store

work = Path(sys.argv[1])
serials = sorted(set(sys.argv[2:]))
if len(serials) != 1:
    sys.exit("Pass the serial of one authorized SM-A556B.")
state = work/"state"
state.mkdir(mode=0o700)
store = Store(state)
_, _, pin = identity(state)

def device(serial,*args):
    return subprocess.check_output(["adb","-s",serial,*args],text=True).strip()

with ExitStack() as stack:
    guard = stack.enter_context(open("/tmp/a55-adb.lock","a"))
    fcntl.flock(guard,fcntl.LOCK_EX)
    model = subprocess.check_output(["adb","-s",serials[0],"shell","getprop","ro.product.model"],text=True).strip()
    if model != "SM-A556B":
        sys.exit("Only the authorized SM-A556B is supported for device tests.")
    with socket.socket() as sock:
        sock.bind(("127.0.0.1",0))
        port=sock.getsockname()[1]
    server = subprocess.Popen([sys.executable,str(root/"desktop/run.py"),"serve","--state",str(state),"--port",str(port)],
                              stdout=stack.enter_context((work/"server.log").open("w")),stderr=subprocess.STDOUT)
    def stop():
        server.terminate()
        try: server.wait(10)
        except subprocess.TimeoutExpired: server.kill();server.wait()
    stack.callback(stop)
    for _ in range(120):
        try:
            with socket.create_connection(("127.0.0.1",port),.2): break
        except OSError:
            if server.poll() is not None: raise RuntimeError("Test server exited")
            time.sleep(.25)
    pids={}
    for index,serial in enumerate(serials):
        device(serial,"install","-r",str(work/"test.apk"))
        phone_port=device(serial,"reverse","tcp:0",f"tcp:{port}")
        stack.callback(device,serial,"reverse","--remove",f"tcp:{phone_port}")
        code=store.pair_code()
        device(serial,"shell","am","start","-S","-W","-n","dev.luma.developmentprobe/.Develop",
               "--es","host",f"127.0.0.1:{phone_port}","--es","pin",pin,"--es","code",code,"--ez","guided",str(os.environ.get("TEST_GUIDED")=="1").lower(),"--ez","raw",str(os.environ.get("TEST_DNG")=="1").lower())
        pids[serial]=device(serial,"shell","pidof","dev.luma.developmentprobe")
        for _ in range(80):
            with store.open() as db:
                if db.execute("select count(*) from phones").fetchone()[0]==index+1: break
            time.sleep(.1)
        else: raise RuntimeError("Pairing timeout on "+serial)
    for serial,pid in pids.items():
        for _ in range(120):
            log=device(serial,"exec-out","run-as","dev.luma.developmentprobe","cat","files/test-result.txt")
            if "PASS paired" in log: print(serial,log.split("PASS paired")[-1].strip());break
            if "FAIL " in log: raise RuntimeError(log)
            time.sleep(.5)
        else: raise RuntimeError("No result: "+log)
    with sqlite3.connect(state/"service.sqlite") as db:
        completed=db.execute("select count(*), count(distinct owner) from jobs where status='done'").fetchone()
        assert completed==(len(serials),len(serials)),completed
        print("Completed jobs and distinct authenticated owners",completed)
