"""Private LAN camera processor. Launch with start.sh."""
import asyncio
import contextlib
import hashlib
import hmac
import io
import ipaddress
import json
import logging
import os
import secrets
import shutil
import socket
import sqlite3
import time
from pathlib import Path
from uuid import uuid4

import cv2
import numpy as np
from fastapi import FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, JSONResponse, Response
from PIL import Image
from starlette.datastructures import UploadFile

from pipeline import Restorer
from gpu_lease import claim_gpu
from signature import STYLES

LOG = logging.getLogger("uvicorn.error")
MAX_BODY = 256 << 20
MAX_FRAME = 40 << 20
MAX_DNG = 96 << 20
MAX_JOBS = 12
STILL_TIMEOUT = 600
TTL = 24 * 3600


class Cancelled(Exception):
    pass


def digest(s):
    return hashlib.sha256(s.encode()).hexdigest()


def development_options(style, strength, allowed=STYLES):
    """JSON integers and multipart decimal integers share the same validation."""
    if type(strength) is str and strength.isascii() and strength.isdecimal():
        strength = int(strength)
    if style not in allowed or type(strength) is not int or not 0 <= strength <= 100:
        raise ValueError("Invalid photographic style or strength")
    return {"style":style,"strength":strength}

def transfer_sources(folder, spec):
    suffix = "dng" if spec["options"]["mode"] == "RAW" else "jpg"
    return [folder/f"source-{i}.{suffix}" for i in range(len(spec["sizes"]))]



class Store:
    def __init__(self, path):
        self.home = Path(path)
        self.files = self.home/"jobs"
        self.files.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.db = self.home/"service.sqlite"
        with self.open() as db:
            db.executescript("""
            CREATE TABLE IF NOT EXISTS phones(owner TEXT PRIMARY KEY);
            CREATE TABLE IF NOT EXISTS pairing(pin TEXT, expiry REAL, attempts INTEGER);
            CREATE TABLE IF NOT EXISTS jobs(
                id TEXT PRIMARY KEY, owner TEXT, request_id TEXT, status TEXT, progress INTEGER,
                detail TEXT, metadata TEXT, created REAL, UNIQUE(owner,request_id));
            """)
        self.last = {}

    @contextlib.contextmanager
    def open(self):
        conn = sqlite3.connect(self.db, timeout=15)
        conn.row_factory = sqlite3.Row
        try:
            with conn:
                yield conn
        finally:
            conn.close()

    def pair_code(self):
        pin = f"{secrets.randbelow(100_000_000):08}"
        with self.open() as db:
            db.execute("DELETE FROM pairing")
            db.execute("INSERT INTO pairing VALUES (?,?,0)",(digest(pin),time.time()+300))
        return pin

    def redeem(self, code):
        with self.open() as db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute("SELECT * FROM pairing").fetchone()
            if not row or row["expiry"] < time.time() or row["attempts"]>=8:
                return None
            if not hmac.compare_digest(digest(code),row["pin"]):
                db.execute("UPDATE pairing SET attempts=attempts+1")
                return None
            token = secrets.token_urlsafe(32)
            db.execute("INSERT INTO phones VALUES (?)",(digest(token),))
            db.execute("DELETE FROM pairing")
            return token

    def owner(self, headers):
        scheme, _, token = headers.get("authorization","").partition(" ")
        if scheme.lower() == "bearer" and len(token)<100:
            owner = digest(token)
            with self.open() as db:
                if db.execute("SELECT 1 FROM phones WHERE owner=?",(owner,)).fetchone():
                    return owner
        return None

    def get(self, jid, owner):
        with self.open() as db:
            row = db.execute("SELECT * FROM jobs WHERE id=? AND owner=?",(jid, owner)).fetchone()
        if row is None:
            raise HTTPException(404, "Unknown job")
        return row

    def mark(self, jid, progress, detail):
        progress = int(progress)
        # Re-read cancellation between tiles; throttle writes on large photographs.
        with self.open() as db:
            row = db.execute("SELECT status FROM jobs WHERE id=?", (jid,)).fetchone()
            if row is None or row["status"]=="cancelled":
                raise Cancelled
            if self.last.get(jid) != (progress,detail):
                db.execute("UPDATE jobs SET status='running',progress=?,detail=? WHERE id=? AND status!='cancelled'",
                           (progress,detail,jid))
                self.last[jid] = (progress,detail)

    def expire(self):
        with self.open() as db:
            ids = [r[0] for r in db.execute("SELECT id FROM jobs WHERE created<? AND status NOT IN ('running','queued')",(time.time()-TTL,))]
            for jid in ids:
                shutil.rmtree(self.files/jid,ignore_errors=True)
                db.execute("DELETE FROM jobs WHERE id=?", (jid,))

    def restore_queue(self, queue):
        with self.open() as db:
            rows = db.execute("SELECT id,status,metadata FROM jobs ORDER BY created").fetchall()
            known = {row["id"] for row in rows}
            for row in rows:
                folder = self.files/row["id"]
                if row["status"] == "uploading":
                    continue
                if row["status"] in ("queued","running") and row["metadata"]:
                    spec = json.loads(row["metadata"])
                    paths = transfer_sources(folder,spec)
                    if all(p.is_file() and p.stat().st_size==size for p,size in zip(paths,spec["sizes"])):
                        db.execute("UPDATE jobs SET status='queued',progress=0,detail='Recovered from restart' WHERE id=?",(row["id"],))
                        queue.put_nowait((row["id"],paths,spec["options"]))
                        continue
                if row["status"] in ("queued","running"):
                    db.execute("UPDATE jobs SET status='failed',detail='Desktop restarted during incomplete upload' WHERE id=?",(row["id"],))
                for path in folder.glob("source-*.*"):
                    path.unlink(missing_ok=True)
        for folder in self.files.iterdir():
            if folder.name not in known:
                shutil.rmtree(folder,ignore_errors=True)


class BodyLimit:
    def __init__(self, app):
        self.app = app
        self.slots = asyncio.Semaphore(2)

    async def __call__(self, scope, receive, send):
        if scope["type"]!="http" or scope["method"] not in ("POST", "PUT"):
            return await self.app(scope, receive, send)
        maximum = MAX_BODY if scope["path"] == "/jobs" else (512 << 10 if scope["method"] == "PUT" else 8192)
        if scope["path"] == "/zoom/describe":
            maximum = MAX_FRAME
        total = 0

        async def limited():
            nonlocal total
            try:
                msg = await asyncio.wait_for(receive(), 25)
            except TimeoutError:
                raise HTTPException(408, "Upload timed out")
            total += len(msg.get("body", b""))
            if total>maximum:
                raise HTTPException(413, "Request too large")
            return msg

        if self.slots.locked():
            return await JSONResponse({"detail":"Upload busy"},status_code=429)(scope,receive,send)
        async with self.slots:
            await self.app(scope,limited,send)


def create_app(state, models, host="127.0.0.1", port=8743):
    store = Store(state)
    processor = Restorer(models)
    queue = asyncio.Queue()
    gpu = asyncio.Lock()

    def process(jid, paths, opts):
        directory = store.files/jid
        try:
            store.mark(jid,1,"Opening frames")
            deadline = time.monotonic() + STILL_TIMEOUT

            def mark(progress, detail):
                if time.monotonic() >= deadline:
                    raise TimeoutError("Desktop processing timed out")
                store.mark(jid,progress,detail)

            if opts["mode"] == "RAW":
                from raw_develop import develop_dng
                meta = develop_dng(paths[0],directory/"result.jpg",opts["crop"],opts["style"],
                                   opts["strength"],mark,processor.models)
            elif opts["mode"] in ("OFF","SIGNATURE"):
                meta = processor.process(paths,directory/"result.jpg",**opts,mark=mark)
            else:
                with claim_gpu(lambda: mark(1,"Waiting for GPU")):
                    if opts["mode"]=="GUIDED":
                        from zoom_guide import describe
                        opts = opts.copy()
                        note = opts.pop("guidance","")
                        if note and opts["style"]=="signature":
                            mark(2,"Interpreting your subject description")
                            choice = describe(paths[0],opts["crop"],processor.models,note)
                            suggested = choice.strip().lower().strip(".! ")
                            if suggested in STYLES:
                                opts["style"]=suggested
                    meta = processor.process(paths,directory/"result.jpg",**opts,mark=mark)
            store.mark(jid,99,"Saving result")
            with store.open() as db:
                db.execute("UPDATE jobs SET status='done', progress=100, detail='Ready', metadata=? WHERE id=? AND status!='cancelled'",
                           (json.dumps(meta),jid))
        except Cancelled:
            (directory/"result.jpg").unlink(missing_ok=True)
        except Exception as exc:
            LOG.exception("Processing failed for %s",jid)
            with store.open() as db:
                db.execute("UPDATE jobs SET status='failed', detail=? WHERE id=? AND status!='cancelled'",
                           (str(exc)[:300],jid))
        finally:
            for path in paths:
                path.unlink(missing_ok=True)
            store.last.pop(jid,None)

    async def worker():
        while True:
            try:
                jid, paths, opts = await asyncio.wait_for(queue.get(),300)
            except TimeoutError:
                store.expire()
                continue
            async with gpu:
                await asyncio.to_thread(process,jid,paths,opts)
            queue.task_done()

    @contextlib.asynccontextmanager
    async def lifespan(app):
        store.restore_queue(queue)
        store.expire()
        task = asyncio.create_task(worker())
        mdns = info = None
        if not ipaddress.ip_address(host).is_loopback:
            from zeroconf import ServiceInfo, Zeroconf, IPVersion
            try:
                mdns = Zeroconf(interfaces=[host],ip_version=IPVersion.V4Only)
                kind = "_vivocam._tcp.local."
                info = ServiceInfo(kind,"A55 Camera."+kind, addresses=[socket.inet_aton(host)],
                                   port=port, properties={"tls":"1"}, server="a55-processing.local.")
                await asyncio.to_thread(mdns.register_service,info,allow_name_change=True)
            except Exception:
                LOG.warning("mDNS registration failed. Use the manual IP address.",exc_info=True)
        try:
            yield
        finally:
            task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await task
            if mdns is not None:
                await asyncio.to_thread(mdns.close)

    app = FastAPI(docs_url=None,redoc_url=None,openapi_url=None,lifespan=lifespan)
    app.add_middleware(BodyLimit)

    def auth(req):
        owner = store.owner(req.headers)
        if not owner:
            raise HTTPException(401, "Pair this device")
        return owner

    @app.head("/ping")
    async def ping(req: Request):
        auth(req)
        return Response(status_code=204)

    @app.post("/zoom/describe")
    async def describe_zoom(req: Request, crop: float):
        auth(req)
        if not 1 <= crop <= 200:
            raise HTTPException(422, "Invalid crop")
        if gpu.locked() or not queue.empty():
            raise HTTPException(503, "GPU busy, try again shortly")
        payload = await req.body()

        def run():
            from zoom_guide import describe
            with claim_gpu():
                return describe(io.BytesIO(payload), crop, processor.models)

        async with gpu:
            try:
                caption = await asyncio.to_thread(run)
            except (ValueError, Image.UnidentifiedImageError):
                raise HTTPException(422, "Expected a sensor JPEG")
            except Exception:
                LOG.exception("Zoom description failed")
                raise HTTPException(503, "Check the desktop vision model")
        return {"description": caption}

    @app.post("/pair")
    async def pair(req: Request):
        try:
            code = (await req.json())["code"]
            if not isinstance(code,str):
                raise ValueError
        except (ValueError, KeyError, TypeError):
            raise HTTPException(400,"Expected a pairing code")
        token = store.redeem(code)
        if token is None:
            raise HTTPException(403,"Code expired, incorrect or used")
        return {"token":token}

    @app.post("/jobs")
    async def submit(req: Request):
        owner = auth(req)
        store.expire()
        async with req.form(max_files=8,max_fields=8,max_part_size=2048) as data:
            mode = data.get("mode","NATURAL")
            model = data.get("model","auto")
            if mode not in ("OFF","NATURAL","EXTREME","SIGNATURE") or model not in ("auto","swinir","realesrgan"):
                raise HTTPException(422,"Unknown mode or model")
            if mode=="NATURAL" and model=="realesrgan":
                raise HTTPException(422,"GAN restoration requires EXTREME")
            try:
                crop = float(data.get("crop","1"))
                if not 1<=crop<=200:
                    raise ValueError
            except (TypeError,ValueError):
                raise HTTPException(422,"Invalid digital crop")
            development = {}
            if mode == "SIGNATURE":
                try:
                    if model != "auto":
                        raise ValueError("Use model auto with SIGNATURE")
                    development = development_options(data.get("style","signature"),data.get("strength",100))
                except (TypeError,ValueError) as err:
                    raise HTTPException(422,str(err)) from err
            request_id = data.get("request_id") or None
            if request_id and (not isinstance(request_id,str) or len(request_id)>128):
                raise HTTPException(422,"Invalid request ID")
            frames = data.getlist("frames")
            if not 1<=len(frames)<=8 or any(not isinstance(f,UploadFile) or not f.size or f.size>MAX_FRAME for f in frames):
                raise HTTPException(422,"Supply 1–8 JPEG frames of at most 40 MiB each")
            jid = uuid4().hex
            with store.open() as db:
                db.execute("BEGIN IMMEDIATE")
                previous = db.execute("SELECT id FROM jobs WHERE owner=? AND request_id=?",(owner,request_id)).fetchone()
                if previous:
                    return {"id":previous[0]}
                if db.execute("SELECT count(*) FROM jobs WHERE status IN ('queued','running')").fetchone()[0]>=MAX_JOBS:
                    raise HTTPException(429,"Queue is full")
                if shutil.disk_usage(store.files).free < sum(f.size for f in frames)+(256<<20):
                    raise HTTPException(507,"Insufficient desktop storage")
                db.execute("INSERT INTO jobs VALUES (?,?,?,'queued',0,'Queued',NULL,?)",
                           (jid,owner,request_id,time.time()))
            folder = store.files/jid
            paths = []
            try:
                folder.mkdir(mode=0o700)
                for i,frame in enumerate(frames):
                    path = folder/f"source-{i}.jpg"
                    with path.open("wb") as target:
                        await asyncio.to_thread(shutil.copyfileobj,frame.file,target)
                    paths.append(path)
                opts = dict(mode=mode, crop=crop, model_name=model,
                            deconvolve=data.get("deconvolve")=="1", color=data.get("color")=="1") | development
                spec = json.dumps({"sizes":[f.size for f in frames],"options":opts})
                with store.open() as db:
                    db.execute("UPDATE jobs SET metadata=? WHERE id=?",(spec,jid))
                queue.put_nowait((jid,paths,opts))
            except BaseException:
                shutil.rmtree(folder,ignore_errors=True)
                with store.open() as db:
                    db.execute("DELETE FROM jobs WHERE id=?",(jid,))
                raise
            return {"id":jid}

    # Stage full camera frames in bounded, restartable writes on unreliable Wi-Fi.
    # This process is the sole writer (server.lock), and all changes after reading
    # a request body run without yielding to another coroutine.
    @app.post("/transfers")
    async def begin_upload(req: Request):
        owner = auth(req)
        store.expire()
        try:
            manifest = await req.json()
            rid = manifest["request_id"]
            sizes = manifest["sizes"]
            mode = manifest["mode"]
            model = manifest.get("model", "auto")
            crop = float(manifest["crop"])
            if not isinstance(rid,str) or not 1 <= len(rid) <= 128:
                raise ValueError
            if (not isinstance(sizes,list) or not 1 <= len(sizes) <= 8 or
                any(type(n) is not int or not 0 < n <= (MAX_DNG if mode == "RAW" else MAX_FRAME) for n in sizes) or sum(sizes) > MAX_BODY):
                raise ValueError
            if not 1 <= crop <= 200 or mode not in ("OFF","NATURAL","EXTREME","SIGNATURE","RAW","GUIDED") or model not in ("auto","swinir","realesrgan"):
                raise ValueError
            if mode == "NATURAL" and model == "realesrgan":
                raise ValueError
            development = {}
            if mode == "GUIDED":
                if model != "swinir":
                    raise ValueError
                development = development_options(manifest.get("style"),manifest.get("strength",85))
                note = manifest.get("guidance","")
                if not isinstance(note,str) or len(note)>320:
                    raise ValueError
                development["guidance"]=note.strip()
            elif mode == "RAW":
                if model != "auto" or len(sizes) != 1:
                    raise ValueError
                development = development_options(manifest.get("style","natural"),manifest.get("strength",65),
                                                  ("natural","neutral","signature","vivid"))
            elif mode == "SIGNATURE":
                if model != "auto":
                    raise ValueError
                development = development_options(manifest.get("style","signature"),manifest.get("strength",100))
        except (ValueError,TypeError,KeyError):
            raise HTTPException(422,"Invalid transfer manifest")
        options = dict(mode=mode, crop=crop, model_name=model) | development
        spec = json.dumps(dict(sizes=sizes,options=options))
        with store.open() as db:
            db.execute("BEGIN IMMEDIATE")
            old = db.execute("SELECT * FROM jobs WHERE owner=? AND request_id=?", (owner,rid)).fetchone()
            if old:
                if old["status"] == "uploading" and old["metadata"] != spec:
                    raise HTTPException(409,"Transfer parameters changed")
                return {"id":old["id"]}
            if db.execute("SELECT count(*) FROM jobs WHERE status IN ('uploading','running','queued')").fetchone()[0] >= MAX_JOBS:
                raise HTTPException(429,"Queue is full")
            if shutil.disk_usage(store.files).free < sum(sizes)+(256<<20):
                raise HTTPException(507,"Insufficient desktop storage")
            jid = uuid4().hex
            (store.files/jid).mkdir(mode=0o700)
            db.execute("INSERT INTO jobs VALUES (?,?,?,'uploading',0,'Receiving originals',?,?)",
                       (jid,owner,rid,spec,time.time()))
        return {"id":jid}

    def counts(jid, spec):
        paths = transfer_sources(store.files/jid,spec)
        return paths, [p.stat().st_size if p.exists() else 0 for p in paths]

    @app.get("/transfers/{jid}")
    async def upload_progress(jid: str, req: Request):
        row = store.get(jid,auth(req))
        if row["status"] != "uploading":
            return {"status":row["status"]}
        spec = json.loads(row["metadata"])
        return {"status":"uploading","offsets":counts(jid,spec)[1]}

    @app.put("/transfers/{jid}/{frame}")
    async def put_chunk(jid: str, frame: int, offset: int, req: Request):
        owner = auth(req)
        store.get(jid,owner)
        data = await req.body()
        row = store.get(jid,owner)
        if row["status"] != "uploading":
            raise HTTPException(409,"Transfer closed")
        spec = json.loads(row["metadata"])
        sizes = spec["sizes"]
        if not 0 <= frame < len(sizes) or not data or not 0 <= offset < sizes[frame] or offset+len(data)>sizes[frame]:
            raise HTTPException(422,"Invalid frame range")
        paths, offsets = counts(jid,spec)
        if offsets[frame] != offset:
            raise HTTPException(409,"Resume from the acknowledged byte offset")
        with paths[frame].open("ab") as target:
            target.write(data)
        return {"offset":offset+len(data)}

    @app.post("/transfers/{jid}/finish")
    async def finish_upload(jid: str, req: Request):
        row = store.get(jid,auth(req))
        if row["status"] == "uploading":
            spec = json.loads(row["metadata"])
            paths, offsets = counts(jid,spec)
            if offsets != spec["sizes"]:
                raise HTTPException(409,"Frames incomplete")
            with store.open() as db:
                db.execute("UPDATE jobs SET status='queued', detail='Queued' WHERE id=?",(jid,))
            queue.put_nowait((jid,paths,spec["options"]))
        return {"id":jid}

    @app.get("/jobs/{jid}")
    async def status(jid: str, req: Request):
        row = store.get(jid,auth(req))
        return {key:row[key] for key in ("id","status","progress","detail")} | {
            "metadata": json.loads(row["metadata"]) if row["status"] == "done" else None}

    @app.delete("/jobs/{jid}")
    async def cancel(jid: str, req: Request):
        owner = auth(req)
        original = store.get(jid,owner)
        with store.open() as db:
            db.execute("UPDATE jobs SET status='cancelled', detail='Cancelled' WHERE id=? AND owner=? AND status IN ('uploading','queued','running')",(jid,owner))
        if original["status"]=="uploading":
            shutil.rmtree(store.files/jid,ignore_errors=True)
        return {"status":store.get(jid,owner)["status"]}

    @app.get("/jobs/{jid}/result")
    async def result(jid: str, req: Request):
        row = store.get(jid,auth(req))
        if row["status"]!="done":
            raise HTTPException(409,row["status"])
        return FileResponse(store.files/jid/"result.jpg",media_type="image/jpeg",
                            filename=f"A55-{json.loads(row['metadata'])['mode']}-{jid}.jpg")

    preview_slots = asyncio.Semaphore(1)
    @app.websocket("/preview")
    async def preview(ws: WebSocket):
        if not store.owner(ws.headers) or preview_slots.locked():
            await ws.close(code=1008)
            return
        try:
            quality = min(95,max(40,int(ws.query_params.get("quality","80"))))
            width = min(1280,max(128,int(ws.query_params.get("width","480"))))
            model = ws.query_params.get("model","swinir")
            if model not in ("swinir","realesrgan"):
                raise ValueError
        except ValueError:
            await ws.close(code=1008)
            return
        await ws.accept()
        latest = asyncio.Queue(maxsize=1)
        previous = None
        def enhance(packet):
            nonlocal previous
            from io import BytesIO
            with Image.open(BytesIO(packet)) as head:
                if head.format!="JPEG" or head.width*head.height>2_100_000:
                    raise ValueError("Invalid preview JPEG")
            inp = cv2.imdecode(np.frombuffer(packet,np.uint8),cv2.IMREAD_COLOR)
            scale = min(1.,width/max(inp.shape[:2]))
            small = cv2.resize(inp,(max(1,round(inp.shape[1]*scale)),max(1,round(inp.shape[0]*scale))),interpolation=cv2.INTER_AREA)
            start = time.monotonic()
            def wait_for_preview_gpu():
                if time.monotonic() - start > 1:
                    raise TimeoutError("GPU is busy")
            with claim_gpu(wait_for_preview_gpu):
                inference_start = time.monotonic()
                out = processor.neural(small,model,lambda *_:None)
            start = inference_start
            inference_ms = (time.monotonic()-start)*1000
            if previous is not None and previous.shape==out.shape:
                delta = cv2.cvtColor(cv2.absdiff(out,previous),cv2.COLOR_BGR2GRAY)
                stable = delta<6
                out[stable] = cv2.addWeighted(out,.8,previous,.2,0)[stable]
            previous = out
            ok, jpg = cv2.imencode(".jpg",out,[cv2.IMWRITE_JPEG_QUALITY, quality])
            if not ok:
                raise ValueError("Encoding failed")
            stats = {"inference_ms":round(inference_ms,1),"model":model,
                     "generative":model=="realesrgan"}
            with contextlib.suppress(Exception):
                import torch
                stats["gpu_utilization"] = torch.cuda.utilization()
            return jpg.tobytes(),stats
        async def read():
            try:
                while True:
                    data = await ws.receive_bytes()
                    if len(data)>2<<20:
                        break
                    if latest.full():
                        latest.get_nowait()
                    latest.put_nowait(data)
            except (WebSocketDisconnect,RuntimeError):
                pass
            finally:
                if latest.full():
                    latest.get_nowait()
                latest.put_nowait(None)
        async with preview_slots:
            reader = asyncio.create_task(read())
            try:
                while (packet:=await latest.get()) is not None:
                    if not store.owner(ws.headers):
                        await ws.close(code=1008,reason="Pairing expired")
                        return
                    if gpu.locked() or not queue.empty():
                        await ws.close(code=1013,reason="Still processing has priority")
                        return
                    async with gpu:
                        jpg, stats = await asyncio.to_thread(enhance,packet)
                    if ws.query_params.get("metrics")=="1":
                        await ws.send_json(stats)
                    await ws.send_bytes(jpg)
            except WebSocketDisconnect:
                pass
            except Exception as exc:
                LOG.warning("Preview stopped: %s",exc)
                with contextlib.suppress(RuntimeError,WebSocketDisconnect):
                    await ws.close(code=1011,reason="Preview unavailable")
            finally:
                reader.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await reader
    return app
