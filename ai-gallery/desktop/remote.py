"""Owner-scoped photo streaming and resumable binary transfers."""

import asyncio
import contextlib
import json
import os
import shutil
import time
import uuid
from fastapi import HTTPException, Request
from fastapi.responses import FileResponse
from PIL import Image
from shared_luma import validate_development

CHUNK = 1 << 20
MAX_UPLOAD = 1 << 30


def routes(app, store, queue, auth, available, config):
    def describe(row):
        folder = store.files / row["id"]
        sizes = json.loads(row["metadata"]).get("_sizes", [])
        offsets = []
        if row["status"] == "uploading":
            for i in range(len(sizes)):
                path = folder / f"source-{i:02}.bin"
                offsets.append(path.stat().st_size if path.exists() else 0)
        return {
            "id": row["id"],
            "status": row["status"],
            "offsets": offsets,
            "chunk_size": CHUNK,
        }

    @app.post("/uploads")
    async def begin(req: Request):
        who = auth(req)
        data = await req.json()
        try:
            request_id = str(uuid.UUID(str(data["request_id"])))
            sizes = data["sizes"]
            options = data["options"]
            if (
                not isinstance(options, dict)
                or not isinstance(sizes, list)
                or not 1 <= len(sizes) <= 12
                or not all(type(n) is int and n > 0 for n in sizes)
                or sum(sizes) > MAX_UPLOAD
            ):
                raise ValueError("Invalid upload lengths")
            with store.open() as db:
                old = db.execute(
                    "SELECT * FROM jobs WHERE owner=? AND request_id=?",
                    (who, request_id),
                ).fetchone()
                if old:
                    return describe(old)
            if options["model"] not in await asyncio.to_thread(available):
                raise ValueError("Model unavailable")
            validate_development(options)
            if options["model"] != "fusion" and len(sizes) != 1:
                raise ValueError("Expected one source")
        except (ValueError, TypeError, KeyError) as e:
            raise HTTPException(422, str(e))
        cfg = config(store)
        opts = {
            k: cfg[k]
            for k in (
                "vram_budget_gib",
                "tile_size",
                "tile_overlap",
                "precision",
                "cache_model",
            )
        } | options
        opts.update(_sizes=sizes, vram_budget_gib=cfg["vram_budget_gib"])
        jid = uuid.uuid4().hex
        folder = store.files / jid
        with store.open() as db:
            db.execute("BEGIN IMMEDIATE")
            old = db.execute(
                "SELECT * FROM jobs WHERE owner=? AND request_id=?", (who, request_id)
            ).fetchone()
            if old:
                return describe(old)
            if (
                db.execute(
                    "SELECT COUNT(*) FROM jobs WHERE status IN ('running','queued','uploading')"
                ).fetchone()[0]
                >= cfg["queue_limit"]
            ):
                raise HTTPException(429, "Queue full")
            folder.mkdir(mode=0o700)
            try:
                db.execute(
                    "INSERT INTO jobs VALUES (?,?,?,'uploading',0,'Receiving originals',?,?)",
                    (jid, who, request_id, json.dumps(opts), time.time()),
                )
            except Exception:
                folder.rmdir()
                raise
        return describe(store.get(jid, who))

    @app.get("/uploads/{jid}")
    def offset(req: Request, jid: str):
        return describe(store.get(jid, auth(req)))

    @app.put("/uploads/{jid}/{frame}")
    async def append(req: Request, jid: str, frame: int, offset: int):
        who = auth(req)
        store.get(jid, who)
        data = await req.body()
        if not 0 < len(data) <= CHUNK:
            raise HTTPException(413, "Invalid chunk length")

        def write():
            with store.open() as db:
                db.execute("BEGIN IMMEDIATE")
                row = db.execute(
                    "SELECT * FROM jobs WHERE owner=? AND id=?", (who, jid)
                ).fetchone()
                if row["status"] != "uploading":
                    raise HTTPException(409, "Upload closed")
                sizes = json.loads(row["metadata"])["_sizes"]
                if (
                    not 0 <= frame < len(sizes)
                    or offset < 0
                    or offset + len(data) > sizes[frame]
                ):
                    raise HTTPException(422, "Chunk outside declared frame")
                path = store.files / jid / f"source-{frame:02}.bin"
                with path.open("ab") as output:
                    if output.tell() != offset:
                        raise HTTPException(409, "Refresh upload offsets")
                    output.write(data)
                    output.flush()
                    os.fsync(output.fileno())
                return {"offset": offset + len(data)}

        return await asyncio.to_thread(write)

    @app.post("/uploads/{jid}/finish")
    async def finish(req: Request, jid: str):
        who = auth(req)
        raw = await req.body()
        try:
            checks = json.loads(raw)["hashes"] if raw else []
            if not isinstance(checks, list) or any(
                not isinstance(h, str)
                or len(h) != 64
                or any(c not in "0123456789abcdef" for c in h)
                for h in checks
            ):
                raise ValueError("Invalid source checksums")
        except (ValueError, TypeError, KeyError) as e:
            raise HTTPException(422, str(e))
        with store.open() as db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute(
                "SELECT * FROM jobs WHERE owner=? AND id=?", (who, jid)
            ).fetchone()
            if not row:
                raise HTTPException(404)
            if row["status"] != "uploading":
                return describe(row)
            info = describe(row)
            if info["offsets"] != json.loads(row["metadata"])["_sizes"]:
                raise HTTPException(409, "Incomplete upload")
            options = json.loads(row["metadata"])
            if checks and len(checks) != len(options["_sizes"]):
                raise HTTPException(422, "Source checksum count differs")
            options["_hashes"] = checks
            db.execute(
                "UPDATE jobs SET status='queued',detail='Queued',metadata=? WHERE id=?",
                (json.dumps(options), jid),
            )
        queue.put_nowait(jid)
        return {"id": jid, "status": "queued"}

    @app.get("/library")
    def library(req: Request, before: float = 1e20):
        who = auth(req)
        with store.open() as db:
            rows = db.execute(
                "SELECT id,metadata,created FROM jobs WHERE owner=? AND status='done' AND created<? ORDER BY created DESC LIMIT 61",
                (who, before),
            ).fetchall()

        def info(row):
            spec = json.loads(row["metadata"])
            names = spec.get("source_names") or []
            return {
                "id": row["id"],
                "name": names[0] if names else "Restored photograph",
                "model": spec["model"],
                "created": row["created"],
            }

        return {
            "items": [info(r) for r in rows[:60]],
            "next": rows[59]["created"] if len(rows) > 60 else None,
        }

    @app.get("/library/{jid}/preview")
    def thumbnail(req: Request, jid: str):
        row = store.get(jid, auth(req))
        if row["status"] != "done":
            raise HTTPException(404)
        return FileResponse(
            store.files / jid / "after.jpg",
            media_type="image/jpeg",
            headers={"Cache-Control": "private, max-age=86400"},
        )
