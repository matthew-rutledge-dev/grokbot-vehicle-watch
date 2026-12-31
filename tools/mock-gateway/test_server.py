"""Contract tests for the local v1 mock gateway."""

from __future__ import annotations

import base64
import json
import sys
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

import pytest
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

sys.path.insert(0, str(Path(__file__).resolve().parent))

from server import (  # noqa: E402
    EMPTY_BODY_SHA256_HEX,
    GatewayHTTPServer,
    b64url_encode,
    body_sha256_hex,
    build_server,
    canonical_string,
)

PAIRING_CODE = "TEST-CODE"


class FakeClock:
    def __init__(self, start: float = 1_767_000_000.0) -> None:
        self._now = start

    def __call__(self) -> float:
        return self._now

    def advance(self, seconds: float) -> None:
        self._now += seconds


class WatchKey:
    def __init__(self) -> None:
        self.private_key = ec.generate_private_key(ec.SECP256R1())
        spki = self.private_key.public_key().public_bytes(
            encoding=serialization.Encoding.DER,
            format=serialization.PublicFormat.SubjectPublicKeyInfo,
        )
        self.public_key_spki_b64 = base64.b64encode(spki).decode("ascii")

    def sign(self, canonical: bytes) -> str:
        der = self.private_key.sign(canonical, ec.ECDSA(hashes.SHA256()))
        signature = b64url_encode(der)
        assert "=" not in signature
        assert "+" not in signature
        assert "/" not in signature
        return signature


class GatewayClient:
    def __init__(self, base_url: str, clock: FakeClock) -> None:
        self.base_url = base_url.rstrip("/")
        self.clock = clock
        self.device_id: str | None = None
        self.key = WatchKey()
        self._nonce_counter = 0

    def next_nonce(self) -> str:
        self._nonce_counter += 1
        raw = self._nonce_counter.to_bytes(16, "big")
        return b64url_encode(raw)

    def request(
        self,
        method: str,
        path: str,
        body: bytes | None = None,
        headers: dict[str, str] | None = None,
        sign: bool = False,
        timestamp: int | None = None,
        nonce: str | None = None,
        signature: str | None = None,
        device_id: str | None = None,
    ) -> tuple[int, dict, dict[str, str]]:
        payload = body if body is not None else b""
        req_headers = {"Accept": "application/json"}
        if payload:
            req_headers["Content-Type"] = "application/json; charset=utf-8"
        if headers:
            req_headers.update(headers)
        if sign:
            ts = str(timestamp if timestamp is not None else int(self.clock()))
            nonce_value = nonce if nonce is not None else self.next_nonce()
            canonical = canonical_string(method, path, payload, ts, nonce_value).encode("utf-8")
            req_headers["X-Watch-Device"] = device_id or self.device_id or ""
            req_headers["X-Watch-Timestamp"] = ts
            req_headers["X-Watch-Nonce"] = nonce_value
            req_headers["X-Watch-Signature"] = signature or self.key.sign(canonical)
        request = urllib.request.Request(
            self.base_url + path,
            data=payload if method != "GET" else None,
            headers=req_headers,
            method=method,
        )
        try:
            with urllib.request.urlopen(request, timeout=5) as response:
                raw = response.read()
                return response.status, json.loads(raw.decode("utf-8")), dict(response.headers)
        except urllib.error.HTTPError as error:
            raw = error.read()
            parsed = json.loads(raw.decode("utf-8")) if raw else {}
            return error.code, parsed, dict(error.headers)

    def enroll(self, pairing_code: str = PAIRING_CODE, public_key: str | None = None) -> tuple[int, dict]:
        body = json.dumps(
            {
                "pairing_code": pairing_code,
                "device_label": "My Watch",
                "public_key_spki_b64": public_key or self.key.public_key_spki_b64,
            }
        ).encode("utf-8")
        status, payload, _ = self.request("POST", "/v1/enroll", body=body)
        if status == 201:
            self.device_id = payload["device_id"]
        return status, payload


@pytest.fixture
def clock() -> FakeClock:
    return FakeClock()


@pytest.fixture
def gateway(clock: FakeClock):
    server: GatewayHTTPServer = build_server(
        host="127.0.0.1",
        port=0,
        pairing_code=PAIRING_CODE,
        clock=clock,
    )
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    host, port = server.server_address[:2]
    client = GatewayClient(f"http://{host}:{port}", clock)
    try:
        yield server, client, clock
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


def enroll_ok(client: GatewayClient) -> str:
    status, payload = client.enroll()
    assert status == 201
    assert payload["ok"] is True
    assert payload["vehicle_alias"] == "My Vehicle"
    assert payload["device_id"].startswith("dev_")
    assert payload["server_time"].endswith("Z")
    return payload["device_id"]


def command_body(temp_c: float | None = None, allow_wake: bool = True, key: str | None = None) -> bytes:
    payload = {
        "allow_wake": allow_wake,
        "idempotency_key": key or f"11111111-1111-4111-8111-{int(time.time() * 1000) % 10**12:012d}",
    }
    if temp_c is not None:
        payload["temp_c"] = temp_c
    return json.dumps(payload, separators=(",", ":")).encode("utf-8")


def test_health_is_unauthenticated(gateway) -> None:
    _, client, _ = gateway
    status, payload, headers = client.request("GET", "/v1/health")
    assert status == 200
    assert payload == {"ok": True}
    assert "Date" in headers


def test_canonical_get_status_matches_kotlin_client() -> None:
    canonical = canonical_string("get", "/v1/status", b"", "1767000000", "placeholder-nonce")
    assert canonical.count("\n") == 4
    assert not canonical.endswith("\n")
    assert canonical == f"GET\n/v1/status\n{EMPTY_BODY_SHA256_HEX}\n1767000000\nplaceholder-nonce"
    assert body_sha256_hex(b"") == EMPTY_BODY_SHA256_HEX


def test_canonical_post_hashes_exact_raw_body() -> None:
    body = b'{"allow_wake":true,"idempotency_key":"11111111-1111-4111-8111-111111111111"}'
    canonical = canonical_string("post", "/v1/commands/climate_on", body, "1767000100", "post-nonce")
    assert canonical == (
        f"POST\n/v1/commands/climate_on\n{body_sha256_hex(body)}\n1767000100\npost-nonce"
    )
    assert body_sha256_hex(body) != EMPTY_BODY_SHA256_HEX


def test_enroll_accepts_p256_spki_and_returns_contract_payload(gateway) -> None:
    _, client, _ = gateway
    status, payload = client.enroll()
    assert status == 201
    assert payload["ok"] is True
    assert payload["vehicle_alias"] == "My Vehicle"
    assert "device_id" in payload
    assert "server_time" in payload


def test_enroll_rejects_non_p256_public_key(gateway) -> None:
    _, client, _ = gateway
    status, payload = client.enroll(public_key=base64.b64encode(b"not-a-key").decode("ascii"))
    assert status == 400
    assert payload["ok"] is False


def test_pairing_code_is_single_use(gateway) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    other = GatewayClient(client.base_url, client.clock)
    status, payload = other.enroll()
    assert status == 401
    assert payload["ok"] is False


def test_pairing_code_expires_after_ttl(gateway) -> None:
    _, client, clock = gateway
    clock.advance(301)
    status, payload = client.enroll()
    assert status == 401
    assert payload["ok"] is False


def test_pairing_code_locks_after_five_failures(gateway) -> None:
    server, client, _ = gateway
    for _ in range(5):
        status, payload = client.enroll(pairing_code="WRONG-CODE")
        assert status == 401
        assert payload["ok"] is False
    state_status, state, _ = client.request("GET", "/admin/state")
    assert state_status == 200
    assert state["pairing_active"] is False
    assert state["pairing_failures"] == 5
    status, payload = client.enroll(pairing_code=PAIRING_CODE)
    assert status in {401, 429}
    assert payload["ok"] is False
    assert server.state.pairing is not None
    assert server.state.pairing.consumed is True


def test_signed_status_verifies_real_p256_signature(gateway) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    status, payload, _ = client.request("GET", "/v1/status", sign=True)
    assert status == 200
    assert payload["ok"] is True
    assert payload["asleep"] is False
    for field in (
        "updated_at",
        "stale_seconds",
        "battery_pct",
        "range_mi",
        "charging_state",
        "locked",
        "climate_on",
        "inside_temp_c",
        "outside_temp_c",
        "defrost_on",
        "sentry_on",
        "trunk_open",
        "frunk_open",
    ):
        assert field in payload
    assert payload["battery_pct"] == 78
    assert payload["range_mi"] == 238


def test_status_is_cached_and_does_not_wake(gateway) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    asleep_status, asleep_payload, _ = client.request(
        "POST",
        "/admin/asleep",
        body=json.dumps({"asleep": True}).encode("utf-8"),
    )
    assert asleep_status == 200
    assert asleep_payload["asleep"] is True
    status, payload, _ = client.request("GET", "/v1/status", sign=True)
    assert status == 200
    assert payload["asleep"] is True
    state_status, state, _ = client.request("GET", "/admin/state")
    assert state_status == 200
    assert state["asleep"] is True


def test_bad_signature_is_rejected(gateway) -> None:
    _, client, clock = gateway
    enroll_ok(client)
    nonce = client.next_nonce()
    status, payload, _ = client.request(
        "GET",
        "/v1/status",
        sign=True,
        timestamp=int(clock()),
        nonce=nonce,
        signature=b64url_encode(b"not-a-valid-der-signature-bytes!!"),
    )
    assert status == 401
    assert payload["error"] == "invalid_signature"


def test_timestamp_skew_is_rejected(gateway) -> None:
    _, client, clock = gateway
    enroll_ok(client)
    status, payload, headers = client.request(
        "GET",
        "/v1/status",
        sign=True,
        timestamp=int(clock()) - 120,
    )
    assert status == 401
    assert payload["error"] == "timestamp_skew"
    assert payload["server_time"].endswith("Z")
    assert "Date" in headers


def test_nonce_replay_is_rejected(gateway) -> None:
    _, client, clock = gateway
    enroll_ok(client)
    nonce = client.next_nonce()
    timestamp = int(clock())
    first_status, first_payload, _ = client.request(
        "GET",
        "/v1/status",
        sign=True,
        timestamp=timestamp,
        nonce=nonce,
    )
    assert first_status == 200
    assert first_payload["ok"] is True
    second_status, second_payload, _ = client.request(
        "GET",
        "/v1/status",
        sign=True,
        timestamp=timestamp,
        nonce=nonce,
    )
    assert second_status == 401
    assert second_payload["error"] == "replay_detected"


def test_short_nonce_is_rejected(gateway) -> None:
    _, client, clock = gateway
    enroll_ok(client)
    status, payload, _ = client.request(
        "GET",
        "/v1/status",
        sign=True,
        timestamp=int(clock()),
        nonce="short",
    )
    assert status == 401
    assert payload["error"] == "invalid_signature"


def test_uuid_v4_nonce_is_accepted(gateway) -> None:
    _, client, clock = gateway
    enroll_ok(client)
    status, payload, _ = client.request(
        "GET",
        "/v1/status",
        sign=True,
        timestamp=int(clock()),
        nonce="11111111-1111-4111-8111-111111111111",
    )
    assert status == 200
    assert payload["ok"] is True


def test_revoked_device_cannot_call_signed_endpoints(gateway) -> None:
    _, client, _ = gateway
    device_id = enroll_ok(client)
    revoke_status, revoke_payload, _ = client.request(
        "POST",
        "/admin/revoke",
        body=json.dumps({"device_id": device_id}).encode("utf-8"),
    )
    assert revoke_status == 200
    assert revoke_payload["revoked"] is True
    status, payload, _ = client.request("GET", "/v1/status", sign=True)
    assert status == 401
    assert payload["error"] == "device_revoked"


@pytest.mark.parametrize(
    "action,assertion",
    [
        ("climate_on", lambda body: body["climate_on"] is True),
        ("climate_off", lambda body: body["climate_on"] is False),
        ("defrost_on", lambda body: body["defrost_on"] is True),
        ("defrost_off", lambda body: body["defrost_on"] is False),
        ("unlock", lambda body: body["locked"] is False),
        ("lock", lambda body: body["locked"] is True),
        ("trunk_toggle", lambda body: body["trunk_open"] is True),
    ],
)
def test_allowlisted_commands_update_vehicle_state(gateway, action, assertion) -> None:
    _, client, clock = gateway
    enroll_ok(client)
    if action in {"climate_off", "defrost_off", "lock"}:
        setup = {"climate_off": "climate_on", "defrost_off": "defrost_on", "lock": "unlock"}[action]
        setup_status, _, _ = client.request(
            "POST",
            f"/v1/commands/{setup}",
            body=command_body(key=f"setup-{setup}-{action}"),
            sign=True,
        )
        assert setup_status == 200
        clock.advance(6)
    status, payload, _ = client.request(
        "POST",
        f"/v1/commands/{action}",
        body=command_body(temp_c=21.0 if action == "climate_on" else None, key=f"cmd-{action}"),
        sign=True,
    )
    assert status == 200
    assert payload["ok"] is True
    assert payload["action"] == action
    assert payload["request_id"].startswith("req_")
    assert payload["woke_car"] is False
    assert payload["executed_at"].endswith("Z")
    status_code, vehicle, _ = client.request("GET", "/v1/status", sign=True)
    assert status_code == 200
    assert assertion(vehicle)


def test_climate_on_clamps_temp_c(gateway) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    status, payload, _ = client.request(
        "POST",
        "/v1/commands/climate_on",
        body=command_body(temp_c=40.0, key="clamp-hot"),
        sign=True,
    )
    assert status == 200
    assert payload["action"] == "climate_on"
    _, vehicle, _ = client.request("GET", "/v1/status", sign=True)
    assert vehicle["inside_temp_c"] == 28.0
    assert vehicle["climate_on"] is True


def test_climate_on_defaults_temp_c(gateway) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    status, _, _ = client.request(
        "POST",
        "/v1/commands/climate_on",
        body=command_body(key="default-temp"),
        sign=True,
    )
    assert status == 200
    _, vehicle, _ = client.request("GET", "/v1/status", sign=True)
    assert vehicle["inside_temp_c"] == 20.5


def test_disallowed_command_returns_403(gateway) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    status, payload, _ = client.request(
        "POST",
        "/v1/commands/frunk_toggle",
        body=command_body(key="nope"),
        sign=True,
    )
    assert status == 403
    assert payload["error"] == "command_not_allowed"


def test_asleep_command_without_wake_returns_vehicle_asleep(gateway) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    client.request("POST", "/admin/asleep", body=json.dumps({"asleep": True}).encode("utf-8"))
    status, payload, _ = client.request(
        "POST",
        "/v1/commands/unlock",
        body=command_body(allow_wake=False, key="no-wake"),
        sign=True,
    )
    assert status == 409
    assert payload["error"] == "vehicle_asleep"


def test_asleep_command_with_wake_sets_woke_car(gateway) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    client.request("POST", "/admin/asleep", body=json.dumps({"asleep": True}).encode("utf-8"))
    status, payload, _ = client.request(
        "POST",
        "/v1/commands/climate_on",
        body=command_body(allow_wake=True, key="wake-ok"),
        sign=True,
    )
    assert status == 200
    assert payload["woke_car"] is True
    _, vehicle, _ = client.request("GET", "/v1/status", sign=True)
    assert vehicle["asleep"] is False
    assert vehicle["climate_on"] is True


def test_idempotent_retry_returns_original_command_result(gateway) -> None:
    _, client, clock = gateway
    enroll_ok(client)
    body = command_body(key="same-intent")
    first_status, first_payload, _ = client.request(
        "POST",
        "/v1/commands/unlock",
        body=body,
        sign=True,
    )
    clock.advance(6)
    second_status, second_payload, _ = client.request(
        "POST",
        "/v1/commands/unlock",
        body=body,
        sign=True,
    )
    assert first_status == 200
    assert second_status == 200
    assert second_payload["request_id"] == first_payload["request_id"]
    _, vehicle, _ = client.request("GET", "/v1/status", sign=True)
    assert vehicle["locked"] is False


def test_admin_can_issue_fresh_pairing_code(gateway) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    status, payload, _ = client.request("POST", "/admin/pairing-code", body=b"{}")
    assert status == 200
    assert payload["ok"] is True
    other = GatewayClient(client.base_url, client.clock)
    enroll_status, enroll_payload = other.enroll(pairing_code=payload["pairing_code"])
    assert enroll_status == 201
    assert enroll_payload["ok"] is True


def test_fresh_pairing_code_cli_flag_round_trip() -> None:
    clock = FakeClock()
    server = build_server(host="127.0.0.1", port=0, pairing_code="ABCD-EFGH", clock=clock)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        host, port = server.server_address[:2]
        client = GatewayClient(f"http://{host}:{port}", clock)
        status, payload = client.enroll(pairing_code="ABCD-EFGH")
        assert status == 201
        assert payload["vehicle_alias"] == "My Vehicle"
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


def test_garage_homelink_signed_success_and_idempotency(gateway) -> None:
    server, client, clock = gateway
    enroll_ok(client)
    server.state.vehicle.asleep = False
    _, before, _ = client.request("GET", "/v1/status", sign=True)
    body = command_body(key="homelink-intent")
    status, payload, _ = client.request("POST", "/v1/commands/garage_homelink", body=body, sign=True)
    assert status == 200
    assert payload["ok"] is True and payload["action"] == "garage_homelink"
    clock.advance(6)
    status, retry, _ = client.request("POST", "/v1/commands/garage_homelink", body=body, sign=True)
    assert status == 200 and retry["request_id"] == payload["request_id"]
    _, after, _ = client.request("GET", "/v1/status", sign=True)
    for field in before:
        if field not in {"updated_at", "stale_seconds"}:
            assert after[field] == before[field], field


def test_garage_homelink_rejects_unsigned_and_bad_signature(gateway) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    body = command_body(key="homelink-auth")
    status, payload, _ = client.request("POST", "/v1/commands/garage_homelink", body=body)
    assert status == 401 and payload["error"] == "invalid_signature"
    client.key = WatchKey()
    status, payload, _ = client.request("POST", "/v1/commands/garage_homelink", body=body, sign=True)
    assert status == 401 and payload["error"] == "invalid_signature"


def test_garage_homelink_does_not_allow_other_garage_actions(gateway) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    status, payload, _ = client.request(
        "POST", "/v1/commands/garage_open", body=command_body(key="unknown-garage"), sign=True
    )
    assert status == 403 and payload["error"] == "command_not_allowed"


def test_garage_homelink_asleep_requires_wake(gateway) -> None:
    server, client, _ = gateway
    enroll_ok(client)
    server.state.vehicle.asleep = True
    status, payload, _ = client.request(
        "POST",
        "/v1/commands/garage_homelink",
        body=command_body(allow_wake=False, key="homelink-no-wake"),
        sign=True,
    )
    assert status == 409 and payload["error"] == "vehicle_asleep"
    status, payload, _ = client.request(
        "POST",
        "/v1/commands/garage_homelink",
        body=command_body(allow_wake=True, key="homelink-wake"),
        sign=True,
    )
    assert status == 200 and payload["woke_car"] is True


def test_garage_homelink_unavailable_returns_409(gateway, monkeypatch) -> None:
    _, client, clock = gateway
    enroll_ok(client)

    toggle_status, toggle_payload, _ = client.request(
        "POST",
        "/admin/homelink",
        body=json.dumps({"available": False}).encode("utf-8"),
    )
    assert toggle_status == 200
    assert toggle_payload["homelink_available"] is False

    status, payload, _ = client.request(
        "POST",
        "/v1/commands/garage_homelink",
        body=command_body(key="homelink-unavail-1"),
        sign=True,
    )
    assert status == 409
    assert payload["ok"] is False
    assert payload["error"] == "homelink_unavailable"

    # Re-enabling HomeLink restores 200 OK.
    clock.advance(6)
    toggle_status, toggle_payload, _ = client.request(
        "POST",
        "/admin/homelink",
        body=json.dumps({"available": True}).encode("utf-8"),
    )
    assert toggle_status == 200
    assert toggle_payload["homelink_available"] is True

    status, payload, _ = client.request(
        "POST",
        "/v1/commands/garage_homelink",
        body=command_body(key="homelink-avail-2"),
        sign=True,
    )
    assert status == 200
    assert payload["ok"] is True
    assert payload["action"] == "garage_homelink"

    # Env var MOCK_HOMELINK_UNAVAILABLE=1 also starts with HomeLink unavailable.
    monkeypatch.setenv("MOCK_HOMELINK_UNAVAILABLE", "1")
    env_server = build_server(port=0)
    try:
        assert env_server.state.vehicle.homelink_available is False
    finally:
        env_server.server_close()


def test_frunk_open_success_already_open_and_idempotency(gateway) -> None:
    server, client, clock = gateway
    enroll_ok(client)
    server.state.vehicle.asleep = False
    body = command_body(key="frunk-open-1")
    status, payload, _ = client.request("POST", "/v1/commands/frunk_open", body=body, sign=True)
    assert status == 200 and payload["ok"] is True and payload["action"] == "frunk_open"
    assert server.state.vehicle.frunk_open is True
    status, retry, _ = client.request("POST", "/v1/commands/frunk_open", body=body, sign=True)
    assert status == 200 and retry["request_id"] == payload["request_id"]
    clock.advance(6)
    status, again, _ = client.request(
        "POST", "/v1/commands/frunk_open", body=command_body(key="frunk-open-2"), sign=True
    )
    assert status == 200 and again["ok"] is True
    assert server.state.vehicle.frunk_open is True


@pytest.mark.parametrize("action", ["frunk_close", "frunk_toggle"])
def test_frunk_close_and_toggle_are_not_allowed(gateway, action) -> None:
    server, client, _ = gateway
    enroll_ok(client)
    server.state.vehicle.frunk_open = True
    status, payload, _ = client.request(
        "POST", f"/v1/commands/{action}", body=command_body(key="frunk-disallowed"), sign=True
    )
    assert status == 403 and payload["error"] == "command_not_allowed"
    assert server.state.vehicle.frunk_open is True


def test_frunk_open_requires_valid_signature(gateway) -> None:
    server, client, _ = gateway
    enroll_ok(client)
    body = command_body(key="frunk-auth")
    status, payload, _ = client.request("POST", "/v1/commands/frunk_open", body=body)
    assert status == 401 and payload["error"] == "invalid_signature"
    client.key = WatchKey()
    status, payload, _ = client.request("POST", "/v1/commands/frunk_open", body=body, sign=True)
    assert status == 401 and payload["error"] == "invalid_signature"
    assert server.state.vehicle.frunk_open is False


def test_frunk_open_unavailable_and_asleep(gateway) -> None:
    server, client, _ = gateway
    enroll_ok(client)
    server.state.vehicle.asleep = True
    status, payload, _ = client.request(
        "POST", "/v1/commands/frunk_open",
        body=command_body(allow_wake=False, key="frunk-no-wake"), sign=True,
    )
    assert status == 409 and payload["error"] == "vehicle_asleep"
    server.state.vehicle.asleep = False
    server.state.vehicle.frunk_available = False
    status, payload, _ = client.request(
        "POST", "/v1/commands/frunk_open", body=command_body(key="frunk-unavail"), sign=True
    )
    assert status == 409 and payload["error"] == "frunk_unavailable"
    assert server.state.vehicle.frunk_open is False


ADDITIONAL_CONTROLS = [
    ("flash_lights", "flash_lights"),
    ("honk_horn", "honk_horn"),
    ("charge_port_open", "charge_port"),
    ("charge_port_close", "charge_port"),
    ("charge_start", "charge"),
    ("charge_stop", "charge"),
    ("sentry_on", "sentry"),
    ("sentry_off", "sentry"),
    ("windows_vent", "windows"),
    ("windows_close", "windows"),
    ("seat_heat_driver", "seat_heat"),
    ("steering_wheel_heat_on", "steering_wheel_heat"),
    ("steering_wheel_heat_off", "steering_wheel_heat"),
]


def additional_body(action, key, **extra):
    payload = json.loads(command_body(key=key))
    if action == "seat_heat_driver":
        payload["level"] = 2
    payload.update(extra)
    return json.dumps(payload).encode()


@pytest.mark.parametrize("action,family", ADDITIONAL_CONTROLS)
def test_additional_control_success_idempotency_and_unavailable(gateway, action, family) -> None:
    server, client, clock = gateway
    enroll_ok(client)
    path = "/v1/commands/" + action
    body = additional_body(action, "additional-1")
    status, payload, _ = client.request("POST", path, body=body, sign=True)
    assert status == 200 and payload["ok"] is True and payload["action"] == action
    status, retry, _ = client.request("POST", path, body=body, sign=True)
    assert status == 200 and retry["request_id"] == payload["request_id"]

    v = server.state.vehicle
    if action in ("flash_lights", "honk_horn"):
        assert v.controls[action] == 1
    elif action == "seat_heat_driver":
        assert v.controls[action] == 2
    elif action in ("sentry_on", "sentry_off"):
        assert v.sentry_on is (action == "sentry_on")
    else:
        assert v.controls[family] is (action not in (
            "charge_port_close", "charge_stop", "windows_close", "steering_wheel_heat_off"))

    clock.advance(6)
    status, toggled, _ = client.request(
        "POST", "/admin/controls", body=json.dumps({"family": family}).encode())
    assert status == 200 and toggled["available"] is False
    status, payload, _ = client.request("POST", path, body=additional_body(action, "additional-2"), sign=True)
    assert status == 409 and payload["error"] == family + "_unavailable"

    status, toggled, _ = client.request(
        "POST", "/admin/controls", body=json.dumps({"family": family, "available": True}).encode())
    assert status == 200 and toggled["available"] is True
    status, payload, _ = client.request("POST", path, body=additional_body(action, "additional-2"), sign=True)
    assert status == 200


@pytest.mark.parametrize("level", [None, -1, 4, "1", 1.5, True])
def test_additional_seat_heat_rejects_invalid_level(gateway, level) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    payload = json.loads(command_body(key="seat-invalid"))
    if level is not None:
        payload["level"] = level
    status, result, _ = client.request(
        "POST", "/v1/commands/seat_heat_driver", body=json.dumps(payload).encode(), sign=True)
    assert status == 400 and result["error"] == "invalid_request"


def test_additional_controls_auth_sleep_and_unknown_action(gateway) -> None:
    server, client, _ = gateway
    enroll_ok(client)
    body = additional_body("honk_horn", "additional-auth")
    status, payload, _ = client.request("POST", "/v1/commands/honk_horn", body=body)
    assert status == 401 and payload["error"] == "invalid_signature"
    server.state.vehicle.asleep = True
    status, payload, _ = client.request(
        "POST", "/v1/commands/honk_horn",
        body=additional_body("honk_horn", "additional-asleep", allow_wake=False), sign=True)
    assert status == 409 and payload["error"] == "vehicle_asleep"
    status, payload, _ = client.request(
        "POST", "/v1/commands/seat_heat_passenger",
        body=additional_body("seat_heat_passenger", "additional-unknown"), sign=True)
    assert status == 403 and payload["error"] == "command_not_allowed"


def _admin_fleet(client, payload):
    return client.request("POST", "/admin/fleet", body=json.dumps(payload).encode())


@pytest.mark.parametrize("action", ["pet_mode_on", "pet_mode_off", "bioweapon_mode_on", "bioweapon_mode_off"])
def test_pet_and_bioweapon_commands(gateway, action) -> None:
    _, client, _ = gateway
    enroll_ok(client)
    status, payload, _ = client.request(
        "POST", "/v1/commands/" + action, body=command_body(key="mode-" + action), sign=True)
    assert status == 200 and payload["ok"] is True and payload["action"] == action


def test_fleet_error_toggles(gateway) -> None:
    _, client, clock = gateway
    enroll_ok(client)
    status, toggled, _ = _admin_fleet(client, {"vehicle_refused": True, "reason": "door_open"})
    assert status == 200 and toggled["vehicle_refused"] is True
    status, payload, _ = client.request(
        "POST", "/v1/commands/climate_on", body=command_body(key="refused-1"), sign=True)
    assert status == 409 and payload["error"] == "vehicle_refused"
    assert "door_open" in payload["message"]
    assert payload["reason"] == "door_open"

    _admin_fleet(client, {"vehicle_refused": False, "key_not_paired": True})
    clock.advance(6)
    status, payload, _ = client.request(
        "POST", "/v1/commands/lock", body=command_body(key="unpaired-1"), sign=True)
    assert status == 409 and payload["error"] == "key_not_paired"

    _admin_fleet(client, {"key_not_paired": False, "location_available": False})
    clock.advance(6)
    status, payload, _ = client.request(
        "POST", "/v1/commands/garage_homelink", body=command_body(key="loc-home"), sign=True)
    assert status == 409 and payload["error"] == "homelink_unavailable"
    clock.advance(6)
    status, payload, _ = client.request(
        "POST", "/v1/commands/windows_vent", body=command_body(key="loc-win"), sign=True)
    assert status == 409 and payload["error"] == "windows_unavailable"

    _admin_fleet(client, {"location_available": True, "upstream_error": True})
    clock.advance(6)
    status, payload, _ = client.request(
        "POST", "/v1/commands/flash_lights", body=command_body(key="upstream-1"), sign=True)
    assert status == 502 and payload["error"] == "upstream_error"


def test_fleet_climate_off_refusal_toggle(gateway) -> None:
    _, client, clock = gateway
    enroll_ok(client)
    status, toggled, _ = _admin_fleet(client, {"vehicle_refused": True, "reason": "climate_off"})
    assert status == 200 and toggled["vehicle_refused"] is True
    status, payload, _ = client.request(
        "POST", "/v1/commands/steering_wheel_heat_on", body=command_body(key="wheel-clim-off"), sign=True)
    assert status == 409 and payload["error"] == "vehicle_refused"
    assert payload["reason"] == "climate_off"
    assert payload["message"] == "Car refused: climate_off"
    clock.advance(6)
    status, payload, _ = client.request(
        "POST", "/v1/commands/seat_heat_driver",
        body=additional_body("seat_heat_driver", "seat-clim-off", level=2), sign=True)
    assert status == 409 and payload["error"] == "vehicle_refused"
    assert payload["reason"] == "climate_off"
