#!/usr/bin/env python3
"""Local v1 VehicleWatch auth-gateway mock.

Implements the Kotlin client contract in core/crypto, core/network, and
core/model: unsigned health/enroll, ECDSA P-256 signed status and commands,
pairing-code enrollment, and loopback-only admin helpers.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import binascii
import json
import os
import re
import secrets
import ssl
import threading
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Callable
from urllib.parse import urlsplit

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

EMPTY_BODY_SHA256_HEX = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
TIMESTAMP_SKEW_SECONDS = 60
NONCE_REPLAY_TTL_SECONDS = 120
PAIRING_TTL_SECONDS = 300
PAIRING_MAX_FAILURES = 5
STATUS_RATE_LIMIT_PER_MIN = 30
COMMAND_RATE_LIMIT_PER_MIN = 10
COMMAND_ACTION_COOLDOWN_SECONDS = 5
ENROLL_RATE_LIMIT_PER_WINDOW = 5
ENROLL_RATE_WINDOW_SECONDS = 15 * 60
TEMP_C_MIN = 15.0
TEMP_C_MAX = 28.0
TEMP_C_DEFAULT = 20.5
VEHICLE_ALIAS = "My Vehicle"

COMMAND_ALLOWLIST = frozenset(
    {
        "climate_on",
        "climate_off",
        "defrost_on",
        "defrost_off",
        "lock",
        "unlock",
        "trunk_toggle",
        "garage_homelink",
        "frunk_open",
        "flash_lights",
        "honk_horn",
        "charge_port_open",
        "charge_port_close",
        "charge_start",
        "charge_stop",
        "sentry_on",
        "sentry_off",
        "windows_vent",
        "windows_close",
        "seat_heat_driver",
        "steering_wheel_heat_on",
        "steering_wheel_heat_off",
        "pet_mode_on",
        "pet_mode_off",
        "bioweapon_mode_on",
        "bioweapon_mode_off",
    }
)

EXTRA_CONTROLS = {'flash_lights': ('press', 'flash_lights', 'Flash lights'),
 'honk_horn': ('press', 'honk_horn', 'Horn'),
 'charge_port_open': ('open_cover', 'charge_port', 'Charge port'),
 'charge_port_close': ('close_cover', 'charge_port', 'Charge port'),
 'charge_start': ('turn_on', 'charge', 'Charging'),
 'charge_stop': ('turn_off', 'charge', 'Charging'),
 'sentry_on': ('turn_on', 'sentry', 'Sentry mode'),
 'sentry_off': ('turn_off', 'sentry', 'Sentry mode'),
 'windows_vent': ('open_cover', 'windows', 'Windows'),
 'windows_close': ('close_cover', 'windows', 'Windows'),
 'seat_heat_driver': ('select_option', 'seat_heat', 'Driver seat heater'),
 'steering_wheel_heat_on': ('turn_on', 'steering_wheel_heat', 'Steering wheel heater'),
 'steering_wheel_heat_off': ('turn_off', 'steering_wheel_heat', 'Steering wheel heater')}

HEADER_DEVICE = "X-Watch-Device"
HEADER_TIMESTAMP = "X-Watch-Timestamp"
HEADER_NONCE = "X-Watch-Nonce"
HEADER_SIGNATURE = "X-Watch-Signature"

UUID_V4_RE = re.compile(
    r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-4[0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$"
)
HEX_RE = re.compile(r"^[0-9a-fA-F]+$")


def utc_now_iso(epoch_seconds: float) -> str:
    return datetime.fromtimestamp(epoch_seconds, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def http_date(epoch_seconds: float) -> str:
    return datetime.fromtimestamp(epoch_seconds, tz=timezone.utc).strftime(
        "%a, %d %b %Y %H:%M:%S GMT"
    )


def body_sha256_hex(body: bytes) -> str:
    return hashlib.sha256(body).hexdigest()


def canonical_string(
    method: str,
    path_and_query: str,
    body: bytes,
    timestamp: str,
    nonce: str,
) -> str:
    return "\n".join(
        [
            method.upper(),
            path_and_query,
            body_sha256_hex(body),
            timestamp,
            nonce,
        ]
    )


def b64url_decode(value: str) -> bytes:
    padding = "=" * ((4 - (len(value) % 4)) % 4)
    return base64.urlsafe_b64decode(value + padding)


def b64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def generate_pairing_code() -> str:
    alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    left = "".join(secrets.choice(alphabet) for _ in range(4))
    right = "".join(secrets.choice(alphabet) for _ in range(4))
    return f"{left}-{right}"


def generate_device_id() -> str:
    return "dev_" + secrets.token_hex(8)


def generate_request_id() -> str:
    return "req_" + secrets.token_hex(8)


def nonce_is_acceptable(nonce: str) -> bool:
    if not nonce:
        return False
    if UUID_V4_RE.fullmatch(nonce):
        return True
    if HEX_RE.fullmatch(nonce) and len(nonce) >= 32 and len(nonce) % 2 == 0:
        return True
    try:
        decoded = b64url_decode(nonce)
    except (ValueError, binascii.Error):
        return False
    return len(decoded) >= 16


def load_p256_spki(public_key_spki_b64: str) -> ec.EllipticCurvePublicKey:
    der = base64.b64decode(public_key_spki_b64, validate=True)
    key = serialization.load_der_public_key(der)
    if not isinstance(key, ec.EllipticCurvePublicKey):
        raise ValueError("public key is not EC")
    if key.curve.name != "secp256r1":
        raise ValueError("public key is not P-256")
    return key


def verify_der_signature(
    public_key: ec.EllipticCurvePublicKey,
    signature_b64url: str,
    canonical: bytes,
) -> bool:
    if not signature_b64url or any(ch in signature_b64url for ch in "+/="):
        return False
    try:
        der = b64url_decode(signature_b64url)
        public_key.verify(der, canonical, ec.ECDSA(hashes.SHA256()))
        return True
    except (InvalidSignature, ValueError, binascii.Error):
        return False


def clamp_temp_c(value: Any) -> float:
    if value is None:
        return TEMP_C_DEFAULT
    try:
        temp = float(value)
    except (TypeError, ValueError) as exc:
        raise ValueError("temp_c must be a number") from exc
    return min(TEMP_C_MAX, max(TEMP_C_MIN, temp))


def is_loopback(address: str) -> bool:
    return address in {"127.0.0.1", "::1", "localhost"}


@dataclass
class DeviceRecord:
    device_id: str
    device_label: str
    public_key: ec.EllipticCurvePublicKey
    public_key_spki_b64: str
    revoked: bool = False


@dataclass
class VehicleState:
    asleep: bool = False
    updated_at_epoch: float = 0.0
    battery_pct: int = 78
    range_mi: int = 238
    charging_state: str = "Disconnected"
    locked: bool = True
    climate_on: bool = False
    inside_temp_c: float = 14.2
    outside_temp_c: float = 6.0
    defrost_on: bool = False
    sentry_on: bool = True
    trunk_open: bool = False
    frunk_open: bool = False
    homelink_available: bool = True
    frunk_available: bool = True
    controls: dict = field(default_factory=dict)
    unavailable_controls: set = field(default_factory=set)
    vehicle_refused: bool = False
    refused_reason: str = "door_open"
    key_not_paired: bool = False
    location_available: bool = True
    upstream_error: bool = False
    cabin_setpoint_c: float = TEMP_C_DEFAULT


@dataclass
class PairingState:
    code: str
    expires_at: float
    failures: int = 0
    consumed: bool = False

    def is_active(self, now: float) -> bool:
        return (not self.consumed) and self.failures < PAIRING_MAX_FAILURES and now < self.expires_at


@dataclass
class GatewayState:
    clock: Callable[[], float] = time.time
    pairing_ttl_seconds: int = PAIRING_TTL_SECONDS
    pairing: PairingState | None = None
    devices: dict[str, DeviceRecord] = field(default_factory=dict)
    vehicle: VehicleState = field(default_factory=VehicleState)
    nonce_cache: dict[tuple[str, str], float] = field(default_factory=dict)
    status_hits: dict[str, list[float]] = field(default_factory=dict)
    command_hits: dict[str, list[float]] = field(default_factory=dict)
    command_action_at: dict[tuple[str, str], float] = field(default_factory=dict)
    enroll_hits: dict[str, list[float]] = field(default_factory=dict)
    idempotency: dict[tuple[str, str], dict[str, Any]] = field(default_factory=dict)
    lock: threading.RLock = field(default_factory=threading.RLock)

    def now(self) -> float:
        return float(self.clock())

    def issue_pairing_code(self, code: str | None = None) -> PairingState:
        now = self.now()
        pairing = PairingState(
            code=code or generate_pairing_code(),
            expires_at=now + self.pairing_ttl_seconds,
        )
        self.pairing = pairing
        return pairing

    def prune_nonces(self, now: float) -> None:
        expired = [
            key
            for key, seen_at in self.nonce_cache.items()
            if now - seen_at > NONCE_REPLAY_TTL_SECONDS
        ]
        for key in expired:
            del self.nonce_cache[key]

    def prune_window(self, stamps: list[float], now: float, window: float) -> list[float]:
        return [stamp for stamp in stamps if now - stamp < window]

    def status_payload(self) -> dict[str, Any]:
        now = self.now()
        stale = max(0, int(now - self.vehicle.updated_at_epoch))
        return {
            "ok": True,
            "asleep": self.vehicle.asleep,
            "updated_at": utc_now_iso(self.vehicle.updated_at_epoch),
            "stale_seconds": stale,
            "battery_pct": self.vehicle.battery_pct,
            "range_mi": self.vehicle.range_mi,
            "charging_state": self.vehicle.charging_state,
            "locked": self.vehicle.locked,
            "climate_on": self.vehicle.climate_on,
            "inside_temp_c": self.vehicle.inside_temp_c,
            "outside_temp_c": self.vehicle.outside_temp_c,
            "defrost_on": self.vehicle.defrost_on,
            "sentry_on": self.vehicle.sentry_on,
            "trunk_open": self.vehicle.trunk_open,
            "frunk_open": self.vehicle.frunk_open,
        }


class GatewayHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, server_address: tuple[str, int], state: GatewayState):
        super().__init__(server_address, GatewayRequestHandler)
        self.state = state


class GatewayRequestHandler(BaseHTTPRequestHandler):
    server: GatewayHTTPServer
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A003
        # Keep pairing codes, device ids, and signatures out of default logs.
        return

    def do_GET(self) -> None:  # noqa: N802
        self._dispatch()

    def do_POST(self) -> None:  # noqa: N802
        self._dispatch()

    def _dispatch(self) -> None:
        parsed = urlsplit(self.path)
        path = parsed.path
        path_and_query = self.path
        body = self._read_body()
        request_id = generate_request_id()

        if path == "/v1/health" and self.command == "GET":
            self._send_json(200, {"ok": True}, request_id)
            return
        if path == "/v1/enroll" and self.command == "POST":
            self._handle_enroll(body, request_id)
            return
        if path.startswith("/admin/"):
            self._handle_admin(path, body, request_id)
            return

        auth_error = self._authenticate(path_and_query, body, request_id)
        if auth_error is not None:
            status, payload, extra = auth_error
            self._send_json(status, payload, request_id, extra_headers=extra)
            return

        device_id = self.headers.get(HEADER_DEVICE, "")
        if path == "/v1/status" and self.command == "GET":
            self._handle_status(device_id, request_id)
            return
        if path.startswith("/v1/commands/") and self.command == "POST":
            action = path[len("/v1/commands/") :]
            self._handle_command(device_id, action, body, request_id)
            return

        self._send_error_json(404, "upstream_error", "Unknown endpoint.", request_id)

    def _read_body(self) -> bytes:
        length_header = self.headers.get("Content-Length")
        if not length_header:
            return b""
        try:
            length = int(length_header)
        except ValueError:
            return b""
        if length <= 0:
            return b""
        return self.rfile.read(length)

    def _client_ip(self) -> str:
        return self.client_address[0]

    def _handle_enroll(self, body: bytes, request_id: str) -> None:
        state = self.server.state
        now = state.now()
        client_ip = self._client_ip()
        with state.lock:
            hits = state.prune_window(
                state.enroll_hits.get(client_ip, []),
                now,
                ENROLL_RATE_WINDOW_SECONDS,
            )
            if len(hits) >= ENROLL_RATE_LIMIT_PER_WINDOW:
                state.enroll_hits[client_ip] = hits
                retry_after = str(ENROLL_RATE_WINDOW_SECONDS)
                self._send_error_json(
                    429,
                    "rate_limited",
                    "Too many enrollment attempts.",
                    request_id,
                    extra_headers={"Retry-After": retry_after},
                )
                return
            hits.append(now)
            state.enroll_hits[client_ip] = hits

            try:
                payload = json.loads(body.decode("utf-8") or "{}")
            except (UnicodeDecodeError, json.JSONDecodeError):
                self._send_error_json(400, "upstream_error", "Enrollment body must be JSON.", request_id)
                return

            pairing_code = str(payload.get("pairing_code") or "")
            device_label = str(payload.get("device_label") or "My Watch")
            public_key_spki_b64 = str(payload.get("public_key_spki_b64") or "")

            pairing = state.pairing
            if pairing is None or not pairing.is_active(now) or pairing_code != pairing.code:
                if pairing is not None and pairing.is_active(now) and pairing_code != pairing.code:
                    pairing.failures += 1
                    if pairing.failures >= PAIRING_MAX_FAILURES:
                        pairing.consumed = True
                self._send_error_json(
                    401,
                    "invalid_signature",
                    "Pairing code is invalid, expired, or locked.",
                    request_id,
                )
                return

            try:
                public_key = load_p256_spki(public_key_spki_b64)
            except (ValueError, TypeError):
                pairing.failures += 1
                if pairing.failures >= PAIRING_MAX_FAILURES:
                    pairing.consumed = True
                self._send_error_json(
                    400,
                    "invalid_signature",
                    "public_key_spki_b64 must be standard base64 SPKI for ECDSA P-256.",
                    request_id,
                )
                return

            pairing.consumed = True
            device_id = generate_device_id()
            state.devices[device_id] = DeviceRecord(
                device_id=device_id,
                device_label=device_label,
                public_key=public_key,
                public_key_spki_b64=public_key_spki_b64,
            )
            if state.vehicle.updated_at_epoch == 0.0:
                state.vehicle.updated_at_epoch = now
            response = {
                "ok": True,
                "device_id": device_id,
                "vehicle_alias": VEHICLE_ALIAS,
                "server_time": utc_now_iso(now),
            }
        self._send_json(201, response, request_id)

    def _authenticate(
        self,
        path_and_query: str,
        body: bytes,
        request_id: str,
    ) -> tuple[int, dict[str, Any], dict[str, str]] | None:
        state = self.server.state
        now = state.now()
        device_id = self.headers.get(HEADER_DEVICE)
        timestamp = self.headers.get(HEADER_TIMESTAMP)
        nonce = self.headers.get(HEADER_NONCE)
        signature = self.headers.get(HEADER_SIGNATURE)

        def error(status: int, code: str, message: str, extra: dict[str, str] | None = None):
            payload = {
                "ok": False,
                "error": code,
                "message": message,
                "request_id": request_id,
            }
            if code == "timestamp_skew":
                payload["server_time"] = utc_now_iso(now)
            return status, payload, extra or {}

        if not device_id or not timestamp or not nonce or not signature:
            return error(401, "invalid_signature", "Signed request headers are required.")

        with state.lock:
            device = state.devices.get(device_id)
            if device is None:
                return error(401, "invalid_signature", "Unknown device.")
            if device.revoked:
                return error(401, "device_revoked", "Device revoked.")

            try:
                timestamp_epoch = int(timestamp)
            except ValueError:
                return error(401, "timestamp_skew", "Timestamp must be unix epoch seconds.")
            if abs(now - timestamp_epoch) > TIMESTAMP_SKEW_SECONDS:
                return error(401, "timestamp_skew", "Timestamp is outside the allowed skew window.")

            if not nonce_is_acceptable(nonce):
                return error(401, "invalid_signature", "Nonce must be UUIDv4 or at least 16 bytes.")

            canonical = canonical_string(
                method=self.command,
                path_and_query=path_and_query,
                body=body,
                timestamp=timestamp,
                nonce=nonce,
            ).encode("utf-8")
            if not verify_der_signature(device.public_key, signature, canonical):
                return error(401, "invalid_signature", "Signature verification failed.")

            state.prune_nonces(now)
            cache_key = (device_id, nonce)
            if cache_key in state.nonce_cache:
                return error(401, "replay_detected", "Nonce was already used.")
            state.nonce_cache[cache_key] = now
        return None

    def _handle_status(self, device_id: str, request_id: str) -> None:
        state = self.server.state
        now = state.now()
        with state.lock:
            hits = state.prune_window(state.status_hits.get(device_id, []), now, 60.0)
            if len(hits) >= STATUS_RATE_LIMIT_PER_MIN:
                state.status_hits[device_id] = hits
                self._send_error_json(
                    429,
                    "rate_limited",
                    "Status rate limit exceeded.",
                    request_id,
                    extra_headers={"Retry-After": "5"},
                )
                return
            hits.append(now)
            state.status_hits[device_id] = hits
            payload = state.status_payload()
        self._send_json(200, payload, request_id)

    def _handle_command(self, device_id: str, action: str, body: bytes, request_id: str) -> None:
        state = self.server.state
        now = state.now()
        if action not in COMMAND_ALLOWLIST:
            self._send_error_json(
                403,
                "command_not_allowed",
                "Command is not on the v1 allowlist.",
                request_id,
            )
            return

        try:
            payload = json.loads(body.decode("utf-8") or "{}")
        except (UnicodeDecodeError, json.JSONDecodeError):
            self._send_error_json(400, "upstream_error", "Command body must be JSON.", request_id)
            return

        allow_wake = payload.get("allow_wake", True)
        if not isinstance(allow_wake, bool):
            self._send_error_json(400, "upstream_error", "allow_wake must be a boolean.", request_id)
            return
        idempotency_key = payload.get("idempotency_key")
        if not isinstance(idempotency_key, str) or not idempotency_key:
            self._send_error_json(
                400,
                "upstream_error",
                "idempotency_key is required.",
                request_id,
            )
            return
        if action == "seat_heat_driver":
            level = payload.get("level")
            if type(level) is not int or not 0 <= level <= 3:
                self._send_error_json(400, "invalid_request", "level must be an integer from 0 to 3.", request_id)
                return
        try:
            temp_c = clamp_temp_c(payload.get("temp_c")) if action == "climate_on" else None
        except ValueError:
            self._send_error_json(400, "upstream_error", "temp_c must be a number.", request_id)
            return

        with state.lock:
            cached = state.idempotency.get((device_id, idempotency_key))
            if cached is not None:
                self._send_json(200, cached, request_id)
                return

            hits = state.prune_window(state.command_hits.get(device_id, []), now, 60.0)
            last_action_at = state.command_action_at.get((device_id, action))
            if len(hits) >= COMMAND_RATE_LIMIT_PER_MIN or (
                last_action_at is not None and now - last_action_at < COMMAND_ACTION_COOLDOWN_SECONDS
            ):
                state.command_hits[device_id] = hits
                self._send_error_json(
                    429,
                    "rate_limited",
                    "Command rate limit exceeded.",
                    request_id,
                    extra_headers={"Retry-After": "5"},
                )
                return

            vehicle = state.vehicle
            if vehicle.upstream_error:
                self._send_error_json(502, "upstream_error", "Vehicle command failed.", request_id)
                return
            if vehicle.key_not_paired:
                self._send_error_json(409, "key_not_paired", "Virtual key is not paired.", request_id)
                return
            if vehicle.vehicle_refused:
                reason = vehicle.refused_reason or "no reason given"
                self._send_error_json(409, "vehicle_refused", "Car refused: " + reason, request_id, reason=reason)
                return
            if action in ("garage_homelink", "windows_vent", "windows_close") and not vehicle.location_available:
                code = "homelink_unavailable" if action == "garage_homelink" else "windows_unavailable"
                self._send_error_json(409, code, "Vehicle location is unavailable.", request_id)
                return
            woke_car = False
            if vehicle.asleep:
                if not allow_wake:
                    self._send_error_json(
                        409,
                        "vehicle_asleep",
                        "Vehicle is asleep and allow_wake is false.",
                        request_id,
                    )
                    return
                vehicle.asleep = False
                woke_car = True

            if action == "climate_on":
                vehicle.climate_on = True
                vehicle.cabin_setpoint_c = temp_c if temp_c is not None else TEMP_C_DEFAULT
                vehicle.inside_temp_c = vehicle.cabin_setpoint_c
            elif action == "climate_off":
                vehicle.climate_on = False
            elif action == "defrost_on":
                vehicle.defrost_on = True
            elif action == "defrost_off":
                vehicle.defrost_on = False
            elif action == "lock":
                vehicle.locked = True
            elif action == "unlock":
                vehicle.locked = False
            elif action == "trunk_toggle":
                vehicle.trunk_open = not vehicle.trunk_open
            elif action == "garage_homelink":
                if not vehicle.homelink_available:
                    self._send_error_json(
                        409,
                        "homelink_unavailable",
                        "HomeLink is unavailable right now.",
                        request_id,
                    )
                    return
            elif action in ("pet_mode_on", "pet_mode_off", "bioweapon_mode_on", "bioweapon_mode_off"):
                family = "pet_mode" if action.startswith("pet_mode") else "bioweapon_mode"
                label = "Pet Mode" if family == "pet_mode" else "Bioweapon Defense Mode"
                if family in vehicle.unavailable_controls:
                    self._send_error_json(409, family + "_unavailable", label + " is unavailable.", request_id)
                    return
                vehicle.controls[action] = action.endswith("_on")
            elif action == "frunk_open":
                if not vehicle.frunk_available:
                    self._send_error_json(409, "frunk_unavailable", "Frunk is unavailable.", request_id)
                    return
                vehicle.frunk_open = True
            elif action in EXTRA_CONTROLS:
                service, family, label = EXTRA_CONTROLS[action]
                if family in vehicle.unavailable_controls:
                    self._send_error_json(409, family + "_unavailable", label + " is unavailable.", request_id)
                    return
                if action in ("flash_lights", "honk_horn"):
                    vehicle.controls[action] = vehicle.controls.get(action, 0) + 1
                elif action == "seat_heat_driver":
                    vehicle.controls[action] = payload["level"]
                elif action in ("sentry_on", "sentry_off"):
                    vehicle.sentry_on = action == "sentry_on"
                else:
                    vehicle.controls[family] = service in ("open_cover", "turn_on")

            vehicle.updated_at_epoch = now
            hits.append(now)
            state.command_hits[device_id] = hits
            state.command_action_at[(device_id, action)] = now
            response = {
                "ok": True,
                "action": action,
                "request_id": request_id,
                "woke_car": woke_car,
                "executed_at": utc_now_iso(now),
            }
            state.idempotency[(device_id, idempotency_key)] = response
        self._send_json(200, response, request_id)

    def _handle_admin(self, path: str, body: bytes, request_id: str) -> None:
        if not is_loopback(self._client_ip()):
            self._send_error_json(403, "command_not_allowed", "Admin endpoints are loopback-only.", request_id)
            return
        state = self.server.state
        try:
            payload = json.loads(body.decode("utf-8") or "{}") if body else {}
        except (UnicodeDecodeError, json.JSONDecodeError):
            payload = {}

        with state.lock:
            if path == "/admin/pairing-code" and self.command == "POST":
                pairing = state.issue_pairing_code(payload.get("pairing_code"))
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "pairing_code": pairing.code,
                        "expires_at": utc_now_iso(pairing.expires_at),
                    },
                    request_id,
                )
                return
            if path == "/admin/asleep" and self.command == "POST":
                if "asleep" in payload:
                    state.vehicle.asleep = bool(payload["asleep"])
                else:
                    state.vehicle.asleep = not state.vehicle.asleep
                self._send_json(200, {"ok": True, "asleep": state.vehicle.asleep}, request_id)
                return
            if path == "/admin/homelink" and self.command == "POST":
                if "available" in payload:
                    state.vehicle.homelink_available = bool(payload["available"])
                else:
                    state.vehicle.homelink_available = not state.vehicle.homelink_available
                self._send_json(
                    200,
                    {"ok": True, "homelink_available": state.vehicle.homelink_available},
                    request_id,
                )
                return
            if path == "/admin/controls" and self.command == "POST":
                family = payload.get("family") if isinstance(payload, dict) else None
                families = {c[1] for c in EXTRA_CONTROLS.values()}
                if not isinstance(family, str) or family not in families:
                    self._send_error_json(400, "upstream_error", "Unknown control family.", request_id)
                    return
                unavailable = family in state.vehicle.unavailable_controls
                if "available" in payload:
                    if not isinstance(payload["available"], bool):
                        self._send_error_json(400, "upstream_error", "available must be a boolean.", request_id)
                        return
                    unavailable = not payload["available"]
                else:
                    unavailable = not unavailable
                if unavailable:
                    state.vehicle.unavailable_controls.add(family)
                else:
                    state.vehicle.unavailable_controls.discard(family)
                self._send_json(200, {"ok": True, "family": family, "available": not unavailable}, request_id)
                return
            if path == "/admin/fleet" and self.command == "POST":
                vehicle = state.vehicle
                if "vehicle_refused" in payload:
                    vehicle.vehicle_refused = bool(payload["vehicle_refused"])
                if "reason" in payload and isinstance(payload["reason"], str):
                    vehicle.refused_reason = payload["reason"][:120]
                if "key_not_paired" in payload:
                    vehicle.key_not_paired = bool(payload["key_not_paired"])
                if "location_available" in payload:
                    vehicle.location_available = bool(payload["location_available"])
                if "upstream_error" in payload:
                    vehicle.upstream_error = bool(payload["upstream_error"])
                self._send_json(200, {
                    "ok": True,
                    "vehicle_refused": vehicle.vehicle_refused,
                    "reason": vehicle.refused_reason,
                    "key_not_paired": vehicle.key_not_paired,
                    "location_available": vehicle.location_available,
                    "upstream_error": vehicle.upstream_error,
                }, request_id)
                return
            if path == "/admin/revoke" and self.command == "POST":
                device_id = str(payload.get("device_id") or "")
                device = state.devices.get(device_id)
                if device is None:
                    self._send_error_json(404, "upstream_error", "Unknown device_id.", request_id)
                    return
                device.revoked = True
                self._send_json(200, {"ok": True, "device_id": device_id, "revoked": True}, request_id)
                return
            if path == "/admin/state" and self.command == "GET":
                pairing = state.pairing
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "pairing_active": bool(pairing and pairing.is_active(state.now())),
                        "pairing_failures": pairing.failures if pairing else 0,
                        "asleep": state.vehicle.asleep,
                        "devices": [
                            {
                                "device_id": device.device_id,
                                "device_label": device.device_label,
                                "revoked": device.revoked,
                            }
                            for device in state.devices.values()
                        ],
                    },
                    request_id,
                )
                return
        self._send_error_json(404, "upstream_error", "Unknown admin endpoint.", request_id)

    def _send_error_json(
        self,
        status: int,
        code: str,
        message: str,
        request_id: str,
        extra_headers: dict[str, str] | None = None,
        reason: str | None = None,
    ) -> None:
        payload: dict[str, Any] = {
            "ok": False,
            "error": code,
            "message": message,
            "request_id": request_id,
        }
        if reason:
            payload["reason"] = reason
        if code == "timestamp_skew":
            payload["server_time"] = utc_now_iso(self.server.state.now())
        self._send_json(status, payload, request_id, extra_headers=extra_headers)

    def _send_json(
        self,
        status: int,
        payload: dict[str, Any],
        request_id: str,
        extra_headers: dict[str, str] | None = None,
    ) -> None:
        body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Date", http_date(self.server.state.now()))
        self.send_header("X-Request-Id", request_id)
        if extra_headers:
            for key, value in extra_headers.items():
                self.send_header(key, value)
        self.end_headers()
        self.wfile.write(body)


def build_server(
    host: str = "127.0.0.1",
    port: int = 8787,
    pairing_code: str | None = None,
    pairing_ttl_seconds: int = PAIRING_TTL_SECONDS,
    clock: Callable[[], float] | None = None,
    homelink_unavailable: bool | None = None,
) -> GatewayHTTPServer:
    state = GatewayState(clock=clock or time.time, pairing_ttl_seconds=pairing_ttl_seconds)
    if homelink_unavailable is None:
        homelink_unavailable = os.environ.get("MOCK_HOMELINK_UNAVAILABLE", "").lower() in {"1", "true", "yes"}
    state.vehicle.homelink_available = not homelink_unavailable
    state.vehicle.updated_at_epoch = state.now()
    state.issue_pairing_code(pairing_code)
    return GatewayHTTPServer((host, port), state)


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="VehicleWatch v1 mock auth gateway")
    parser.add_argument("--host", default="127.0.0.1", help="Bind address (default: 127.0.0.1)")
    parser.add_argument("--port", type=int, default=8787, help="Bind port (default: 8787)")
    parser.add_argument("--pairing-code", default=None, help="Optional fixed pairing code")
    parser.add_argument(
        "--homelink-unavailable",
        action="store_true",
        default=None,
        help="Return 409 homelink_unavailable for garage_homelink (or set MOCK_HOMELINK_UNAVAILABLE=1)",
    )
    parser.add_argument(
        "--pairing-ttl",
        type=int,
        default=PAIRING_TTL_SECONDS,
        help="Pairing code TTL in seconds (default: 300)",
    )
    parser.add_argument("--certfile", default=None, help="Optional TLS certificate file")
    parser.add_argument("--keyfile", default=None, help="Optional TLS private key file")
    parser.add_argument(
        "--asleep",
        action="store_true",
        help="Start with the simulated vehicle asleep",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> None:
    args = parse_args(argv)
    server = build_server(
        host=args.host,
        port=args.port,
        pairing_code=args.pairing_code,
        pairing_ttl_seconds=args.pairing_ttl,
        homelink_unavailable=True if args.homelink_unavailable else None,
    )
    if args.asleep:
        server.state.vehicle.asleep = True
    if bool(args.certfile) != bool(args.keyfile):
        raise SystemExit("Both --certfile and --keyfile are required for TLS.")
    scheme = "http"
    if args.certfile and args.keyfile:
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(args.certfile, args.keyfile)
        server.socket = context.wrap_socket(server.socket, server_side=True)
        scheme = "https"

    pairing = server.state.pairing
    assert pairing is not None
    print(f"Mock gateway listening on {scheme}://{args.host}:{args.port}", flush=True)
    print(f"Pairing code: {pairing.code}", flush=True)
    print(f"Pairing expires at: {utc_now_iso(pairing.expires_at)}", flush=True)
    print("Admin helpers (loopback only): POST /admin/pairing-code, /admin/asleep, /admin/revoke", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nShutting down mock gateway.", flush=True)
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
