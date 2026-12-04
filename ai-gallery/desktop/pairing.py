"""Single-use pairing, identity and streamed upload limits adapted from A55 Lens."""

import asyncio
import contextlib
import datetime as dt
import fcntl
import hashlib
import hmac
import ipaddress
import os
import secrets
import sqlite3
import tempfile
import time
from pathlib import Path
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID
from fastapi import HTTPException
from fastapi.responses import JSONResponse

MAX_BODY = 256 << 20


class Cancelled(Exception):
    pass


def digest(s):
    return hashlib.sha256(s.encode()).hexdigest()


class Store:
    def __init__(self, path):
        self.home = Path(path)
        self.files = self.home / "jobs"
        self.files.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.db = self.home / "service.sqlite"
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
            db.execute(
                "INSERT INTO pairing VALUES (?,?,0)", (digest(pin), time.time() + 300)
            )
        return pin

    def redeem(self, code):
        with self.open() as db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute("SELECT * FROM pairing").fetchone()
            if not row or row["expiry"] < time.time() or row["attempts"] >= 8:
                return None
            if not hmac.compare_digest(digest(code), row["pin"]):
                db.execute("UPDATE pairing SET attempts=attempts+1")
                return None
            token = secrets.token_urlsafe(32)
            db.execute("INSERT INTO phones VALUES (?)", (digest(token),))
            db.execute("DELETE FROM pairing")
            return token

    def owner(self, headers):
        scheme, _, token = headers.get("authorization", "").partition(" ")
        if scheme.lower() == "bearer" and len(token) < 100:
            owner = digest(token)
            with self.open() as db:
                if db.execute(
                    "SELECT 1 FROM phones WHERE owner=?", (owner,)
                ).fetchone():
                    return owner
        return None

    def get(self, jid, owner):
        with self.open() as db:
            row = db.execute(
                "SELECT * FROM jobs WHERE id=? AND owner=?", (jid, owner)
            ).fetchone()
        if row is None:
            raise HTTPException(404, "Unknown job")
        return row

    def mark(self, jid, progress, detail):
        progress = int(progress)
        # Re-read cancellation between tiles; throttle writes on large photographs.
        with self.open() as db:
            row = db.execute("SELECT status FROM jobs WHERE id=?", (jid,)).fetchone()
            if row is None or row["status"] == "cancelled":
                raise Cancelled
            if self.last.get(jid) != (progress, detail):
                db.execute(
                    "UPDATE jobs SET status='running',progress=?,detail=? WHERE id=? AND status!='cancelled'",
                    (progress, detail, jid),
                )
                self.last[jid] = (progress, detail)


class BodyLimit:
    def __init__(self, app):
        self.app = app
        self.slots = asyncio.Semaphore(2)

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or scope["method"] not in ("POST", "PUT"):
            return await self.app(scope, receive, send)
        maximum = (
            MAX_BODY
            if scope["path"] == "/jobs"
            else (
                1 << 20
                if scope["method"] == "PUT"
                else 131072
                if scope["path"] == "/uploads"
                else 8192
            )
        )
        total = 0

        async def limited():
            nonlocal total
            try:
                msg = await asyncio.wait_for(receive(), 25)
            except TimeoutError:
                raise HTTPException(408, "Upload timed out")
            total += len(msg.get("body", b""))
            if total > maximum:
                raise HTTPException(413, "Request too large")
            return msg

        if self.slots.locked():
            return await JSONResponse({"detail": "Upload busy"}, status_code=429)(
                scope, receive, send
            )
        async with self.slots:
            await self.app(scope, limited, send)


def save(path, data):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        tmp.write(data)
    os.replace(tmp.name, path)


def identity(home):
    certfile, keyfile = home / "cert.pem", home / "key.pem"
    with (home / "identity.lock").open("a") as guard:
        fcntl.flock(guard, fcntl.LOCK_EX)
        if not (certfile.exists() and keyfile.exists()):
            key = ec.generate_private_key(ec.SECP256R1())
            dn = x509.Name(
                [x509.NameAttribute(NameOID.COMMON_NAME, "Luma Gallery Desktop")]
            )
            now = dt.datetime.now(dt.timezone.utc)
            cert = (
                x509.CertificateBuilder()
                .subject_name(dn)
                .issuer_name(dn)
                .public_key(key.public_key())
                .serial_number(x509.random_serial_number())
                .not_valid_before(now - dt.timedelta(days=1))
                .not_valid_after(now + dt.timedelta(days=3650))
                .add_extension(
                    x509.SubjectAlternativeName(
                        [
                            x509.DNSName("localhost"),
                            x509.IPAddress(ipaddress.ip_address("127.0.0.1")),
                        ]
                    ),
                    critical=False,
                )
                .sign(key, hashes.SHA256())
            )
            save(
                keyfile,
                key.private_bytes(
                    serialization.Encoding.PEM,
                    serialization.PrivateFormat.PKCS8,
                    serialization.NoEncryption(),
                ),
            )
            save(certfile, cert.public_bytes(serialization.Encoding.PEM))
        cert = x509.load_pem_x509_certificate(certfile.read_bytes())
        pin = cert.fingerprint(hashes.SHA256()).hex()
    return certfile, keyfile, pin
