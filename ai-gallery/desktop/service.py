"""Authenticated local HTTPS image restoration queue."""

import argparse
import asyncio
import contextlib
import fcntl
import hmac
import ipaddress
import json
import os
import secrets
import shutil
import socket
import logging
from collections import deque
from threading import Lock
import time
import uuid
from pathlib import Path
from fastapi import FastAPI, Request, HTTPException, WebSocket
from fastapi.responses import FileResponse
from PIL import Image
import uvicorn
from zeroconf import Zeroconf, ServiceInfo
from pairing import Store, BodyLimit, Cancelled, identity
from processing import process
from models import capabilities
from shared_luma import shared_module, validate_development

DEFAULTS = dict(
    vram_budget_gib=8,
    tile_size=192,
    tile_overlap=24,
    precision="auto",
    cache_model=False,
    queue_limit=24,
    default_model="opencv",
    output_directory="",
    public_endpoint="",
)


def config(store):
    path = store.home / "config.json"
    return DEFAULTS | (json.loads(path.read_text()) if path.exists() else {})


def available():
    modes = {
        "opencv": {"name": "Natural · OpenCV", "scales": [1], "controls": []},
        "fusion": {
            "name": "Multi-frame fusion",
            "scales": [1, 2],
            "controls": ["scale"],
        },
        **capabilities(),
    }
    if shared_module("signature") is not None:
        modes["signature"] = {
            "name": "Luma Signature",
            "scales": [1],
            "controls": ["style", "strength"],
        }
    return modes


def app_for(home, host, port, admin):
    store = Store(home)
    last_seen = {}
    queue = asyncio.Queue()
    timing = {}
    activity = deque(maxlen=160)
    state_lock = Lock()

    def event(message):
        with state_lock:
            activity.appendleft({"time": time.time(), "message": message})
        logging.getLogger("uvicorn.error").info("%s", message)

    def auth(req):
        who = store.owner(req.headers)
        if not who:
            raise HTTPException(401, "Pair this device")
        with state_lock:
            last_seen[who] = (
                time.time(),
                req.headers.get("x-device-name", "Paired client")[:70],
            )
        return who

    def admin_only(req):
        if not hmac.compare_digest(
            req.headers.get("authorization", ""), "Bearer " + admin
        ):
            raise HTTPException(403, "Dashboard key required")

    def run_job(jid):
        with store.open() as db:
            row = db.execute("SELECT * FROM jobs WHERE id=?", (jid,)).fetchone()
        folder = store.files / jid
        if row["status"] == "cancelled":
            for path in folder.glob("source-*.bin"):
                path.unlink(missing_ok=True)
            return
        with state_lock:
            timing[jid] = time.monotonic()

        opts = json.loads(row["metadata"])
        previous = None

        def mark(p, stage):
            nonlocal previous
            store.mark(jid, min(99, max(1, int(100 * p))), stage)
            if stage != previous:
                event(f"{jid[:8]} · {stage}")
                previous = stage

        try:
            lease = shared_module("gpu_lease") if opts["model"] not in ("opencv", "fusion", "signature") else None
            if lease is None:
                process(folder, opts, mark)
            else:
                mark(.01, "Waiting for GPU")
                with lease.claim_gpu(lambda: mark(.01, "Waiting for GPU")):
                    process(folder, opts | {"cache_model": False}, mark)
            mark(0.99, "Publishing")
            with store.open() as db:
                db.execute("BEGIN IMMEDIATE")
                if (
                    db.execute("SELECT status FROM jobs WHERE id=?", (jid,)).fetchone()[
                        0
                    ]
                    == "cancelled"
                ):
                    raise Cancelled
                dest = config(store)["output_directory"]
                if dest:
                    out = Path(dest).expanduser() / jid
                    out.mkdir(parents=True, exist_ok=True)
                    for name in ("result.png", "result.json"):
                        shutil.copyfile(folder / name, out / name)
                db.execute(
                    "UPDATE jobs SET status='done',detail='Ready',progress=100 WHERE id=?",
                    (jid,),
                )
        except Cancelled:
            event(f"{jid[:8]} · Cancelled")
        except Exception as exc:
            event(f"{jid[:8]} · {str(exc)[:280]}")
            with store.open() as db:
                db.execute(
                    "UPDATE jobs SET status='failed',detail=? WHERE id=? AND status!='cancelled'",
                    (str(exc)[:500], jid),
                )
        finally:
            for path in folder.glob("source-*.bin"):
                path.unlink(missing_ok=True)
            store.last.pop(jid, None)
            with state_lock:
                timing.pop(jid, None)

    async def worker():
        while True:
            jid = await queue.get()
            try:
                await asyncio.to_thread(run_job, jid)
            finally:
                queue.task_done()

    @contextlib.asynccontextmanager
    async def lifespan(app):
        with store.open() as db:
            for row in db.execute(
                "SELECT id FROM jobs WHERE status IN ('queued','running') ORDER BY created"
            ):
                queue.put_nowait(row[0])
        event("Desktop worker started")
        task = asyncio.create_task(worker())
        z = None
        if not ipaddress.ip_address(host).is_loopback:
            try:
                z = await asyncio.to_thread(Zeroconf, interfaces=[host])
                typ = "_lumagallery._tcp.local."
                await asyncio.to_thread(
                    z.register_service,
                    ServiceInfo(
                        typ,
                        "Luma Studio." + typ,
                        addresses=[socket.inet_aton(host)],
                        port=port,
                        server="luma-studio.local.",
                    ),
                    allow_name_change=True,
                )
            except Exception as exc:
                event(f"Discovery unavailable · {exc}")
        yield
        task.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await task
        if z:
            await asyncio.to_thread(z.close)

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)
    app.add_middleware(BodyLimit)
    from remote import routes

    routes(app, store, queue, auth, available, config)

    @app.head("/session")
    def session(req: Request):
        auth(req)
        from fastapi import Response

        return Response(status_code=204)

    @app.get("/")
    def dashboard():
        return FileResponse(Path(__file__).with_name("dashboard.html"))

    @app.post("/pair")
    async def pair(req: Request):
        data = await req.json()
        token = store.redeem(str(data.get("code", "")))
        if not token:
            raise HTTPException(403, "Invalid or expired code")
        return {"token": token}

    @app.get("/models")
    def models(req: Request):
        auth(req)
        return {
            "models": available(),
            "defaults": {
                k: v for k, v in config(store).items() if k != "output_directory"
            },
        }

    @app.post("/jobs")
    async def submit(req: Request):
        who = auth(req)
        async with req.form(max_files=12, max_fields=3) as form:
            try:
                request = str(uuid.UUID(str(form["request_id"])))
                options = json.loads(form["options"])
                files = form.getlist("images")
                if not 1 <= len(files) <= 12 or len(json.dumps(options)) > 64000:
                    raise ValueError("Invalid input count or settings")
                cfg = config(store)
                settings = {
                    k: cfg[k]
                    for k in (
                        "vram_budget_gib",
                        "tile_size",
                        "tile_overlap",
                        "precision",
                        "cache_model",
                    )
                } | options
                settings["vram_budget_gib"] = cfg["vram_budget_gib"]
                if settings["model"] not in await asyncio.to_thread(available):
                    raise ValueError("Model is unavailable")
                validate_development(settings)
                if settings["model"] != "fusion" and len(files) != 1:
                    raise ValueError("Select one source")
            except (TypeError, KeyError, ValueError) as e:
                raise HTTPException(422, str(e))
            jid = uuid.uuid4().hex
            folder = store.files / jid
            folder.mkdir()
            try:
                with store.open() as db:
                    old = db.execute(
                        "SELECT id FROM jobs WHERE owner=? AND request_id=?",
                        (who, request),
                    ).fetchone()
                    if old:
                        return {"id": old[0]}
                    if (
                        db.execute(
                            "SELECT COUNT(*) FROM jobs WHERE status IN ('queued','running')"
                        ).fetchone()[0]
                        >= cfg["queue_limit"]
                    ):
                        raise HTTPException(429, "Queue full")
                for i, file in enumerate(files):
                    if not hasattr(file, "file"):
                        raise HTTPException(422, "Expected binary upload")
                    with (folder / f"source-{i:02}.bin").open("wb") as target:
                        await asyncio.to_thread(
                            shutil.copyfileobj, file.file, target, 1 << 20
                        )
                with store.open() as db:
                    db.execute("BEGIN IMMEDIATE")
                    if (
                        db.execute(
                            "SELECT COUNT(*) FROM jobs WHERE status IN ('queued','running')"
                        ).fetchone()[0]
                        >= cfg["queue_limit"]
                        and not db.execute(
                            "SELECT 1 FROM jobs WHERE owner=? AND request_id=?",
                            (who, request),
                        ).fetchone()
                    ):
                        raise HTTPException(429, "Queue full")
                    db.execute(
                        "INSERT OR IGNORE INTO jobs VALUES (?,?,?,'queued',0,'Queued',?,?)",
                        (jid, who, request, json.dumps(settings), time.time()),
                    )
                    existing = db.execute(
                        "SELECT id FROM jobs WHERE owner=? AND request_id=?",
                        (who, request),
                    ).fetchone()[0]
                if existing == jid:
                    queue.put_nowait(jid)
                return {"id": existing}
            finally:
                with store.open() as db:
                    keep = db.execute(
                        "SELECT 1 FROM jobs WHERE id=?", (jid,)
                    ).fetchone()
                if not keep:
                    shutil.rmtree(folder)

    def brief(row):
        return {k: row[k] for k in ("id", "status", "progress", "detail", "created")}

    @app.get("/jobs/{jid}")
    def poll(jid: str, req: Request):
        return brief(store.get(jid, auth(req)))

    @app.delete("/jobs/{jid}")
    def cancel(jid: str, req: Request):
        who = auth(req)
        store.get(jid, who)
        with store.open() as db:
            db.execute(
                "UPDATE jobs SET status='cancelled', detail='Cancelled' WHERE id=? AND owner=? AND status IN ('queued','running','uploading')",
                (jid, who),
            )
        return brief(store.get(jid, who))

    @app.delete("/requests/{request_id}")
    def cancel_request(req: Request, request_id: uuid.UUID):
        who = auth(req)
        with store.open() as db:
            db.execute("BEGIN IMMEDIATE")
            partial = db.execute(
                "SELECT id FROM jobs WHERE owner=? AND request_id=? AND status='uploading'",
                (who, str(request_id)),
            ).fetchone()
            db.execute(
                "INSERT OR IGNORE INTO jobs VALUES (?,?,?,'cancelled',0,'Cancelled',?,?)",
                (
                    uuid.uuid4().hex,
                    who,
                    str(request_id),
                    '{"model":"cancelled"}',
                    time.time(),
                ),
            )
            db.execute(
                "UPDATE jobs SET status='cancelled', detail='Cancelled' WHERE owner=? AND request_id=? AND status IN ('queued','running','uploading')",
                (who, str(request_id)),
            )
        if partial:
            shutil.rmtree(store.files / partial[0], ignore_errors=True)
        return {"acknowledged": True}

    @app.websocket("/jobs/{jid}/progress")
    async def stream(ws: WebSocket, jid: str):
        who = store.owner(ws.headers)
        if not who:
            await ws.close(code=1008)
            return
        store.get(jid, who)
        await ws.accept()
        try:
            while True:
                row = brief(store.get(jid, who))
                await ws.send_json(row)
                if row["status"] not in ("queued", "running"):
                    break
                await asyncio.sleep(0.5)
        finally:
            with contextlib.suppress(Exception):
                await ws.close()

    @app.get("/jobs/{jid}/{file}")
    def download(req: Request, jid: str, file: str):
        row = store.get(jid, auth(req))
        if file not in ("result.json", "result.png") or row["status"] != "done":
            raise HTTPException(404)
        return FileResponse(store.files / jid / file)

    @app.get("/studio/models")
    def studio_models(req: Request):
        admin_only(req)
        return available()

    @app.get("/studio/metrics")
    def status(req: Request):
        admin_only(req)
        import psutil

        gpu = None
        try:
            import pynvml as nv

            nv.nvmlInit()
            h = nv.nvmlDeviceGetHandleByIndex(0)
            mem = nv.nvmlDeviceGetMemoryInfo(h)
            gpu = dict(
                name=nv.nvmlDeviceGetName(h),
                utilization=nv.nvmlDeviceGetUtilizationRates(h).gpu,
                used=mem.used,
                total=mem.total,
            )
        except Exception:
            pass
        with store.open() as db:
            jobs = [
                brief(r) | {"model": json.loads(r["metadata"])["model"]}
                for r in db.execute(
                    "SELECT * FROM jobs ORDER BY created DESC LIMIT 100"
                )
            ]
        with state_lock:
            devices = [
                name for seen, name in last_seen.values() if seen > time.time() - 120
            ]
            logs = list(activity)
            running = timing.copy()
        for job in jobs:
            if job["id"] in running:
                job["seconds"] = time.monotonic() - running[job["id"]]
            elif job["status"] == "done":
                try:
                    job["seconds"] = json.loads(
                        (store.files / job["id"] / "result.json").read_text()
                    )["processing_seconds"]
                except (OSError, ValueError, KeyError):
                    pass
        net = psutil.net_io_counters()
        return dict(
            gpu=gpu,
            cpu=psutil.cpu_percent(),
            ram=psutil.virtual_memory().percent,
            network=net.bytes_sent + net.bytes_recv,
            devices=len(devices),
            device_names=devices,
            logs=logs,
            jobs=jobs,
            config=config(store),
        )

    @app.get("/studio/image/{jid}/{name}")
    def preview(req: Request, jid: str, name: str):
        admin_only(req)
        if (
            name not in ("before", "after")
            or len(jid) != 32
            or not all(c in "0123456789abcdef" for c in jid)
        ):
            raise HTTPException(404)
        file = store.files / jid / (name + ".jpg")
        if not file.exists():
            raise HTTPException(404)
        return FileResponse(file)

    @app.post("/studio/config")
    async def update(req: Request):
        admin_only(req)
        v = await req.json()
        try:
            cfg = dict(
                tile_size=int(v["tile_size"]),
                tile_overlap=int(v["tile_overlap"]),
                queue_limit=int(v["queue_limit"]),
                vram_budget_gib=float(v["vram_budget_gib"]),
                precision=v["precision"],
                cache_model=v["cache_model"] is True,
                default_model=v["default_model"],
                output_directory=str(v["output_directory"]).strip(),
                public_endpoint=str(v.get("public_endpoint", "")).strip(),
            )
            if not (
                32 <= cfg["tile_size"] <= 1024
                and 0 <= cfg["tile_overlap"] <= cfg["tile_size"] // 2
                and 1 <= cfg["queue_limit"] <= 64
                and 1 <= cfg["vram_budget_gib"] <= 11
                and cfg["precision"] in ("auto", "fp16", "fp32")
                and cfg["default_model"] in await asyncio.to_thread(available)
            ):
                raise ValueError("Unsupported setting")
            if cfg["public_endpoint"]:
                from urllib.parse import urlsplit

                parsed = urlsplit("//" + cfg["public_endpoint"])
                if (
                    not parsed.hostname
                    or parsed.path
                    or parsed.username
                    or parsed.password
                    or parsed.query
                    or parsed.fragment
                    or not parsed.port
                ):
                    raise ValueError("Public address must be hostname:port")
            if (
                cfg["output_directory"]
                and not Path(cfg["output_directory"]).is_absolute()
            ):
                raise ValueError("Use an absolute output directory")
        except (ValueError, TypeError, KeyError) as e:
            raise HTTPException(422, str(e))
        tmp = store.home / "config.tmp"
        tmp.write_text(json.dumps(cfg))
        tmp.replace(store.home / "config.json")
        return cfg

    return app


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("command", choices=["serve", "pair", "dashboard"])
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", default=8766, type=int)
    p.add_argument(
        "--state", type=Path, default=Path.home() / ".local/state/luma-gallery"
    )
    args = p.parse_args()
    if not any(
        ipaddress.ip_address(args.host) in ipaddress.ip_network(n)
        for n in ("127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")
    ):
        p.error("Use a private LAN or loopback IPv4 address")
    os.umask(0o077)
    args.state.mkdir(parents=True, exist_ok=True)
    cert, key, pin = identity(args.state)
    store = Store(args.state)
    tokenfile = args.state / "dashboard.key"
    with (args.state / "dashboard.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if not tokenfile.exists():
            tokenfile.write_text(secrets.token_urlsafe(32))
    token = tokenfile.read_text()
    if args.command == "pair":
        print(f"Fingerprint {pin}\nOne-use code {store.pair_code()}")
    elif args.command == "dashboard":
        print(f"https://{args.host}:{args.port}/#" + token)
    else:
        with (args.state / "worker.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            uvicorn.run(
                app_for(args.state, args.host, args.port, token),
                host=args.host,
                port=args.port,
                ssl_keyfile=str(key),
                ssl_certfile=str(cert),
                access_log=False,
                proxy_headers=False,
            )
