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
    spec = importlib.util.spec_from_file_location("vwg_controls_test", Path(__file__).resolve().parents[1] / "gateway.py")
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

    def send(action="flash_lights", auth="good", body=None):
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



# Independent expected mappings for the live integration.
EXPECTED = {
    "flash_lights": ("button.test_vehicle_flash_lights", "button", "press", None, "flash_lights_unavailable"),
    "honk_horn": ("button.test_vehicle_honk_horn", "button", "press", None, "honk_horn_unavailable"),
    "charge_port_open": ("cover.test_vehicle_charge_port_door", "cover", "open_cover", None, "charge_port_unavailable"),
    "charge_port_close": ("cover.test_vehicle_charge_port_door", "cover", "close_cover", None, "charge_port_unavailable"),
    "charge_start": ("switch.test_vehicle_charge", "switch", "turn_on", None, "charge_unavailable"),
    "charge_stop": ("switch.test_vehicle_charge", "switch", "turn_off", None, "charge_unavailable"),
    "sentry_on": ("switch.test_vehicle_sentry_mode", "switch", "turn_on", None, "sentry_unavailable"),
    "sentry_off": ("switch.test_vehicle_sentry_mode", "switch", "turn_off", None, "sentry_unavailable"),
    "windows_vent": ("cover.test_vehicle_windows", "cover", "open_cover", None, "windows_unavailable"),
    "windows_close": ("cover.test_vehicle_windows", "cover", "close_cover", None, "windows_unavailable"),
    "seat_heat_driver": ("select.test_vehicle_seat_heater_front_left", "select", "select_option", "medium", "seat_heat_unavailable"),
    "steering_wheel_heat_on": ("switch.test_vehicle_steering_wheel_heater", "switch", "turn_on", None, "steering_wheel_heat_unavailable"),
    "steering_wheel_heat_off": ("switch.test_vehicle_steering_wheel_heater", "switch", "turn_off", None, "steering_wheel_heat_unavailable"),
}
ACTIONS = list(EXPECTED)


def cmd(action, allow_wake=True, key=None, **extra):
    result = {"allow_wake": allow_wake, "idempotency_key": key or str(uuid.uuid4())}
    if action == "seat_heat_driver":
        result["level"] = 2
    result.update(extra)
    return result


class FakeHA:
    def __init__(self, gw, monkeypatch):
        self.calls = []
        self.asleep = False
        self.missing = False
        self.error = False
        self.override = None
        self.options = ["off", "low", "medium", "high"]
        monkeypatch.setattr(gw, "_ha_token", lambda: "test-only")
        monkeypatch.setattr(gw, "BACKEND_IMPL", gw.HomeAssistantBackend())
        fake = self
        entities = {v[0] for v in EXPECTED.values()}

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
                base = "http://127.0.0.1:9"
                assert req.full_url.startswith(base + "/")
                path = req.full_url[len(base):]
                method = req.get_method()
                payload = json.loads(req.data) if req.data else None
                fake.calls.append((method, path, payload))
                if (method, path) == ("GET", "/api/states"):
                    return Response([{"entity_id": "sensor.test_vehicle_vehicle_state",
                                      "state": "asleep" if fake.asleep else "online",
                                      "attributes": {}, "last_updated": "2026-01-01T00:00:00+00:00"}])
                if method == "GET" and path.startswith("/api/states/"):
                    entity = path[len("/api/states/"):]
                    assert entity in entities, entity
                    if fake.missing:
                        raise urllib.error.HTTPError(req.full_url, 404, "Not Found", {}, None)
                    domain = entity.split(".")[0]
                    state = {"button": "2026-01-01T00:00:00+00:00", "cover": "closed",
                             "switch": "off", "select": "off"}[domain]
                    if fake.override is not None:
                        state = fake.override
                    return Response({"entity_id": entity, "state": state,
                                     "attributes": {"options": fake.options} if domain == "select" else {}})
                if method == "POST":
                    if fake.error:
                        raise urllib.error.HTTPError(req.full_url, 500, "Internal Server Error", {}, None)
                    return Response([])
                raise AssertionError((method, path))

        monkeypatch.setattr(gw, "urllib", type("U", (), {"request": Client, "error": urllib.error}))

    def posts(self):
        return [c for c in self.calls if c[0] == "POST"]


def audit_events(gw, client, event):
    path = Path(gw.AUDIT_PATH)
    if not path.exists():
        return []
    return [r for r in map(json.loads, path.read_text().splitlines())
            if r.get("device_id") == client.device and r.get("event") == event]


def test_extra_controls_allowlist_is_exact(gw):
    assert gw.COMMAND_ALLOWLIST == frozenset({
        "climate_on", "climate_off", "defrost_on", "defrost_off", "lock", "unlock",
        "trunk_toggle", "garage_homelink", "frunk_open", *ACTIONS, "pet_mode_on", "pet_mode_off", "bioweapon_mode_on", "bioweapon_mode_off",
    })


@pytest.mark.parametrize("action", ACTIONS)
def test_extra_control_mapping_and_idempotency(gw, client, monkeypatch, action):
    ha = FakeHA(gw, monkeypatch)
    entity, domain, service, option, _ = EXPECTED[action]
    payload = cmd(action)
    status, result = client(action, body=payload)
    assert status == 200, result
    assert set(result) == {"ok", "action", "request_id", "woke_car", "executed_at"}
    assert result["ok"] is True and result["action"] == action and result["woke_car"] is False
    data = {"entity_id": entity}
    if option is not None:
        data["option"] = option
    assert ha.calls == [
        ("GET", "/api/states", None),
        ("GET", f"/api/states/{entity}", None),
        ("POST", f"/api/services/{domain}/{service}", data),
    ]
    assert client(action, body=payload) == (200, result)
    assert len(ha.posts()) == 1
    events = audit_events(gw, client, "command_ok")
    assert len(events) == 1 and events[0]["action"] == action
    status, result = client(action, body=cmd(action))
    assert status == 429 and result["error"] == "rate_limited"


@pytest.mark.parametrize("state", ["missing", "unavailable", "unknown"])
@pytest.mark.parametrize("action", ACTIONS)
def test_extra_control_unavailable(gw, client, monkeypatch, action, state):
    ha = FakeHA(gw, monkeypatch)
    ha.missing = state == "missing"
    if state != "missing":
        ha.override = state
    payload = cmd(action)
    status, result = client(action, body=payload)
    if action in ("flash_lights", "honk_horn") and state == "unknown":
        # A never-pressed HA button is available and can be pressed for the first time.
        assert status == 200, result
        assert len(ha.posts()) == 1
        return
    assert status == 409 and result["error"] == EXPECTED[action][4], result
    assert result["ok"] is False
    assert ha.posts() == []
    assert audit_events(gw, client, "command_ok") == []
    assert len(audit_events(gw, client, "command_failed")) == 1


@pytest.mark.parametrize("action", ACTIONS)
def test_extra_control_service_error(gw, client, monkeypatch, action):
    ha = FakeHA(gw, monkeypatch)
    ha.error = True
    status, result = client(action, body=cmd(action))
    assert status == 502 and result["error"] == "upstream_error"
    assert len(ha.posts()) == 1
    assert audit_events(gw, client, "command_ok") == []


@pytest.mark.parametrize("action", ACTIONS)
def test_extra_control_asleep_without_wake(gw, client, monkeypatch, action):
    ha = FakeHA(gw, monkeypatch)
    ha.asleep = True
    status, result = client(action, body=cmd(action, allow_wake=False))
    assert status == 409 and result["error"] == "vehicle_asleep"
    assert ha.posts() == []
    status, result = client(action, body=cmd(action, allow_wake=True))
    assert status == 200 and result["woke_car"] is True
    assert len(ha.posts()) == 1


@pytest.mark.parametrize("level,option", [(0, "off"), (1, "low"), (2, "medium"), (3, "high")])
def test_seat_heat_levels(gw, client, monkeypatch, level, option):
    ha = FakeHA(gw, monkeypatch)
    status, result = client("seat_heat_driver", body=cmd("seat_heat_driver", level=level))
    assert status == 200, result
    assert ha.posts() == [("POST", "/api/services/select/select_option",
                           {"entity_id": "select.test_vehicle_seat_heater_front_left", "option": option})]


@pytest.mark.parametrize("level", ["missing", None, -1, 4, 1.0, 1.5, "2", True, False, [], {}])
def test_seat_heat_invalid_level(gw, client, monkeypatch, level):
    ha = FakeHA(gw, monkeypatch)
    payload = cmd("seat_heat_driver", level=level)
    if isinstance(level, str) and level == "missing":
        payload.pop("level")
    status, result = client("seat_heat_driver", body=payload)
    assert status == 400, result
    assert result["ok"] is False and result["error"] == "invalid_request"
    assert result["message"] == "level must be an integer from 0 to 3."
    assert ha.calls == []


@pytest.mark.parametrize("options", [[], ["off"], None])
def test_seat_heat_missing_option(gw, client, monkeypatch, options):
    ha = FakeHA(gw, monkeypatch)
    ha.options = options
    status, result = client("seat_heat_driver", body=cmd("seat_heat_driver"))
    assert status == 409 and result["error"] == "seat_heat_unavailable"
    assert ha.posts() == []


def test_seat_heat_uses_entity_option_spelling(gw, client, monkeypatch):
    ha = FakeHA(gw, monkeypatch)
    ha.options = ["Off", "Low", "Medium", "High"]
    status, _ = client("seat_heat_driver", body=cmd("seat_heat_driver", level=3))
    assert status == 200
    assert ha.posts()[0][2]["option"] == "High"


@pytest.mark.parametrize("action", ACTIONS)
def test_extra_control_mock_and_unavailable_toggle(gw, client, action):
    mock = gw.BACKEND_IMPL
    family = EXPECTED[action][4][:-len("_unavailable")]
    toggle = gw.ctl_handle({"op": "mock_unavailable", "family": family})
    assert toggle == {"ok": True, "family": family, "unavailable": True}
    try:
        status, result = client(action, body=cmd(action))
        assert status == 409 and result["error"] == EXPECTED[action][4]
        assert toggle["unavailable"] is True
    finally:
        gw.ctl_handle({"op": "mock_unavailable", "family": family, "unavailable": False})

    # Clear the cooldown left by the failed attempt in this isolated test database.
    with gw.store().lock:
        gw.store().db.execute("DELETE FROM hits WHERE kind='cmd_action' AND key=?", (f"{client.device}|{action}",))
    status, result = client(action, body=cmd(action))
    assert status == 200, result
    state = mock.snapshot()
    controls = state.get("controls", {})
    if action in ("flash_lights", "honk_horn"):
        assert controls[action] >= 1
    elif action == "seat_heat_driver":
        assert controls[action] == 2
    elif action in ("sentry_on", "sentry_off"):
        assert state["sentry_on"] is (action == "sentry_on")
    else:
        expected_on = action.endswith("_open") or action.endswith("_on") or action in ("charge_start", "windows_vent")
        assert controls[family] is expected_on


@pytest.mark.parametrize("action", ["honk", "horn", "window_open", "seat_heat_passenger", "frunk_close", "unknown_control"])
def test_unknown_extra_controls_rejected(gw, client, monkeypatch, action):
    ha = FakeHA(gw, monkeypatch)
    status, result = client(action, body=cmd(action))
    assert status == 403 and result["error"] == "command_not_allowed"
    assert ha.calls == []


@pytest.mark.parametrize("auth", ["none", "bad"])
@pytest.mark.parametrize("action", ACTIONS)
def test_extra_controls_require_signature(gw, client, monkeypatch, action, auth):
    ha = FakeHA(gw, monkeypatch)
    status, result = client(action, auth=auth, body=cmd(action))
    assert status == 401 and result["error"] == "invalid_signature"
    assert ha.calls == []
    assert gw.ctl_handle({"op": "mock_unavailable", "family": "windows"}) == {"ok": False, "error": "unknown_op"}
