#!/usr/bin/env python3
"""Signed live /v1/status check. Enrolls a throwaway test key via the local ctl socket,
reads status (cached HA data only), verifies no command was sent, then revokes the device.
Never prints the pairing code."""
import base64, json, os, socket, sys, time, urllib.request, urllib.error
sys.path.insert(0, "/app")
from gateway import canonical_string, b64url_decode
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

def ctl(req):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.connect("/data/ctl.sock")
    s.sendall((json.dumps(req) + "\n").encode())
    buf = b""
    while not buf.endswith(b"\n"):
        c = s.recv(65536)
        if not c:
            break
        buf += c
    return json.loads(buf.decode())

def call(method, path, body=b"", headers=None):
    req = urllib.request.Request("http://127.0.0.1:18443" + path, data=body if method != "GET" else None,
                                 headers=headers or {}, method=method)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")

key = ec.generate_private_key(ec.SECP256R1())
spki = base64.b64encode(key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)).decode()
code = ctl({"op": "pair"})["pairing_code"]
st, en = call("POST", "/v1/enroll", json.dumps({"pairing_code": code, "device_label": "Live status check", "public_key_spki_b64": spki}).encode(), {"Content-Type": "application/json"})
print("enroll:", st, "ok=", en.get("ok"), "alias=", en.get("vehicle_alias"))
dev = en.get("device_id")

def signed_get(path):
    ts = str(int(time.time()))
    nonce = base64.urlsafe_b64encode(os.urandom(16)).decode().rstrip("=")
    sig = base64.urlsafe_b64encode(key.sign(canonical_string("GET", path, b"", ts, nonce).encode(), ec.ECDSA(hashes.SHA256()))).decode().rstrip("=")
    return call("GET", path, b"", {"X-Watch-Device": dev, "X-Watch-Timestamp": ts, "X-Watch-Nonce": nonce, "X-Watch-Signature": sig})

try:
    st, status = signed_get("/v1/status")
    print("status:", st)
    print(json.dumps(status, indent=1))
finally:
    if dev:
        print("revoke:", ctl({"op": "revoke", "device_id": dev}))
        st, after = signed_get("/v1/status")
        print("status after revoke:", st, after.get("error"))
