"""Generate a private desktop identity, issue local codes and serve HTTPS."""
import argparse
import datetime as dt
import fcntl
import json
import ipaddress
import os
from pathlib import Path
import tempfile

import uvicorn
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

from server import Store, create_app


def save(path, data):
    with tempfile.NamedTemporaryFile(dir=path.parent,delete=False) as tmp:
        tmp.write(data)
    os.replace(tmp.name,path)


def identity(home):
    certfile, keyfile = home/"cert.pem", home/"key.pem"
    with (home/"identity.lock").open("a") as guard:
        fcntl.flock(guard,fcntl.LOCK_EX)
        if not (certfile.exists() and keyfile.exists()):
            key = ec.generate_private_key(ec.SECP256R1())
            dn = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME,"A55 Camera Desktop")])
            now = dt.datetime.now(dt.timezone.utc)
            cert = (x509.CertificateBuilder().subject_name(dn).issuer_name(dn)
                    .public_key(key.public_key()).serial_number(x509.random_serial_number())
                    .not_valid_before(now-dt.timedelta(days=1)).not_valid_after(now+dt.timedelta(days=3650))
                    .add_extension(x509.SubjectAlternativeName([x509.DNSName("localhost"),
                        x509.IPAddress(ipaddress.ip_address("127.0.0.1"))]),critical=False)
                    .sign(key,hashes.SHA256()))
            save(keyfile,key.private_bytes(serialization.Encoding.PEM,serialization.PrivateFormat.PKCS8,
                                           serialization.NoEncryption()))
            save(certfile,cert.public_bytes(serialization.Encoding.PEM))
        cert = x509.load_pem_x509_certificate(certfile.read_bytes())
        pin = cert.fingerprint(hashes.SHA256()).hex()
    return certfile,keyfile,pin


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command",choices=["serve","pair-code","pair-qr","fingerprint","devices","revoke-device","revoke-all"])
    parser.add_argument("--host",default=os.getenv("A55_HOST","127.0.0.1"))
    parser.add_argument("--port",type=int,default=int(os.getenv("A55_PORT","8743")))
    parser.add_argument("--state",type=Path,default=Path(os.environ.get("A55_STATE",
        Path(os.getenv("XDG_STATE_HOME",Path.home()/".local/state"))/"a55-camera")))
    parser.add_argument("--models",type=Path,default=Path(os.getenv("A55_MODELS", Path(__file__).parent/"models")))
    parser.add_argument("--address", help="Phone-facing host or IP and optional port for pair-qr")
    parser.add_argument("--away", help="Optional away endpoint for pair-qr")
    parser.add_argument("--qr-output",type=Path,help="Save the one-use QR as PNG")
    parser.add_argument("--device", help="Credential ID from the devices command")
    a = parser.parse_args()
    if a.command=="revoke-device" and (not a.device or len(a.device)!=12):
        parser.error("Use --device with a full 12-character ID from the devices command")
    if a.command=="pair-qr" and not a.address:
        parser.error("Use --address with the desktop's LAN address or forwarded public address")
    os.umask(0o077)
    a.state.mkdir(exist_ok=True,parents=True,mode=0o700)
    cert,key,pin = identity(a.state)
    store = Store(a.state)
    if a.command in {"devices","revoke-device"}:
        with store.open() as db:
            if a.command=="devices":
                for device, in db.execute("SELECT substr(owner,1,12) FROM phones ORDER BY rowid"):
                    print(device)
            else:
                rows = db.execute("SELECT owner FROM phones WHERE substr(owner,1,12)=?",(a.device,)).fetchall()
                if len(rows) != 1:
                    parser.error("Credential ID does not identify a single phone")
                db.execute("DELETE FROM phones WHERE owner=?",(rows[0][0],))
                print(f"Revoked device {a.device}")
        return
    if a.command=="revoke-all":
        with store.open() as db:
            db.execute("DELETE FROM phones")
            db.execute("DELETE FROM pairing")
        print("Revoked all saved phone tokens and pending pairing code.")
        return
    print(f"Certificate SHA-256: {pin}",flush=True)
    if a.command=="pair-code":
        print(f"Pairing code (5 minutes, one use): {store.pair_code()}",flush=True)
        return
    if a.command=="pair-qr":
        import qrcode
        payload = {"type":"a55-pair-v1","host":a.address,"pin":pin,"code":store.pair_code()}
        if a.away:
            payload["away"] = a.away
        qr = qrcode.QRCode(border=4,error_correction=qrcode.constants.ERROR_CORRECT_M)
        qr.add_data(json.dumps(payload,separators=(",",":")))
        qr.make()
        if a.qr_output:
            with a.qr_output.open("xb") as file:
                qr.make_image().save(file)
            print(f"One-use QR saved to {a.qr_output} (expires in 5 minutes)")
        else:
            qr.print_ascii(tty=False,invert=True)
        return
    if a.command=="fingerprint":
        return
    ip = ipaddress.ip_address(a.host)
    private = [ipaddress.ip_network(cidr) for cidr in ("127.0.0.0/8","10.0.0.0/8","172.16.0.0/12","192.168.0.0/16","169.254.0.0/16")]
    if not any(ip in net for net in private):
        parser.error("Choose this desktop's private IPv4 address or loopback")
    with (a.state/"server.lock").open("a") as lock:
        try:
            fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError:
            parser.error("A desktop worker is already running with this state")
        uvicorn.run(create_app(a.state,a.models,a.host,a.port),host=a.host,port=a.port,
                    ssl_certfile=str(cert),ssl_keyfile=str(key),proxy_headers=False,
                    loop="asyncio",http="h11",ws="websockets-sansio",
                    ws_max_size=2<<20,ws_max_queue=1,timeout_keep_alive=10,
                    timeout_graceful_shutdown=6,limit_concurrency=24,access_log=False)


if __name__=="__main__":
    main()
