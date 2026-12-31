"""Fleet backend tests against mocked Fleet API, auth and tesla-http-proxy. No live car."""
import datetime
import json
import os
import ssl
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

# Synthetic VIN assembled from placeholders.
VIN = "".join(["EXAMPLE", "0" * 10])


def _make_ca(directory: Path, cn: str) -> tuple[Path, Path, str]:
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, cn)])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=30))
        .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .add_extension(x509.KeyUsage(digital_signature=True, content_commitment=False, key_encipherment=False, data_encipherment=False, key_agreement=False, key_cert_sign=True, crl_sign=True, encipher_only=False, decipher_only=False), critical=True)
        .sign(key, hashes.SHA256())
    )
    ca = directory / (cn.replace(" ", "_") + ".crt")
    ca.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    server_key = ec.generate_private_key(ec.SECP256R1())
    server_name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "localhost")])
    server_cert = (
        x509.CertificateBuilder()
        .subject_name(server_name)
        .issuer_name(name)
        .public_key(server_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=30))
        .add_extension(x509.SubjectAlternativeName([x509.DNSName("localhost"), x509.IPAddress(__import__("ipaddress").ip_address("127.0.0.1"))]), critical=False)
        .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(key.public_key()), critical=False)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(server_key.public_key()), critical=False)
        .sign(key, hashes.SHA256())
    )
    cert_path = directory / (cn.replace(" ", "_") + ".server.crt")
    key_path = directory / (cn.replace(" ", "_") + ".server.key")
    cert_path.write_bytes(server_cert.public_bytes(serialization.Encoding.PEM))
    key_path.write_bytes(server_key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.TraditionalOpenSSL, serialization.NoEncryption()))
    fp = cert.fingerprint(hashes.SHA256()).hex()
    return ca, cert_path, key_path, fp


class Recorder:
    def __init__(self):
        self.calls = []
        self.vehicle_state = "online"
        self.command_status = 200
        self.command_body = {"response": {"result": True, "reason": ""}}
        self.location = True
        self.refresh_count = 0
        self.refresh_token = "seed-refresh"
        self.paired = True


def _handler(rec: Recorder, role: str):
    class H(BaseHTTPRequestHandler):
        def log_message(self, *args):
            return

        def _read(self):
            n = int(self.headers.get("Content-Length") or 0)
            return self.rfile.read(n) if n else b""

        def _send(self, status, obj):
            raw = json.dumps(obj).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self):
            self._dispatch()

        def do_POST(self):
            self._dispatch()

        def _dispatch(self):
            body = self._read()
            rec.calls.append((role, self.command, self.path, body.decode() if body else ""))
            path = urllib.parse.urlsplit(self.path).path
            if role == "auth":
                rec.refresh_count += 1
                form = urllib.parse.parse_qs(body.decode())
                if form.get("refresh_token", [""])[0] != rec.refresh_token:
                    self._send(401, {"error": "invalid_refresh"})
                    return
                rec.refresh_token = f"rotated-{rec.refresh_count}"
                self._send(200, {"access_token": "access-token", "refresh_token": rec.refresh_token, "expires_in": 3600})
                return
            if path == "/api/1/vehicles":
                self._send(200, {"response": [{"vin": VIN, "state": rec.vehicle_state, "id_s": "1"}]})
                return
            if path.endswith("/vehicle_data"):
                if rec.vehicle_state != "online":
                    self._send(408, {"error": "vehicle unavailable: vehicle is offline or asleep"})
                    return
                drive = {"timestamp": 1767000000000}
                if rec.location:
                    drive["latitude"] = 10.5
                    drive["longitude"] = -20.5
                self._send(200, {"response": {
                    "state": "online",
                    "charge_state": {"battery_level": 66, "battery_range": 210.4, "charging_state": "Disconnected"},
                    "climate_state": {"is_climate_on": False, "inside_temp": 12.2, "outside_temp": 3.3, "defrost_mode": 0},
                    "vehicle_state": {"locked": True, "sentry_mode": False, "rt": 0, "ft": 0},
                    "drive_state": drive,
                }})
                return
            if path.endswith("/wake_up"):
                rec.vehicle_state = "online"
                self._send(200, {"response": {"state": "online"}})
                return
            if "/command/" in path:
                self._send(rec.command_status, rec.command_body)
                return
            if path == "/api/1/vehicles/fleet_status":
                self._send(200, {"response": {"key_paired_vins": [VIN] if rec.paired else [], "unpaired_vins": [] if rec.paired else [VIN]}})
                return
            self._send(404, {"error": "missing"})
    return H


@pytest.fixture
def fleet(tmp_path, monkeypatch):
    rec = Recorder()
    ca, cert, key, fp = _make_ca(tmp_path, "VehicleWatch example proxy CA")
    auth = ThreadingHTTPServer(("127.0.0.1", 0), _handler(rec, "auth"))
    api = ThreadingHTTPServer(("127.0.0.1", 0), _handler(rec, "fleet"))
    proxy = ThreadingHTTPServer(("127.0.0.1", 0), _handler(rec, "proxy"))
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(cert, key)
    proxy.socket = ctx.wrap_socket(proxy.socket, server_side=True)
    for srv in (auth, api, proxy):
        threading.Thread(target=srv.serve_forever, daemon=True).start()
    seed = tmp_path / "seed.json"
    seed.write_text(json.dumps({
        "refresh_token": "seed-refresh",
        "client_id": "client-placeholder",
        "base_url": f"http://127.0.0.1:{api.server_address[1]}",
        "updated_at": "2026-12-31T00:00:00Z",
    }))
    monkeypatch.setenv("VWG_DATA_DIR", str(tmp_path))
    monkeypatch.setenv("VWG_FLEET_TOKEN_STORE", str(tmp_path / "fleet-tokens.json"))
    monkeypatch.setenv("VWG_FLEET_SEED_FILE", str(seed))
    monkeypatch.setenv("VWG_FLEET_STATUS_CACHE", str(tmp_path / "cache.json"))
    monkeypatch.setenv("VWG_FLEET_AUTH_BASE_URL", f"http://127.0.0.1:{auth.server_address[1]}")
    monkeypatch.setenv("VWG_FLEET_BASE_URL", f"http://127.0.0.1:{api.server_address[1]}")
    monkeypatch.setenv("VWG_FLEET_PROXY_URL", f"https://127.0.0.1:{proxy.server_address[1]}")
    monkeypatch.setenv("VWG_FLEET_PROXY_CA_FILE", str(ca))
    monkeypatch.setenv("VWG_FLEET_PROXY_CA_SHA256", fp)
    monkeypatch.setenv("VWG_FLEET_PROXY_CA_SUBJECT", "VehicleWatch example proxy CA")
    monkeypatch.setenv("VWG_FLEET_VIN_SUFFIX", VIN[-6:])
    monkeypatch.setenv("VWG_FLEET_STATUS_TTL_SECONDS", "0")
    import importlib
    import fleet_backend
    importlib.reload(fleet_backend)
    backend = fleet_backend.FleetBackend()
    yield backend, rec, tmp_path, fleet_backend
    for srv in (auth, api, proxy):
        srv.shutdown()


def commands(rec):
    out = []
    for role, method, path, body in rec.calls:
        if role == "proxy" and "/command/" in path:
            endpoint = path.rsplit("/", 1)[-1]
            out.append((endpoint, json.loads(body) if body else {}))
    return out


def test_status_online_reads_vehicle_data_and_does_not_wake(fleet):
    backend, rec, tmp, mod = fleet
    snap = backend.snapshot()
    assert snap["asleep"] is False
    assert snap["battery_pct"] == 66
    assert snap["locked"] is True
    assert not any(path.endswith("/wake_up") for _, _, path, _ in rec.calls)
    assert any(role == "fleet" and "/vehicle_data" in path for role, _, path, _ in rec.calls)


def test_status_asleep_does_not_request_vehicle_data_or_wake(fleet):
    backend, rec, tmp, mod = fleet
    rec.vehicle_state = "asleep"
    snap = backend.snapshot()
    assert snap["asleep"] is True
    assert not any("/vehicle_data" in path or path.endswith("/wake_up") for _, _, path, _ in rec.calls)


def test_refresh_rotation_is_saved_before_use(fleet):
    backend, rec, tmp, mod = fleet
    backend.snapshot()
    stored = json.loads((tmp / "fleet-tokens.json").read_text())
    assert stored["refresh_token"] == "rotated-1"
    assert stored["refresh_token"] != "seed-refresh"
    mode = (tmp / "fleet-tokens.json").stat().st_mode & 0o777
    assert mode == 0o600


def test_resync_adopts_new_seed(fleet):
    backend, rec, tmp, mod = fleet
    backend.snapshot()
    seed = Path(os.environ["VWG_FLEET_SEED_FILE"])
    data = json.loads(seed.read_text())
    data["refresh_token"] = "seed-refresh-2"
    data["updated_at"] = "2026-12-31T12:00:00Z"
    seed.write_text(json.dumps(data))
    rec.refresh_token = "seed-refresh-2"
    backend._access = None
    backend.snapshot()
    stored = json.loads((tmp / "fleet-tokens.json").read_text())
    assert stored["refresh_token"].startswith("rotated-")
    assert stored["seed_fingerprint"]


@pytest.mark.parametrize("action,endpoint,body", [
    ("lock", "door_lock", {}),
    ("unlock", "door_unlock", {}),
    ("climate_on", "auto_conditioning_start", {}),
    ("climate_off", "auto_conditioning_stop", {}),
    ("defrost_on", "set_preconditioning_max", {"on": True}),
    ("defrost_off", "set_preconditioning_max", {"on": False}),
    ("trunk_toggle", "actuate_trunk", {"which_trunk": "rear"}),
    ("frunk_open", "actuate_trunk", {"which_trunk": "front"}),
    ("flash_lights", "flash_lights", {}),
    ("honk_horn", "honk_horn", {}),
    ("charge_port_open", "charge_port_door_open", {}),
    ("charge_port_close", "charge_port_door_close", {}),
    ("charge_start", "charge_start", {}),
    ("charge_stop", "charge_stop", {}),
    ("sentry_on", "set_sentry_mode", {"on": True}),
    ("sentry_off", "set_sentry_mode", {"on": False}),
    ("steering_wheel_heat_on", "remote_steering_wheel_heater_request", {"on": True}),
    ("steering_wheel_heat_off", "remote_steering_wheel_heater_request", {"on": False}),
    ("pet_mode_on", "set_climate_keeper_mode", {"climate_keeper_mode": 2}),
    ("pet_mode_off", "set_climate_keeper_mode", {"climate_keeper_mode": 0}),
    ("bioweapon_mode_on", "set_bioweapon_mode", {"on": True, "manual_override": True}),
    ("bioweapon_mode_off", "set_bioweapon_mode", {"on": False, "manual_override": True}),
])
def test_command_mapping(fleet, action, endpoint, body):
    backend, rec, tmp, mod = fleet
    snap = backend.snapshot()
    snap["climate_on"] = True
    backend.execute(action, None, snap)
    assert commands(rec) == [(endpoint, body)]
    assert not any(path.endswith("/wake_up") for _, _, path, _ in rec.calls)


def test_location_commands(fleet):
    backend, rec, tmp, mod = fleet
    snap = backend.snapshot()
    snap["climate_on"] = True
    backend.execute("garage_homelink", None, snap)
    backend.execute("windows_vent", None, snap)
    backend.execute("windows_close", None, snap)
    backend.execute("seat_heat_driver", None, snap, level=2)
    assert commands(rec) == [
        ("trigger_homelink", {"lat": 10.5, "lon": -20.5}),
        ("window_control", {"command": "vent", "lat": 10.5, "lon": -20.5}),
        ("window_control", {"command": "close", "lat": 10.5, "lon": -20.5}),
        ("remote_seat_heater_request", {"seat_position": 0, "seat_heater_level": 2, "heater": 0, "level": 2}),
    ]


def test_frunk_skip_when_cached_open(fleet):
    backend, rec, tmp, mod = fleet
    snap = backend.snapshot()
    snap["frunk_open"] = True
    backend.execute("frunk_open", None, snap)
    assert commands(rec) == []


def test_missing_location(fleet):
    backend, rec, tmp, mod = fleet
    rec.location = False
    snap = backend.snapshot()
    with pytest.raises(mod.FleetError) as exc:
        backend.execute("garage_homelink", None, snap)
    assert exc.value.code == "homelink_unavailable"
    assert exc.value.status == 409
    with pytest.raises(mod.FleetError) as exc:
        backend.execute("windows_vent", None, snap)
    assert exc.value.code == "windows_unavailable"


def test_refused_reason(fleet):
    backend, rec, tmp, mod = fleet
    snap = backend.snapshot()
    rec.command_status = 200
    rec.command_body = {"response": {"result": False, "reason": "car could not execute command: door_open"}}
    with pytest.raises(mod.FleetError) as exc:
        backend.execute("climate_on", None, snap)
    assert exc.value.code == "vehicle_refused"
    assert exc.value.status == 409
    assert "door_open" in exc.value.message


def test_asleep_command_408(fleet):
    backend, rec, tmp, mod = fleet
    snap = backend.snapshot()
    rec.command_status = 408
    rec.command_body = {"error": "vehicle unavailable: vehicle is offline or asleep"}
    with pytest.raises(mod.FleetError) as exc:
        backend.execute("lock", None, snap)
    assert exc.value.code == "vehicle_asleep"
    assert exc.value.status == 409


def test_key_not_paired(fleet):
    backend, rec, tmp, mod = fleet
    snap = backend.snapshot()
    rec.command_status = 412
    rec.command_body = {"error": "virtual key not paired"}
    with pytest.raises(mod.FleetError) as exc:
        backend.execute("lock", None, snap)
    assert exc.value.code == "key_not_paired"
    assert exc.value.status == 409


def test_other_upstream(fleet):
    backend, rec, tmp, mod = fleet
    snap = backend.snapshot()
    rec.command_status = 500
    rec.command_body = {"error": "proxy exploded"}
    with pytest.raises(mod.FleetError) as exc:
        backend.execute("lock", None, snap)
    assert exc.value.code == "upstream_error"
    assert exc.value.status == 502


def test_asleep_without_allow_wake_does_not_wake(fleet):
    backend, rec, tmp, mod = fleet
    rec.vehicle_state = "asleep"
    snap = {"frunk_open": False}
    with pytest.raises(mod.FleetError) as exc:
        backend.execute("lock", None, snap, allow_wake=False)
    assert exc.value.code == "vehicle_asleep"
    assert not any(path.endswith("/wake_up") for _, _, path, _ in rec.calls)


def test_wrong_ca_rejected(fleet, tmp_path):
    backend, rec, tmp, mod = fleet
    old, _, _, _ = _make_ca(tmp_path, "VehicleWatch example old proxy CA")
    backend.ca_path = str(old)
    backend._ssl = None
    snap_error = None
    try:
        backend.snapshot()
        backend.execute("lock", None, {"frunk_open": False})
    except mod.FleetError as exc:
        snap_error = exc
    assert snap_error is not None
    assert snap_error.code == "upstream_error"
    assert commands(rec) == []


def _start_gateway(tmp_path, monkeypatch, backend_name="mock"):
    import base64
    import importlib.util
    import sys
    import uuid
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec

    monkeypatch.setenv("VWG_BACKEND", backend_name)
    monkeypatch.setenv("VWG_DATA_DIR", str(tmp_path / "gw"))
    monkeypatch.setenv("VWG_COMMANDS_ENABLED", "1")
    (tmp_path / "gw").mkdir()
    spec = importlib.util.spec_from_file_location("vwg_fleet_http", Path(__file__).resolve().parents[1] / "gateway.py")
    mod = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = mod
    spec.loader.exec_module(mod)
    mod.STORE = mod.Store(mod.DB_PATH)
    server = mod.GatewayHTTPServer(("127.0.0.1", 0), mod.GatewayRequestHandler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    key = ec.generate_private_key(ec.SECP256R1())
    spki = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    device = mod.generate_device_id()
    with mod.store().lock:
        mod.store().db.execute(
            "INSERT INTO devices (device_id, device_label, public_key_spki_b64, created_at) VALUES (?,?,?,?)",
            (device, "Isolated test", base64.b64encode(spki).decode(), mod.time.time()),
        )

    def b64url(data):
        return base64.urlsafe_b64encode(data).decode().rstrip("=")

    def send(action, body=None, signed=True):
        import urllib.request, urllib.error
        path = "/v1/commands/" + action
        payload = body if body is not None else {"allow_wake": True, "idempotency_key": str(uuid.uuid4())}
        raw = json.dumps(payload).encode()
        headers = {"Content-Type": "application/json"}
        if signed:
            ts = str(int(mod.time.time()))
            nonce = str(uuid.uuid4())
            sig = key.sign(mod.canonical_string("POST", path, raw, ts, nonce).encode(), ec.ECDSA(hashes.SHA256()))
            headers.update({
                "X-Watch-Device": device,
                "X-Watch-Timestamp": ts,
                "X-Watch-Nonce": nonce,
                "X-Watch-Signature": b64url(sig),
            })
        req = urllib.request.Request(f"http://127.0.0.1:{server.server_address[1]}" + path, data=raw, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    return mod, server, send


def test_http_pet_and_bioweapon_and_unknown(tmp_path, monkeypatch):
    mod, server, send = _start_gateway(tmp_path, monkeypatch, "mock")
    try:
        for action in ("pet_mode_on", "pet_mode_off", "bioweapon_mode_on", "bioweapon_mode_off"):
            status, body = send(action)
            assert status == 200, body
            assert body["ok"] is True
            assert body["action"] == action
        status, body = send("not_a_command")
        assert status == 403
        assert body["error"] == "command_not_allowed"
        status, body = send("pet_mode_on", signed=False)
        assert status == 401
        assert body["error"] == "invalid_signature"
    finally:
        server.shutdown()


def test_http_fleet_error_mapping(tmp_path, monkeypatch, fleet):
    backend, rec, tmp, fb = fleet
    mod, server, send = _start_gateway(tmp_path, monkeypatch, "mock")
    try:
        mod.BACKEND_IMPL = backend
        rec.command_body = {"response": {"result": False, "reason": "door_open"}}
        status, body = send("climate_on")
        assert status == 409
        assert body["error"] == "vehicle_refused"
        assert "door_open" in body["message"]
        assert body["ok"] is False

        rec.command_status = 412
        rec.command_body = {"error": "virtual key not paired"}
        status, body = send("lock")
        assert (status, body["error"]) == (409, "key_not_paired")

        rec.command_status = 408
        rec.command_body = {"error": "vehicle is offline or asleep"}
        status, body = send("unlock")
        assert (status, body["error"]) == (409, "vehicle_asleep")

        rec.command_status = 500
        rec.command_body = {"error": "boom"}
        status, body = send("honk_horn")
        assert (status, body["error"]) == (502, "upstream_error")

        rec.command_status = 200
        rec.command_body = {"response": {"result": True}}
        rec.location = False
        backend.ttl = 0
        status, body = send("garage_homelink")
        assert (status, body["error"]) == (409, "homelink_unavailable")
        status, body = send("windows_close")
        assert (status, body["error"]) == (409, "windows_unavailable")
    finally:
        server.shutdown()


def test_heat_refused_when_climate_off(fleet):
    backend, rec, tmp, mod = fleet
    snap = backend.snapshot()
    assert snap["climate_on"] is False

    with pytest.raises(mod.FleetError) as exc:
        backend.execute("steering_wheel_heat_on", None, snap)
    assert exc.value.code == "vehicle_refused"
    assert exc.value.status == 409
    assert exc.value.message == "Car refused: climate_off"

    with pytest.raises(mod.FleetError) as exc:
        backend.execute("seat_heat_driver", None, snap, level=2)
    assert exc.value.code == "vehicle_refused"
    assert exc.value.status == 409
    assert exc.value.message == "Car refused: climate_off"

    # Never sends a command or auto-starts climate.
    assert commands(rec) == []


def test_heat_off_allowed_when_climate_off(fleet):
    backend, rec, tmp, mod = fleet
    snap = backend.snapshot()
    assert snap["climate_on"] is False
    backend.execute("steering_wheel_heat_off", None, snap)
    backend.execute("seat_heat_driver", None, snap, level=0)
    assert commands(rec) == [
        ("remote_steering_wheel_heater_request", {"on": False}),
        ("remote_seat_heater_request", {"seat_position": 0, "seat_heater_level": 0, "heater": 0, "level": 0}),
    ]


@pytest.mark.parametrize("on_action", ["climate_on", "defrost_on", "pet_mode_on", "bioweapon_mode_on"])
def test_climate_on_updates_cache_for_immediate_heat(fleet, on_action):
    backend, rec, tmp, mod = fleet
    backend.ttl = 30.0
    snap = backend.snapshot()
    assert snap["climate_on"] is False
    backend.execute(on_action, None, snap)
    snap2 = backend.snapshot()
    assert snap2["climate_on"] is True
    backend.execute("steering_wheel_heat_on", None, snap2)
    backend.execute("seat_heat_driver", None, snap2, level=3)
    sent = [ep for ep, _ in commands(rec)]
    assert "remote_steering_wheel_heater_request" in sent
    assert "remote_seat_heater_request" in sent


@pytest.mark.parametrize("off_action", ["climate_off", "pet_mode_off"])
def test_climate_off_updates_cache_for_immediate_heat_refusal(fleet, off_action):
    backend, rec, tmp, mod = fleet
    backend.ttl = 30.0
    snap = backend.snapshot()
    backend.execute("climate_on", None, snap)
    assert backend.snapshot()["climate_on"] is True
    backend.execute(off_action, None, backend.snapshot())
    snap_off = backend.snapshot()
    assert snap_off["climate_on"] is False
    with pytest.raises(mod.FleetError) as exc:
        backend.execute("steering_wheel_heat_on", None, snap_off)
    assert exc.value.code == "vehicle_refused"
    assert exc.value.message == "Car refused: climate_off"


def test_upstream_hvac_off_normalized_to_climate_off(fleet):
    backend, rec, tmp, mod = fleet
    snap = backend.snapshot()
    snap["climate_on"] = True
    rec.command_body = {"response": {"result": False, "reason": "car could not execute command: not_allowed_when_hvac_off"}}
    with pytest.raises(mod.FleetError) as exc:
        backend.execute("steering_wheel_heat_on", None, snap)
    assert exc.value.code == "vehicle_refused"
    assert exc.value.status == 409
    assert exc.value.message == "Car refused: climate_off"


def test_http_heat_climate_off_and_audit_reason_level(tmp_path, monkeypatch, fleet):
    backend, rec, tmp, fb = fleet
    mod, server, send = _start_gateway(tmp_path, monkeypatch, "mock")
    try:
        mod.BACKEND_IMPL = backend
        status, body = send("steering_wheel_heat_on")
        assert status == 409
        assert body["error"] == "vehicle_refused"
        assert body["reason"] == "climate_off"
        assert body["message"] == "Car refused: climate_off"

        status, body = send("seat_heat_driver", body={"allow_wake": True, "idempotency_key": "seat-off-1", "level": 2})
        assert status == 409
        assert body["error"] == "vehicle_refused"
        assert body["reason"] == "climate_off"

        rows = [json.loads(line) for line in Path(mod.AUDIT_PATH).read_text().splitlines()]
        failed = [r for r in rows if r.get("event") == "command_failed"]
        wheel_fail = [r for r in failed if r.get("action") == "steering_wheel_heat_on"][-1]
        seat_fail = [r for r in failed if r.get("action") == "seat_heat_driver"][-1]
        assert wheel_fail["reason"] == "Car refused: climate_off"
        assert seat_fail["reason"] == "Car refused: climate_off"
        assert seat_fail["level"] == 2
    finally:
        server.shutdown()


def test_custom_ca_subject(fleet, monkeypatch):
    backend, rec, tmp, mod = fleet
    ca, _, _, fp = _make_ca(tmp, "Custom operator CA")
    monkeypatch.setenv("VWG_FLEET_PROXY_CA_FILE", str(ca))
    monkeypatch.setenv("VWG_FLEET_PROXY_CA_SHA256", fp)

    # The fingerprint matches, but the certificate subject does not.
    with pytest.raises(mod.FleetError) as exc:
        mod.FleetBackend()._proxy_context()
    assert exc.value.code == "upstream_error"

    monkeypatch.setenv("VWG_FLEET_PROXY_CA_SUBJECT", "Custom operator CA")
    assert mod.FleetBackend()._proxy_context() is not None

    # Removing the fingerprint pin falls back to the rejecting placeholder.
    monkeypatch.delenv("VWG_FLEET_PROXY_CA_SHA256")
    with pytest.raises(mod.FleetError) as exc:
        mod.FleetBackend()._proxy_context()
    assert exc.value.code == "upstream_error"
