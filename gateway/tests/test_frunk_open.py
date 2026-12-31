"""Isolated frunk_open tests. No request reaches Home Assistant or a vehicle."""
import base64
import importlib.util
import json
import os
import sys
import threading
import urllib.error
import urllib.request
import uuid
from pathlib import Path

import pytest
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec


def b64url(data):
    return base64.urlsafe_b64encode(data).decode().rstrip("=")


@pytest.fixture(scope="module")
def gw(tmp_path_factory):
    root = tmp_path_factory.mktemp("frunk")
    mp = pytest.MonkeyPatch()
    mp.setenv("VWG_BACKEND", "mock")
    mp.setenv("VWG_DATA_DIR", str(root))
    mp.setenv("VWG_COMMANDS_ENABLED", "1")
    mp.setenv("HA_BASE_URL", "http://127.0.0.1:9")
    mp.setenv("HA_TOKEN_FILE", str(root / "no-token"))
    mp.setenv("HA_ENTITY_PREFIX", "test_vehicle")
    spec = importlib.util.spec_from_file_location("vwg_frunk_test", Path(__file__).resolve().parents[1] / "gateway.py")
    mod = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = mod
    spec.loader.exec_module(mod)

    class NoNetwork:
        @staticmethod
        def open(*args, **kwargs):
            raise AssertionError("unexpected network call")

    # Only the gateway's own urllib reference is replaced; test HTTP client uses urllib.
    class Guard:
        Request = urllib.request.Request
        @staticmethod
        def urlopen(*args, **kwargs):
            raise AssertionError("unexpected HA network call")
    mp.setattr(mod, "urllib", type("U", (), {"request": Guard, "error": urllib.error}))
    mod.STORE = mod.Store(mod.DB_PATH)
    server = mod.GatewayHTTPServer(("127.0.0.1", 0), mod.GatewayRequestHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    mod.test_url = f"http://127.0.0.1:{server.server_address[1]}"
    try:
        yield mod
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)
        mod.STORE.db.close()
        sys.modules.pop(spec.name, None)
        mp.undo()


@pytest.fixture
def client(gw, monkeypatch):
    monkeypatch.setattr(gw, "BACKEND_IMPL", gw.MockBackend())
    gw.MockBackend().set_asleep(False)
    key = ec.generate_private_key(ec.SECP256R1())
    other = ec.generate_private_key(ec.SECP256R1())
    spki = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    device = gw.generate_device_id()
    with gw.store().lock:
        gw.store().db.execute(
            "INSERT INTO devices (device_id, device_label, public_key_spki_b64, created_at) VALUES (?,?,?,?)",
            (device, "Isolated test", base64.b64encode(spki).decode(), gw.time.time()),
        )

    def send(action="frunk_open", auth="good", body=None):
        path = "/v1/commands/" + action
        payload = body if body is not None else {"allow_wake": True, "idempotency_key": str(uuid.uuid4())}
        raw = json.dumps(payload).encode()
        headers = {"Content-Type": "application/json"}
        if auth != "none":
            ts = str(int(gw.time.time()))
            nonce = str(uuid.uuid4())
            signer = other if auth == "bad" else key
            sig = signer.sign(gw.canonical_string("POST", path, raw, ts, nonce).encode(), ec.ECDSA(hashes.SHA256()))
            headers.update({
                "X-Watch-Device": device,
                "X-Watch-Timestamp": ts,
                "X-Watch-Nonce": nonce,
                "X-Watch-Signature": b64url(sig),
            })
        req = urllib.request.Request(gw.test_url + path, data=raw, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    send.device = device
    return send


def audit_for(gw, client):
    path = Path(gw.AUDIT_PATH)
    if not path.exists():
        return []
    rows = [json.loads(line) for line in path.read_text().splitlines()]
    return [r for r in rows if r.get("device_id") == client.device or
            (r.get("event") == "auth_rejected" and r.get("path") == "/v1/commands/frunk_open")]


class FakeHA:
    def __init__(self, gw, monkeypatch):
        self.gw = gw
        self.calls = []
        self.state = "closed"
        self.asleep = False
        self.missing = False
        self.press_error = False
        monkeypatch.setattr(gw, "_ha_token", lambda: "test-only")
        monkeypatch.setattr(gw, "BACKEND_IMPL", gw.HomeAssistantBackend())
        fake = self

        class Response:
            def __init__(self, value):
                self.value = value
            def __enter__(self):
                return self
            def __exit__(self, *args):
                return False
            def read(self):
                return json.dumps(self.value).encode()

        class Client:
            Request = urllib.request.Request

            @staticmethod
            def urlopen(req, timeout=None):
                assert req.full_url.startswith("http://127.0.0.1:9/")
                path = req.full_url[len("http://127.0.0.1:9"):]
                method = req.get_method()
                payload = json.loads(req.data) if req.data else None
                fake.calls.append((method, path, payload))
                entity = "cover.test_vehicle_frunk"
                if (method, path) == ("GET", "/api/states"):
                    return Response([{"entity_id": "sensor.test_vehicle_vehicle_state",
                                      "state": "asleep" if fake.asleep else "online",
                                      "attributes": {}, "last_updated": "2026-01-01T00:00:00+00:00"}])
                if (method, path) == ("GET", f"/api/states/{entity}"):
                    if fake.missing:
                        raise urllib.error.HTTPError(req.full_url, 404, "Not Found", {}, None)
                    return Response({"entity_id": entity, "state": fake.state, "attributes": {}})
                if (method, path) == ("POST", "/api/services/cover/open_cover"):
                    if fake.press_error:
                        raise urllib.error.HTTPError(req.full_url, 500, "Internal Server Error", {}, None)
                    return Response([])
                raise AssertionError(f"unexpected HA call: {method} {path}")

        monkeypatch.setattr(gw, "urllib", type("U", (), {"request": Client, "error": urllib.error}))

    def presses(self):
        return [c for c in self.calls if c[0] == "POST"]


def ok_events(gw, client):
    return [r for r in audit_for(gw, client) if r.get("event") == "command_ok" and r.get("device_id") == client.device]


def test_frunk_allowlist_is_exact(gw):
    assert gw.COMMAND_ALLOWLIST == frozenset({
        "climate_on", "climate_off", "defrost_on", "defrost_off", "lock", "unlock",
        "trunk_toggle", "garage_homelink", "frunk_open",
        "flash_lights", "honk_horn", "charge_port_open", "charge_port_close",
        "charge_start", "charge_stop", "sentry_on", "sentry_off", "windows_vent", "windows_close",
        "seat_heat_driver", "steering_wheel_heat_on", "steering_wheel_heat_off",
        "pet_mode_on", "pet_mode_off", "bioweapon_mode_on", "bioweapon_mode_off",
    })


def test_frunk_signed_mock_success_idempotency_and_cooldown(gw, client):
    body = {"allow_wake": True, "idempotency_key": str(uuid.uuid4())}
    status, result = client(body=body)
    assert status == 200, result
    assert set(result) == {"ok", "action", "request_id", "woke_car", "executed_at"}
    assert result["ok"] is True and result["action"] == "frunk_open"
    assert result["woke_car"] is False and result["executed_at"].endswith("Z")
    assert gw.BACKEND_IMPL.snapshot()["frunk_open"] is True
    assert client(body=body) == (200, result)
    assert len(ok_events(gw, client)) == 1
    status, result = client()
    assert status == 429 and result["error"] == "rate_limited"


def test_frunk_mock_already_open_is_success(gw, client):
    assert client()[0] == 200
    with gw.store().lock:
        gw.store().db.execute("DELETE FROM hits WHERE kind IN ('cmd', 'cmd_action') AND key IN (?, ?)",
                              (client.device, f"{client.device}|frunk_open"))
    status, result = client()
    assert status == 200 and result["ok"] is True and result["action"] == "frunk_open"
    assert gw.BACKEND_IMPL.snapshot()["frunk_open"] is True


@pytest.mark.parametrize("auth", ["none", "bad"])
def test_frunk_rejects_unsigned_and_bad_signature(gw, client, monkeypatch, auth):
    ha = FakeHA(gw, monkeypatch)
    status, result = client(auth=auth)
    assert status == 401 and result["error"] == "invalid_signature"
    assert ha.calls == []
    assert ok_events(gw, client) == []


@pytest.mark.parametrize("action", ["frunk_close", "frunk_toggle", "close_frunk", "frunk"])
def test_frunk_close_and_other_actions_rejected(gw, client, monkeypatch, action):
    assert action not in gw.COMMAND_ALLOWLIST
    ha = FakeHA(gw, monkeypatch)
    ha.state = "open"
    status, result = client(action=action)
    assert status == 403 and result["error"] == "command_not_allowed"
    assert ha.calls == []
    with pytest.raises(gw.UpstreamError):
        gw.HomeAssistantBackend().execute(action, None, {})
    assert ha.calls == []


def test_frunk_close_does_not_close_mock(gw, client):
    assert client()[0] == 200
    status, result = client(action="frunk_close")
    assert status == 403 and result["error"] == "command_not_allowed"
    assert gw.BACKEND_IMPL.snapshot()["frunk_open"] is True


def test_frunk_ha_mapping(gw, client, monkeypatch):
    ha = FakeHA(gw, monkeypatch)
    body = {"allow_wake": True, "idempotency_key": str(uuid.uuid4())}
    status, result = client(body=body)
    assert status == 200, result
    assert ha.calls == [
        ("GET", "/api/states", None),
        ("GET", "/api/states/cover.test_vehicle_frunk", None),
        ("POST", "/api/services/cover/open_cover", {"entity_id": "cover.test_vehicle_frunk"}),
    ]
    assert client(body=body) == (200, result)
    assert len(ha.presses()) == 1
    events = ok_events(gw, client)
    assert len(events) == 1 and events[0]["action"] == "frunk_open"
    assert events[0]["backend"] == "homeassistant"


@pytest.mark.parametrize("state", ["open", "opening"])
def test_frunk_ha_already_open_is_noop_success(gw, client, monkeypatch, state):
    ha = FakeHA(gw, monkeypatch)
    ha.state = state
    body = {"allow_wake": True, "idempotency_key": str(uuid.uuid4())}
    status, result = client(body=body)
    assert status == 200 and result["ok"] is True and result["action"] == "frunk_open"
    assert set(result) == {"ok", "action", "request_id", "woke_car", "executed_at"}
    assert ha.presses() == []
    assert client(body=body) == (200, result)
    assert len(ok_events(gw, client)) == 1


@pytest.mark.parametrize("state", ["unavailable", "unknown", "missing"])
def test_frunk_unavailable_does_not_open(gw, client, monkeypatch, state):
    ha = FakeHA(gw, monkeypatch)
    ha.state = state
    ha.missing = state == "missing"
    status, result = client()
    assert status == 409 and result["error"] == "frunk_unavailable"
    assert result["ok"] is False and result["request_id"].startswith("req_")
    assert ha.presses() == []
    assert ok_events(gw, client) == []


@pytest.mark.parametrize("read_error", [False, True])
def test_frunk_ha_error(gw, client, monkeypatch, read_error):
    ha = FakeHA(gw, monkeypatch)
    if read_error:
        original = gw._ha_request
        def failing(method, path, payload=None):
            if method == "GET" and path == "/api/states/cover.test_vehicle_frunk":
                raise gw.UpstreamError("HA unreachable")
            return original(method, path, payload)
        monkeypatch.setattr(gw, "_ha_request", failing)
    else:
        ha.press_error = True
    status, result = client()
    assert status == 502 and result["error"] == "upstream_error"
    assert len(ha.presses()) == (0 if read_error else 1)
    assert ok_events(gw, client) == []


@pytest.mark.parametrize("allow_wake", [False, True])
@pytest.mark.parametrize("state", ["closed", "open"])
def test_frunk_sleep_semantics(gw, client, monkeypatch, allow_wake, state):
    ha = FakeHA(gw, monkeypatch)
    ha.asleep = True
    ha.state = state
    status, result = client(body={"allow_wake": allow_wake, "idempotency_key": str(uuid.uuid4())})
    if allow_wake:
        assert status == 200 and result["woke_car"] is True
        assert len(ha.presses()) == (1 if state == "closed" else 0)
    else:
        assert status == 409 and result["error"] == "vehicle_asleep"
        assert ha.presses() == []


def test_frunk_mock_asleep_without_wake(gw, client):
    gw.BACKEND_IMPL.set_asleep(True)
    status, result = client(body={"allow_wake": False, "idempotency_key": str(uuid.uuid4())})
    assert status == 409 and result["error"] == "vehicle_asleep"
