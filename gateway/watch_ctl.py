#!/usr/bin/env python3
"""Local operator CLI for vehicle-watch-gateway (talks to /data/ctl.sock)."""
import json
import os
import socket
import sys

SOCK = os.path.join(os.environ.get("VWG_DATA_DIR", "/data"), "ctl.sock")


def call(req):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.connect(SOCK)
    s.sendall((json.dumps(req) + "\n").encode())
    buf = b""
    while not buf.endswith(b"\n"):
        chunk = s.recv(65536)
        if not chunk:
            break
        buf += chunk
    return json.loads(buf.decode())


def main(argv):
    if len(argv) < 2 or argv[1] not in ("pair", "list", "revoke", "mock-asleep", "mock-unavailable"):
        print("usage: watch-ctl.sh pair | list | revoke <device_id>", file=sys.stderr)
        return 2
    cmd = argv[1]
    if cmd == "pair":
        r = call({"op": "pair"})
        if r.get("ok"):
            print(f"Pairing code: {r['pairing_code']}")
            print(f"Expires at:   {r['expires_at']} (single use, {r['ttl_seconds']} s)")
            return 0
    elif cmd == "list":
        r = call({"op": "list"})
        if r.get("ok"):
            print(f"backend={r['backend']} commands_enabled={r['commands_enabled']} "
                  f"pairing_active={r['pairing_active']} pairing_expires_at={r['pairing_expires_at']} "
                  f"pairing_failures={r['pairing_failures']}")
            for d in r["devices"]:
                print(f"{d['device_id']}  label={d['device_label']!r}  revoked={d['revoked']}  "
                      f"created={d['created_at']}  last_seen={d['last_seen_at']}")
            return 0
    elif cmd == "revoke":
        if len(argv) < 3:
            print("usage: watch-ctl.sh revoke <device_id>", file=sys.stderr)
            return 2
        r = call({"op": "revoke", "device_id": argv[2]})
        print(json.dumps(r))
        return 0 if r.get("ok") else 1
    elif cmd == "mock-unavailable":
        if len(argv) not in (3, 4) or (len(argv) == 4 and argv[3].lower() not in ("true", "false", "1", "0")):
            print("usage: watch_ctl.py mock-unavailable <family> [true|false]", file=sys.stderr)
            return 2
        r = call({"op": "mock_unavailable", "family": argv[2],
                  "unavailable": None if len(argv) == 3 else argv[3].lower() in ("true", "1")})
        print(json.dumps(r))
        return 0 if r.get("ok") else 1
    elif cmd == "mock-asleep":
        val = None if len(argv) < 3 else argv[2].lower() in ("1", "true", "yes")
        r = call({"op": "mock_asleep", "asleep": val})
        print(json.dumps(r))
        return 0 if r.get("ok") else 1
    print(json.dumps(r))
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
