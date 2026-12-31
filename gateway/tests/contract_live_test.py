"""Upstream contract tests (tools/mock-gateway/test_server.py @7161056) adapted to run
against a live vehicle-watch-gateway over HTTP, with admin helpers mapped to the
local control CLI (watch_ctl.py)."""
from __future__ import annotations

import base64
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request

import pytest
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

BASE_URL = os.environ["VWG_TEST_URL"].rstrip("/")
CTL = [os.environ["VWG_TEST_CTL"]] if os.environ["VWG_TEST_CTL"].endswith(chr(46)+"sh") else [sys.executable, os.environ["VWG_TEST_CTL"]]
MOCK = os.environ.get("VWG_TEST_MOCK", "0") == "1"
EMPTY = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"


def b64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def body_sha256_hex(body: bytes) -> str:
    import hashlib
    return hashlib.sha256(body).hexdigest()


def canonical_string(method, path, body, ts, nonce) -> str:
    return "\n".join([method.upper(), path, body_sha256_hex(body), ts, nonce])


def ctl(*args) -> str:
    return subprocess.run(CTL + list(args), check=True, capture_output=True, text=True).stdout


def new_pairing_code() -> str:
    out = ctl("pair")
    for line in out.splitlines():
        if line.startswith("Pairing code:"):
            return line.split(":", 1)[1].strip()
    raise AssertionError("no pairing code")


class Clock:
    def __call__(self):
        return time.time()

    def advance(self, s):
        time.sleep(s)


class WatchKey:
    def __init__(self):
        self.private_key = ec.generate_private_key(ec.SECP256R1())
        spki = self.private_key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        self.public_key_spki_b64 = base64.b64encode(spki).decode("ascii")

    def sign(self, canonical: bytes) -> str:
        sig = b64url_encode(self.private_key.sign(canonical, ec.ECDSA(hashes.SHA256())))
        assert "=" not in sig and "+" not in sig and "/" not in sig
        return sig


class GatewayClient:
    def __init__(self):
        self.base_url = BASE_URL
        self.clock = Clock()
        self.device_id = None
        self.key = WatchKey()
        self._n = int.from_bytes(os.urandom(6), "big")
        o = os.urandom(3)
        self.fake_ip = f"198.51.{o[0]}.{o[1]}"  # distinct CF-Connecting-IP per simulated watch (enroll limit is per address)

    def next_nonce(self):
        self._n += 1
        return b64url_encode(self._n.to_bytes(16, "big") + os.urandom(2))

    def request(self, method, path, body=None, sign=False, timestamp=None, nonce=None, signature=None, device_id=None):
        payload = body if body is not None else b""
        h = {"Accept": "application/json", "CF-Connecting-IP": self.fake_ip}
        if payload:
            h["Content-Type"] = "application/json; charset=utf-8"
        if sign:
            ts = str(timestamp if timestamp is not None else int(self.clock()))
            nv = nonce if nonce is not None else self.next_nonce()
            canonical = canonical_string(method, path, payload, ts, nv).encode()
            h["X-Watch-Device"] = device_id or self.device_id or ""
            h["X-Watch-Timestamp"] = ts
            h["X-Watch-Nonce"] = nv
            h["X-Watch-Signature"] = signature or self.key.sign(canonical)
        req = urllib.request.Request(self.base_url + path, data=payload if method != "GET" else None, headers=h, method=method)
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                raw = r.read()
                return r.status, json.loads(raw.decode()), dict(r.headers)
        except urllib.error.HTTPError as e:
            raw = e.read()
            return e.code, (json.loads(raw.decode()) if raw else {}), dict(e.headers)

    def enroll(self, pairing_code=None, public_key=None):
        body = json.dumps({"pairing_code": pairing_code if pairing_code is not None else new_pairing_code(),
                           "device_label": "Contract Test Watch",
                           "public_key_spki_b64": public_key or self.key.public_key_spki_b64}).encode()
        status, payload, _ = self.request("POST", "/v1/enroll", body=body)
        if status == 201:
            self.device_id = payload["device_id"]
            ENROLLED.append(self.device_id)
        return status, payload


ENROLLED: list[str] = []


@pytest.fixture
def gateway():
    client = GatewayClient()
    yield None, client, client.clock


@pytest.fixture(scope="session", autouse=True)
def cleanup():
    yield
    for d in ENROLLED:
        subprocess.run(CTL + ["revoke", d], capture_output=True)


def enroll_ok(client):
    status, payload = client.enroll()
    assert status == 201, payload
    assert payload["ok"] is True
    assert payload["vehicle_alias"] == "My Vehicle"
    assert payload["device_id"].startswith("dev_")
    assert payload["server_time"].endswith("Z")
    return payload["device_id"]


def command_body(temp_c=None, allow_wake=True, key=None):
    payload = {"allow_wake": allow_wake, "idempotency_key": key or f"k-{os.urandom(6).hex()}"}
    if temp_c is not None:
        payload["temp_c"] = temp_c
    return json.dumps(payload, separators=(",", ":")).encode()


def set_asleep(v: bool):
    if not MOCK:
        pytest.skip("mock backend only")
    ctl("mock-asleep", "true" if v else "false")


def test_health_is_unauthenticated(gateway):
    _, client, _ = gateway
    status, payload, headers = client.request("GET", "/v1/health")
    assert status == 200 and payload == {"ok": True} and "Date" in headers


def test_canonical_matches_kotlin_client():
    c = canonical_string("get", "/v1/status", b"", "1767000000", "placeholder-nonce")
    assert c == f"GET\n/v1/status\n{EMPTY}\n1767000000\nplaceholder-nonce" and not c.endswith("\n")


def test_enroll_accepts_p256_spki_and_returns_contract_payload(gateway):
    _, client, _ = gateway
    status, payload = client.enroll()
    assert status == 201 and payload["ok"] is True and "device_id" in payload and "server_time" in payload


def test_enroll_rejects_bad_pairing_code(gateway):
    _, client, _ = gateway
    new_pairing_code()
    status, payload = client.enroll(pairing_code="WRONG-CODE")
    assert status == 401 and payload["ok"] is False and payload["error"] == "invalid_signature"


def test_enroll_rejects_non_p256_public_key(gateway):
    _, client, _ = gateway
    status, payload = client.enroll(public_key=base64.b64encode(b"not-a-key").decode())
    assert status == 400 and payload["ok"] is False


def test_pairing_code_is_single_use(gateway):
    _, client, _ = gateway
    code = new_pairing_code()
    status, _ = client.enroll(pairing_code=code)
    assert status == 201
    other = GatewayClient()
    status, payload = other.enroll(pairing_code=code)
    assert status == 401 and payload["ok"] is False


def test_pairing_code_locks_after_five_failures(gateway):
    _, client, _ = gateway
    code = new_pairing_code()
    for _ in range(5):
        status, payload = client.enroll(pairing_code="WRONG-CODE")
        assert status == 401
    assert "pairing_active=False" in ctl("list")
    status, payload = client.enroll(pairing_code=code)
    assert status in {401, 429} and payload["ok"] is False


def test_signed_status_verifies_real_p256_signature(gateway):
    _, client, _ = gateway
    enroll_ok(client)
    status, payload, _ = client.request("GET", "/v1/status", sign=True)
    assert status == 200 and payload["ok"] is True
    for f in ("asleep", "updated_at", "stale_seconds", "battery_pct", "range_mi", "charging_state", "locked",
              "climate_on", "inside_temp_c", "outside_temp_c", "defrost_on", "sentry_on", "trunk_open", "frunk_open"):
        assert f in payload, f
    assert isinstance(payload["battery_pct"], int) and isinstance(payload["locked"], bool)
    assert payload["updated_at"].endswith("Z")


def test_unsigned_status_is_rejected(gateway):
    _, client, _ = gateway
    status, payload, _ = client.request("GET", "/v1/status")
    assert status == 401 and payload["error"] == "invalid_signature"


def test_unknown_device_is_rejected(gateway):
    _, client, _ = gateway
    enroll_ok(client)
    status, payload, _ = client.request("GET", "/v1/status", sign=True, device_id="dev_0000000000000000")
    assert status == 401 and payload["error"] == "invalid_signature"


def test_status_is_cached_and_does_not_wake(gateway):
    _, client, _ = gateway
    enroll_ok(client)
    set_asleep(True)
    status, payload, _ = client.request("GET", "/v1/status", sign=True)
    assert status == 200 and payload["asleep"] is True
    set_asleep(False)


def test_bad_signature_is_rejected(gateway):
    _, client, clock = gateway
    enroll_ok(client)
    status, payload, _ = client.request("GET", "/v1/status", sign=True, timestamp=int(clock()),
                                        signature=b64url_encode(b"not-a-valid-der-signature-bytes!!"))
    assert status == 401 and payload["error"] == "invalid_signature"


def test_signature_from_other_key_is_rejected(gateway):
    _, client, _ = gateway
    enroll_ok(client)
    client.key = WatchKey()
    status, payload, _ = client.request("GET", "/v1/status", sign=True)
    assert status == 401 and payload["error"] == "invalid_signature"


def test_timestamp_skew_is_rejected(gateway):
    _, client, clock = gateway
    enroll_ok(client)
    status, payload, headers = client.request("GET", "/v1/status", sign=True, timestamp=int(clock()) - 120)
    assert status == 401 and payload["error"] == "timestamp_skew"
    assert payload["server_time"].endswith("Z") and "Date" in headers


def test_nonce_replay_is_rejected(gateway):
    _, client, clock = gateway
    enroll_ok(client)
    nonce = client.next_nonce()
    ts = int(clock())
    first, p1, _ = client.request("GET", "/v1/status", sign=True, timestamp=ts, nonce=nonce)
    second, p2, _ = client.request("GET", "/v1/status", sign=True, timestamp=ts, nonce=nonce)
    assert first == 200 and p1["ok"] is True
    assert second == 401 and p2["error"] == "replay_detected"


def test_short_nonce_is_rejected(gateway):
    _, client, clock = gateway
    enroll_ok(client)
    status, payload, _ = client.request("GET", "/v1/status", sign=True, timestamp=int(clock()), nonce="short")
    assert status == 401 and payload["error"] == "invalid_signature"


def test_uuid_v4_nonce_is_accepted(gateway):
    _, client, clock = gateway
    enroll_ok(client)
    status, payload, _ = client.request("GET", "/v1/status", sign=True, timestamp=int(clock()),
                                        nonce=str(__import__("uuid").uuid4()))
    assert status == 200 and payload["ok"] is True


def test_revoked_device_cannot_call_signed_endpoints(gateway):
    _, client, _ = gateway
    device_id = enroll_ok(client)
    assert '"revoked": true' in ctl("revoke", device_id)
    status, payload, _ = client.request("GET", "/v1/status", sign=True)
    assert status == 401 and payload["error"] == "device_revoked"
    status, payload, _ = client.request("POST", "/v1/commands/lock", body=command_body(), sign=True)
    assert status == 401 and payload["error"] == "device_revoked"


def test_disallowed_command_returns_403(gateway):
    _, client, _ = gateway
    enroll_ok(client)
    for bad in ("frunk_toggle", "honk", "wake_up", "../lock"):
        status, payload, _ = client.request("POST", f"/v1/commands/{bad}", body=command_body(), sign=True)
        assert status == 403 and payload["error"] == "command_not_allowed", (bad, status, payload)


def test_admin_http_endpoints_are_not_exposed(gateway):
    _, client, _ = gateway
    for p in ("/admin/state", "/admin/pairing-code", "/admin/revoke"):
        status, payload, _ = client.request("GET" if p.endswith("state") else "POST", p, body=b"{}")
        assert status in (401, 404), (p, status)


def test_command_body_validation(gateway):
    _, client, _ = gateway
    enroll_ok(client)
    status, payload, _ = client.request("POST", "/v1/commands/lock", body=b'{"allow_wake":true}', sign=True)
    assert status == 400
    status, payload, _ = client.request("POST", "/v1/commands/lock", body=b'not json', sign=True)
    assert status == 400


# ---- command execution tests: mock backend only (never run against the real car) ----

mock_only = pytest.mark.skipif(not MOCK, reason="command execution only against mock backend")


@mock_only
@pytest.mark.parametrize("action,assertion", [
    ("climate_on", lambda b: b["climate_on"] is True),
    ("climate_off", lambda b: b["climate_on"] is False),
    ("defrost_on", lambda b: b["defrost_on"] is True),
    ("defrost_off", lambda b: b["defrost_on"] is False),
    ("unlock", lambda b: b["locked"] is False),
    ("lock", lambda b: b["locked"] is True),
    ("trunk_toggle", lambda b: b["trunk_open"] is True),
])
def test_allowlisted_commands_update_vehicle_state(gateway, action, assertion):
    _, client, clock = gateway
    enroll_ok(client)
    set_asleep(False)
    if action in {"climate_off", "defrost_off", "lock"}:
        setup = {"climate_off": "climate_on", "defrost_off": "defrost_on", "lock": "unlock"}[action]
        s, _, _ = client.request("POST", f"/v1/commands/{setup}", body=command_body(), sign=True)
        assert s == 200
        clock.advance(6)
    status, payload, _ = client.request("POST", f"/v1/commands/{action}",
                                        body=command_body(temp_c=21.0 if action == "climate_on" else None), sign=True)
    assert status == 200, payload
    assert payload["ok"] is True and payload["action"] == action
    assert payload["request_id"].startswith("req_") and payload["woke_car"] is False
    assert payload["executed_at"].endswith("Z")
    s, v, _ = client.request("GET", "/v1/status", sign=True)
    assert s == 200 and assertion(v)


@mock_only
def test_climate_on_clamps_temp_c(gateway):
    _, client, _ = gateway
    enroll_ok(client)
    status, payload, _ = client.request("POST", "/v1/commands/climate_on", body=command_body(temp_c=40.0), sign=True)
    assert status == 200
    _, v, _ = client.request("GET", "/v1/status", sign=True)
    assert v["inside_temp_c"] == 28.0 and v["climate_on"] is True


@mock_only
def test_command_cooldown_rate_limit(gateway):
    _, client, _ = gateway
    enroll_ok(client)
    s1, _, _ = client.request("POST", "/v1/commands/lock", body=command_body(), sign=True)
    s2, p2, h2 = client.request("POST", "/v1/commands/lock", body=command_body(), sign=True)
    assert s1 == 200 and s2 == 429 and p2["error"] == "rate_limited"


@mock_only
def test_asleep_command_without_wake_returns_vehicle_asleep(gateway):
    _, client, _ = gateway
    enroll_ok(client)
    set_asleep(True)
    status, payload, _ = client.request("POST", "/v1/commands/unlock", body=command_body(allow_wake=False), sign=True)
    assert status == 409 and payload["error"] == "vehicle_asleep"
    set_asleep(False)


@mock_only
def test_asleep_command_with_wake_sets_woke_car(gateway):
    _, client, _ = gateway
    enroll_ok(client)
    set_asleep(True)
    status, payload, _ = client.request("POST", "/v1/commands/climate_on", body=command_body(allow_wake=True), sign=True)
    assert status == 200 and payload["woke_car"] is True
    _, v, _ = client.request("GET", "/v1/status", sign=True)
    assert v["asleep"] is False and v["climate_on"] is True


@mock_only
def test_idempotent_retry_returns_original_command_result(gateway):
    _, client, clock = gateway
    enroll_ok(client)
    body = command_body(key="same-intent-" + os.urandom(4).hex())
    s1, p1, _ = client.request("POST", "/v1/commands/unlock", body=body, sign=True)
    clock.advance(6)
    s2, p2, _ = client.request("POST", "/v1/commands/unlock", body=body, sign=True)
    assert s1 == 200 and s2 == 200 and p2["request_id"] == p1["request_id"]
    _, v, _ = client.request("GET", "/v1/status", sign=True)
    assert v["locked"] is False
