"""Authenticated API and processing regression tests on the CPU."""
import io
import json
from pathlib import Path
import tempfile
import time
import unittest

import cv2
import numpy as np
from fastapi.testclient import TestClient
from PIL import Image

from server import Store, create_app


class DesktopTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.home = Path(self.temp.name)
        self.store = Store(self.home)
        self.client = TestClient(create_app(self.home,self.home))
        self.client.__enter__()
        self.headers = self.pair()

    def tearDown(self):
        self.client.__exit__(None,None,None)
        self.temp.cleanup()

    def pair(self):
        code = self.store.pair_code()
        req = self.client.post("/pair", json={"code":code})
        self.assertEqual(req.status_code,200)
        self.assertEqual(self.client.post("/pair",json={"code":code}).status_code,403)
        return {"Authorization":"Bearer "+req.json()["token"]}

    def test_authentication(self):
        self.assertEqual(self.client.post("/jobs").status_code,401)
        self.assertEqual(self.client.head("/ping").status_code,401)
        self.assertEqual(self.client.head("/ping",headers=self.headers).status_code,204)
        code = self.store.pair_code()
        for _ in range(8):
            self.assertEqual(self.client.post("/pair",json={"code":"bad"}).status_code,403)
        self.assertEqual(self.client.post("/pair",json={"code":code}).status_code,403)
        self.assertEqual(self.client.post("/pair",content=b"x"*9000).status_code,413)

    def test_job(self):
        img = np.random.default_rng(42).integers(0,256,(240,360,3),dtype=np.uint8)
        jpg = cv2.imencode(".jpg",img)[1].tobytes()
        fields = {"mode":"OFF","crop":"4","request_id":"reconnect"}
        files = [("frames",("a.jpg",jpg,"image/jpeg"))]
        def submit():
            return self.client.post("/jobs",headers=self.headers,data=fields,files=files)
        response = submit()
        self.assertEqual(response.status_code,200,response.text)
        jid = response.json()["id"]
        self.assertEqual(submit().json()["id"],jid)
        route = f"/jobs/{jid}"
        self.assertEqual(self.client.get(route,headers=self.pair()).status_code,404)
        for _ in range(200):
            state = self.client.get(route,headers=self.headers).json()
            if state["status"] in ("done","failed"):
                break
            time.sleep(.02)
        self.assertEqual(state["status"],"done",state)
        out = self.client.get(route+"/result",headers=self.headers)
        self.assertEqual(out.status_code,200)
        with Image.open(io.BytesIO(out.content)) as entry:
            self.assertEqual(entry.size,(360,240))
            self.assertEqual(json.loads(entry.getexif()[270])["digital_crop"],4)
        self.assertEqual(self.client.delete(route,headers=self.headers).json()["status"],"done")

    def test_cancel(self):
        # Hold the single worker behind a gate so cancellation is deterministic.
        from unittest.mock import patch
        from threading import Event
        entered, release = Event(),Event()
        def paused(*args,mark,**kwargs):
            entered.set()
            release.wait(5)
            mark(10,"Checking cancellation")
        with patch("server.Restorer.process",paused):
            jid = self.client.post("/jobs",headers=self.headers,data={"mode":"OFF"},
                files={"frames":("a.jpg",b"input","image/jpeg")}).json()["id"]
            self.assertTrue(entered.wait(2))
            route = "/jobs/"+jid
            self.assertEqual(self.client.delete(route,headers=self.headers).json()["status"],"cancelled")
            release.set()
            self.assertEqual(self.client.get(route+"/result",headers=self.headers).status_code,409)

    def test_resume_after_reconnect(self):
        image = np.random.default_rng(16).integers(0, 256, (700, 900, 3), dtype=np.uint8)
        jpg = cv2.imencode(".jpg", image)[1].tobytes()
        self.assertGreater(len(jpg), 512 << 10)
        spec = {"sizes":[len(jpg)], "request_id":"staged", "mode":"OFF", "crop":2}
        def begin():
            return self.client.post("/transfers", headers=self.headers,json=spec).raise_for_status().json()["id"]
        jid = begin()
        self.assertEqual(begin(),jid)
        route = f"/transfers/{jid}"
        self.assertEqual(self.client.get(route,headers=self.pair()).status_code,404)
        def put(start, data):
            return self.client.put(route+"/0",params={"offset":start},headers=self.headers,content=data)
        self.assertEqual(put(0,jpg).status_code,413)
        self.assertEqual(put(0,jpg[:200000]).json()["offset"],200000)
        self.assertEqual(put(0,jpg[:200000]).status_code,409)
        # Reopen the app from the same directory as a desktop reboot would.
        self.client.__exit__(None,None,None)
        self.client = TestClient(create_app(self.home,self.home))
        self.client.__enter__()
        self.assertEqual(self.client.get(route,headers=self.headers).json()["offsets"],[200000])
        self.assertEqual(self.client.post(route+"/finish",headers=self.headers).status_code,409)
        for start in range(200000,len(jpg),200000):
            self.assertEqual(put(start,jpg[start:start+200000]).status_code,200)
        for _ in range(2):
            self.assertEqual(self.client.post(route+"/finish",headers=self.headers).json()["id"],jid)
        for _ in range(100):
            out = self.client.get(f"/jobs/{jid}/result",headers=self.headers)
            if out.status_code==200:
                break
            time.sleep(.03)
        self.assertEqual(out.status_code,200)
        self.assertEqual(Image.open(io.BytesIO(out.content)).size,(900,700))

    def test_restore_completed_upload_for_queued_or_running_job(self):
        import asyncio
        # Simulate the state just after a completed upload and before publication.
        for status in ("queued","running"):
            jid = "recovered-" + status
            folder = self.store.files / jid
            folder.mkdir()
            frame = folder / "source-0.jpg"
            frame.write_bytes(b"fixture")
            options = {"mode":"OFF","crop":1.0,"model_name":"auto"}
            manifest = json.dumps({"sizes":[7],"options":options})
            with self.store.open() as db:
                db.execute("INSERT INTO jobs VALUES (?,?,?, ?,0,'',?,?)",
                           (jid,"local-test",jid,status,manifest,time.time()))
        recovered = asyncio.Queue()
        self.store.restore_queue(recovered)
        self.assertEqual(recovered.qsize(),2)
        while not recovered.empty():
            jid, paths, opts = recovered.get_nowait()
            self.assertEqual(paths[0].read_bytes(),b"fixture")
            self.assertEqual(opts,options)
            self.assertEqual(self.store.get(jid,"local-test")["status"],"queued")

    def test_invalid_images(self):
        self.assertEqual(self.client.post("/jobs",headers=self.headers,data={"crop":"nan"},
            files={"frames":("a.jpg",b"x","image/jpeg")}).status_code,422)

if __name__=="__main__":
    unittest.main()
