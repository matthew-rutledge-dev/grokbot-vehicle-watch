#!/usr/bin/env python3
"""vehicle-watch-gateway: VehicleWatch v1 auth gateway.

Implements docs/API_CONTRACT.md of matthew-rutledge-dev/grokbot-vehicle-watch
(main@7161056), following the reference tools/mock-gateway/server.py byte-for-byte
on the wire, with persistent SQLite state, an append-only JSONL audit log, and a selectable
backend (see README.md). The optional Home Assistant backend works as follows:

* GET /v1/status reads Home Assistant's already-cached car entities over the HA
  REST API only. It never calls the car, the Fleet API, or a wake endpoint.
* POST /v1/commands/{action} maps the v1 allowlist onto HA services
  (lock, climate, defrost switch, trunk cover), which HA's tesla_fleet
  integration executes.

Operator actions (pair / list / revoke) go through the local Unix socket
/data/ctl.sock (see watch_ctl.py); there are no HTTP admin endpoints.
"""

from __future__ import annotations

import base64
import binascii
import hashlib
import hmac
import json
import os
import re
import secrets
import socket
import socketserver
import sqlite3
import sys
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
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
MAX_BODY_BYTES = 64 * 1024
IDEMPOTENCY_TTL_SECONDS = 24 * 3600

COMMAND_ALLOWLIST = frozenset(
    {"climate_on", "climate_off", "defrost_on", "defrost_off", "lock", "unlock", "trunk_toggle", "garage_homelink", "frunk_open",
     "flash_lights", "honk_horn", "charge_port_open", "charge_port_close",
     "charge_start", "charge_stop", "sentry_on", "sentry_off", "windows_vent", "windows_close",
     "seat_heat_driver", "steering_wheel_heat_on", "steering_wheel_heat_off",
     "pet_mode_on", "pet_mode_off", "bioweapon_mode_on", "bioweapon_mode_off"}
)

HEADER_DEVICE = "X-Watch-Device"
HEADER_TIMESTAMP = "X-Watch-Timestamp"
HEADER_NONCE = "X-Watch-Nonce"
HEADER_SIGNATURE = "X-Watch-Signature"

UUID_V4_RE = re.compile(
    r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-4[0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$"
)
HEX_RE = re.compile(r"^[0-9a-fA-F]+$")
DEVICE_ID_RE = re.compile(r"^dev_[0-9a-f]{16}$")


def env(name: str, default: str) -> str:
    value = os.environ.get(name)
    return value if value not in (None, "") else default


DATA_DIR = env("VWG_DATA_DIR", "/data")
DB_PATH = os.path.join(DATA_DIR, "gateway.sqlite")
AUDIT_PATH = os.path.join(DATA_DIR, "audit.jsonl")
CTL_SOCKET = os.path.join(DATA_DIR, "ctl.sock")
LISTEN_HOST = env("VWG_HOST", "127.0.0.1")
LISTEN_PORT = int(env("VWG_PORT", "18443"))
VEHICLE_ALIAS = env("VWG_VEHICLE_ALIAS", "My Vehicle")
BACKEND = env("VWG_BACKEND", "fleet")
COMMANDS_ENABLED = env("VWG_COMMANDS_ENABLED", "1") == "1"
HA_BASE_URL = env("HA_BASE_URL", "http://homeassistant.example.com:8123").rstrip("/")
HA_TOKEN_FILE = env("HA_TOKEN_FILE", "/run/secrets/ha_token")
HA_PREFIX = env("HA_ENTITY_PREFIX", "my_vehicle")
HA_TIMEOUT = float(env("HA_TIMEOUT_SECONDS", "20"))


def utc_now_iso(epoch_seconds: float) -> str:
    return datetime.fromtimestamp(epoch_seconds, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def http_date(epoch_seconds: float) -> str:
    return datetime.fromtimestamp(epoch_seconds, tz=timezone.utc).strftime("%a, %d %b %Y %H:%M:%S GMT")


def body_sha256_hex(body: bytes) -> str:
    return hashlib.sha256(body).hexdigest()


def canonical_string(method: str, path_and_query: str, body: bytes, timestamp: str, nonce: str) -> str:
    return "\n".join([method.upper(), path_and_query, body_sha256_hex(body), timestamp, nonce])


def b64url_decode(value: str) -> bytes:
    padding = "=" * ((4 - (len(value) % 4)) % 4)
    return base64.urlsafe_b64decode(value + padding)


def generate_pairing_code() -> str:
    alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    left = "".join(secrets.choice(alphabet) for _ in range(4))
    right = "".join(secrets.choice(alphabet) for _ in range(4))
    return f"{left}-{right}"


def normalize_code(code: str) -> str:
    return re.sub(r"\s+", "", code.strip().upper())


def code_hash(code: str) -> str:
    return hashlib.sha256(normalize_code(code).encode("utf-8")).hexdigest()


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


def verify_der_signature(public_key: ec.EllipticCurvePublicKey, signature_b64url: str, canonical: bytes) -> bool:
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
    if isinstance(value, bool):
        raise ValueError("temp_c must be a number")
    try:
        temp = float(value)
    except (TypeError, ValueError) as exc:
        raise ValueError("temp_c must be a number") from exc
    if temp != temp:  # NaN
        raise ValueError("temp_c must be a number")
    return min(TEMP_C_MAX, max(TEMP_C_MIN, temp))


# ---------------------------------------------------------------- storage

_audit_lock = threading.Lock()


def audit(event: str, **fields: Any) -> None:
    """Append-only JSONL audit. Never records pairing codes, signatures, tokens or keys."""
    record = {"ts": utc_now_iso(time.time()), "event": event}
    record.update(fields)
    line = json.dumps(record, separators=(",", ":"), sort_keys=False) + "\n"
    with _audit_lock:
        fd = os.open(AUDIT_PATH, os.O_WRONLY | os.O_APPEND | os.O_CREAT, 0o600)
        try:
            os.write(fd, line.encode("utf-8"))
        finally:
            os.close(fd)


class Store:
    def __init__(self, path: str) -> None:
        self.lock = threading.RLock()
        self.db = sqlite3.connect(path, check_same_thread=False, isolation_level=None, timeout=10)
        self.db.row_factory = sqlite3.Row
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("PRAGMA synchronous=FULL")
        self.db.executescript(
            """
            CREATE TABLE IF NOT EXISTS pairing (
              id INTEGER PRIMARY KEY CHECK (id = 1),
              code_hash TEXT NOT NULL,
              expires_at REAL NOT NULL,
              failures INTEGER NOT NULL DEFAULT 0,
              consumed INTEGER NOT NULL DEFAULT 0,
              created_at REAL NOT NULL
            );
            CREATE TABLE IF NOT EXISTS devices (
              device_id TEXT PRIMARY KEY,
              device_label TEXT NOT NULL,
              public_key_spki_b64 TEXT NOT NULL,
              created_at REAL NOT NULL,
              revoked INTEGER NOT NULL DEFAULT 0,
              revoked_at REAL,
              last_seen_at REAL
            );
            CREATE TABLE IF NOT EXISTS nonces (
              device_id TEXT NOT NULL,
              nonce TEXT NOT NULL,
              seen_at REAL NOT NULL,
              PRIMARY KEY (device_id, nonce)
            );
            CREATE TABLE IF NOT EXISTS idempotency (
              device_id TEXT NOT NULL,
              idem_key TEXT NOT NULL,
              action TEXT NOT NULL,
              response_json TEXT NOT NULL,
              created_at REAL NOT NULL,
              PRIMARY KEY (device_id, idem_key)
            );
            CREATE TABLE IF NOT EXISTS hits (
              kind TEXT NOT NULL,
              key TEXT NOT NULL,
              at REAL NOT NULL
            );
            CREATE INDEX IF NOT EXISTS hits_kind_key ON hits (kind, key, at);
            CREATE TABLE IF NOT EXISTS mock_vehicle (
              id INTEGER PRIMARY KEY CHECK (id = 1),
              state_json TEXT NOT NULL
            );
            """
        )
        try:
            os.chmod(path, 0o600)
        except OSError:
            pass

    # pairing
    def issue_pairing_code(self, now: float) -> tuple[str, float]:
        code = generate_pairing_code()
        expires = now + PAIRING_TTL_SECONDS
        with self.lock:
            self.db.execute(
                "INSERT INTO pairing (id, code_hash, expires_at, failures, consumed, created_at) VALUES (1, ?, ?, 0, 0, ?) "
                "ON CONFLICT(id) DO UPDATE SET code_hash=excluded.code_hash, expires_at=excluded.expires_at, "
                "failures=0, consumed=0, created_at=excluded.created_at",
                (code_hash(code), expires, now),
            )
        return code, expires

    # rate windows
    def count_hits(self, kind: str, key: str, now: float, window: float) -> int:
        self.db.execute("DELETE FROM hits WHERE at < ?", (now - max(window, 3600.0),))
        row = self.db.execute(
            "SELECT COUNT(*) AS n FROM hits WHERE kind=? AND key=? AND at > ?", (kind, key, now - window)
        ).fetchone()
        return int(row["n"])

    def add_hit(self, kind: str, key: str, now: float) -> None:
        self.db.execute("INSERT INTO hits (kind, key, at) VALUES (?, ?, ?)", (kind, key, now))

    def last_hit(self, kind: str, key: str) -> float | None:
        row = self.db.execute("SELECT MAX(at) AS m FROM hits WHERE kind=? AND key=?", (kind, key)).fetchone()
        return None if row is None or row["m"] is None else float(row["m"])


STORE: Store | None = None


def store() -> Store:
    assert STORE is not None
    return STORE


# ---------------------------------------------------------------- backends


class UpstreamError(Exception):
    pass


class HomelinkUnavailable(UpstreamError):
    pass


class FrunkUnavailable(UpstreamError):
    pass


class ControlUnavailable(UpstreamError):
    def __init__(self, code: str, label: str) -> None:
        super().__init__(f"{label} unavailable")
        self.code = code
        self.label = label


# Extra controls: action -> (entity template, domain, service, unavailable family, label)
EXTRA_CONTROLS = {
    "flash_lights": ("button.{p}_flash_lights", "button", "press", "flash_lights", "Flash lights"),
    "honk_horn": ("button.{p}_honk_horn", "button", "press", "honk_horn", "Horn"),
    "charge_port_open": ("cover.{p}_charge_port_door", "cover", "open_cover", "charge_port", "Charge port"),
    "charge_port_close": ("cover.{p}_charge_port_door", "cover", "close_cover", "charge_port", "Charge port"),
    "charge_start": ("switch.{p}_charge", "switch", "turn_on", "charge", "Charging"),
    "charge_stop": ("switch.{p}_charge", "switch", "turn_off", "charge", "Charging"),
    "sentry_on": ("switch.{p}_sentry_mode", "switch", "turn_on", "sentry", "Sentry mode"),
    "sentry_off": ("switch.{p}_sentry_mode", "switch", "turn_off", "sentry", "Sentry mode"),
    "windows_vent": ("cover.{p}_windows", "cover", "open_cover", "windows", "Windows"),
    "windows_close": ("cover.{p}_windows", "cover", "close_cover", "windows", "Windows"),
    "seat_heat_driver": ("select.{p}_seat_heater_front_left", "select", "select_option", "seat_heat", "Driver seat heater"),
    "steering_wheel_heat_on": ("switch.{p}_steering_wheel_heater", "switch", "turn_on", "steering_wheel_heat", "Steering wheel heater"),
    "steering_wheel_heat_off": ("switch.{p}_steering_wheel_heater", "switch", "turn_off", "steering_wheel_heat", "Steering wheel heater"),
}
SEAT_HEAT_LEVELS = ("off", "low", "medium", "high")
CONTROL_FAMILIES = {c[3]: c[4] for c in EXTRA_CONTROLS.values()}


def valid_seat_level(level: Any) -> bool:
    return type(level) is int and 0 <= level <= 3


def _ha_token() -> str:
    try:
        with open(HA_TOKEN_FILE, "r", encoding="utf-8") as fh:
            token = fh.read().strip()
    except OSError as exc:
        raise UpstreamError("HA token file unavailable") from exc
    if not token:
        raise UpstreamError("HA token empty")
    return token


def _ha_request(method: str, path: str, payload: dict[str, Any] | None = None) -> Any:
    data = None if payload is None else json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(HA_BASE_URL + path, data=data, method=method)
    req.add_header("Authorization", "Bearer " + _ha_token())
    req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=HA_TIMEOUT) as resp:
            raw = resp.read()
    except urllib.error.HTTPError as exc:
        raise UpstreamError(f"HA HTTP {exc.code} on {path}") from exc
    except (urllib.error.URLError, socket.timeout, TimeoutError, OSError) as exc:
        raise UpstreamError(f"HA unreachable on {path}: {type(exc).__name__}") from exc
    try:
        return json.loads(raw.decode("utf-8")) if raw else None
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise UpstreamError("HA returned non-JSON") from exc


def _f_to_c(value: float, unit: str | None) -> float:
    if unit and "F" in unit:
        return (value - 32.0) * 5.0 / 9.0
    return value


def _c_to_f(value: float) -> float:
    return value * 9.0 / 5.0 + 32.0


def _num(state: str | None) -> float | None:
    try:
        return float(state)  # type: ignore[arg-type]
    except (TypeError, ValueError):
        return None


def _parse_ha_time(value: Any) -> float | None:
    if not isinstance(value, str) or not value:
        return None
    try:
        return datetime.fromisoformat(value.replace("Z", "+00:00")).timestamp()
    except ValueError:
        return None


CHARGING_LABELS = {
    "starting": "Starting",
    "charging": "Charging",
    "stopped": "Stopped",
    "complete": "Complete",
    "disconnected": "Disconnected",
    "no_power": "NoPower",
}


class HomeAssistantBackend:
    """Reads HA's cached car entities (REST GET /api/states) and calls HA services for commands."""

    name = "homeassistant"

    def _eid(self, suffix: str) -> str:
        return suffix.format(p=HA_PREFIX)

    def snapshot(self) -> dict[str, Any]:
        states = _ha_request("GET", "/api/states")
        if not isinstance(states, list):
            raise UpstreamError("HA states not a list")
        by_id = {s.get("entity_id"): s for s in states if isinstance(s, dict)}

        def ent(suffix: str) -> dict[str, Any]:
            return by_id.get(self._eid(suffix)) or {}

        def st(suffix: str) -> str:
            return str(ent(suffix).get("state", "unknown"))

        def unit(suffix: str) -> str | None:
            return (ent(suffix).get("attributes") or {}).get("unit_of_measurement")

        vehicle_state = st("sensor.{p}_vehicle_state")
        asleep = vehicle_state in ("asleep", "offline")

        as_of = _parse_ha_time(st("sensor.{p}_data_as_of"))
        if as_of is None:
            candidates = [
                _parse_ha_time(ent(s).get("last_updated"))
                for s in (
                    "sensor.{p}_battery_level",
                    "lock.{p}_lock",
                    "climate.{p}_climate",
                    "sensor.{p}_vehicle_state",
                )
            ]
            valid = [c for c in candidates if c is not None]
            as_of = max(valid) if valid else time.time()

        battery = _num(st("sensor.{p}_battery_level"))
        rng = _num(st("sensor.{p}_battery_range"))
        inside = _num(st("sensor.{p}_inside_temperature"))
        outside = _num(st("sensor.{p}_outside_temperature"))
        charging = st("sensor.{p}_charging")
        return {
            "asleep": asleep,
            "updated_at_epoch": as_of,
            "battery_pct": int(round(battery)) if battery is not None else 0,
            "range_mi": int(round(rng)) if rng is not None else 0,
            "charging_state": CHARGING_LABELS.get(charging, charging.capitalize() if charging else "Unknown"),
            "locked": st("lock.{p}_lock") == "locked",
            "climate_on": st("climate.{p}_climate") not in ("off", "unknown", "unavailable"),
            "inside_temp_c": round(_f_to_c(inside, unit("sensor.{p}_inside_temperature")), 1) if inside is not None else 0.0,
            "outside_temp_c": round(_f_to_c(outside, unit("sensor.{p}_outside_temperature")), 1) if outside is not None else 0.0,
            "defrost_on": st("switch.{p}_defrost") == "on",
            "sentry_on": st("switch.{p}_sentry_mode") == "on",
            "trunk_open": st("cover.{p}_trunk") in ("open", "opening", "closing"),
            "frunk_open": st("cover.{p}_frunk") in ("open", "opening", "closing"),
        }

    def _service(self, domain: str, service: str, data: dict[str, Any]) -> None:
        _ha_request("POST", f"/api/services/{domain}/{service}", data)

    def execute(self, action: str, temp_c: float | None, snapshot: dict[str, Any], level: int | None = None, allow_wake: bool = True) -> None:
        p = HA_PREFIX
        if action in EXTRA_CONTROLS:
            template, domain, service, family, label = EXTRA_CONTROLS[action]
            entity = template.format(p=p)
            unavailable = ControlUnavailable(f"{family}_unavailable", label)
            try:
                current = _ha_request("GET", f"/api/states/{entity}")
            except UpstreamError as exc:
                if isinstance(exc.__cause__, urllib.error.HTTPError) and exc.__cause__.code == 404:
                    raise unavailable from exc
                raise
            if not isinstance(current, dict):
                raise unavailable
            state = current.get("state")
            # HA buttons remain "unknown" until their first press; they are still pressable.
            never_pressed = domain == "button" and state == "unknown"
            if not never_pressed and (not isinstance(state, str) or state in ("", "unavailable", "unknown")):
                raise unavailable
            data: dict[str, Any] = {"entity_id": entity}
            if action == "seat_heat_driver":
                if not valid_seat_level(level):
                    raise UpstreamError("invalid seat heater level")
                attrs = current.get("attributes") or {}
                options = attrs.get("options") if isinstance(attrs, dict) else None
                wanted = SEAT_HEAT_LEVELS[level]  # type: ignore[index]
                if not isinstance(options, list):
                    raise unavailable
                match = next((o for o in options if isinstance(o, str) and o.casefold() == wanted), None)
                if match is None:
                    raise unavailable
                data["option"] = match
            self._service(domain, service, data)
            return
        if action == "climate_on":
            climate = _ha_request("GET", f"/api/states/climate.{p}_climate") or {}
            unit = (climate.get("attributes") or {}).get("temperature_unit") or "°F"
            target = temp_c if temp_c is not None else TEMP_C_DEFAULT
            ha_temp = round(_c_to_f(target) * 2.0) / 2.0 if "F" in unit else round(target * 2.0) / 2.0
            self._service("climate", "set_temperature", {"entity_id": f"climate.{p}_climate", "temperature": ha_temp, "hvac_mode": "heat_cool"})
        elif action == "climate_off":
            self._service("climate", "turn_off", {"entity_id": f"climate.{p}_climate"})
        elif action == "defrost_on":
            self._service("switch", "turn_on", {"entity_id": f"switch.{p}_defrost"})
        elif action == "defrost_off":
            self._service("switch", "turn_off", {"entity_id": f"switch.{p}_defrost"})
        elif action == "lock":
            self._service("lock", "lock", {"entity_id": f"lock.{p}_lock"})
        elif action == "unlock":
            self._service("lock", "unlock", {"entity_id": f"lock.{p}_lock"})
        elif action == "trunk_toggle":
            service = "close_cover" if snapshot.get("trunk_open") else "open_cover"
            self._service("cover", service, {"entity_id": f"cover.{p}_trunk"})
        elif action == "garage_homelink":
            entity = f"button.{p}_homelink"
            try:
                homelink = _ha_request("GET", f"/api/states/{entity}")
            except UpstreamError as exc:
                if isinstance(exc.__cause__, urllib.error.HTTPError) and exc.__cause__.code == 404:
                    raise HomelinkUnavailable("HomeLink entity unavailable") from exc
                raise
            if not isinstance(homelink, dict) or homelink.get("state") in (None, "", "unavailable", "unknown"):
                raise HomelinkUnavailable("HomeLink entity unavailable")
            self._service("button", "press", {"entity_id": entity})
        elif action == "frunk_open":
            entity = f"cover.{p}_frunk"
            try:
                frunk = _ha_request("GET", f"/api/states/{entity}")
            except UpstreamError as exc:
                if isinstance(exc.__cause__, urllib.error.HTTPError) and exc.__cause__.code == 404:
                    raise FrunkUnavailable("Frunk entity unavailable") from exc
                raise
            if not isinstance(frunk, dict) or frunk.get("state") in (None, "", "unavailable", "unknown"):
                raise FrunkUnavailable("Frunk entity unavailable")
            if frunk.get("state") not in ("open", "opening"):
                self._service("cover", "open_cover", {"entity_id": entity})
        elif action in ("pet_mode_on", "pet_mode_off"):
            raise ControlUnavailable("pet_mode_unavailable", "Pet Mode")
        elif action in ("bioweapon_mode_on", "bioweapon_mode_off"):
            raise ControlUnavailable("bioweapon_mode_unavailable", "Bioweapon Defense Mode")
        else:
            raise UpstreamError("unmapped action")


MOCK_DEFAULT = {
    "asleep": False,
    "updated_at_epoch": 0.0,
    "battery_pct": 78,
    "range_mi": 238,
    "charging_state": "Disconnected",
    "locked": True,
    "climate_on": False,
    "inside_temp_c": 14.2,
    "outside_temp_c": 6.0,
    "defrost_on": False,
    "sentry_on": True,
    "trunk_open": False,
    "frunk_open": False,
    "cabin_setpoint_c": TEMP_C_DEFAULT,
}


class MockBackend:
    """Simulated vehicle for contract tests only (VWG_BACKEND=mock)."""

    name = "mock"

    def _load(self) -> dict[str, Any]:
        row = store().db.execute("SELECT state_json FROM mock_vehicle WHERE id=1").fetchone()
        if row is None:
            state = dict(MOCK_DEFAULT)
            state["updated_at_epoch"] = time.time()
            self._save(state)
            return state
        return json.loads(row["state_json"])

    def _save(self, state: dict[str, Any]) -> None:
        store().db.execute(
            "INSERT INTO mock_vehicle (id, state_json) VALUES (1, ?) ON CONFLICT(id) DO UPDATE SET state_json=excluded.state_json",
            (json.dumps(state),),
        )

    def snapshot(self) -> dict[str, Any]:
        with store().lock:
            return self._load()

    def set_asleep(self, asleep: bool | None) -> bool:
        with store().lock:
            state = self._load()
            state["asleep"] = (not state["asleep"]) if asleep is None else bool(asleep)
            self._save(state)
            return bool(state["asleep"])

    def set_unavailable(self, family: str, unavailable: bool | None) -> bool:
        if family not in CONTROL_FAMILIES:
            raise ValueError("unknown control family")
        with store().lock:
            v = self._load()
            flags = v.setdefault("unavailable_controls", {})
            flags[family] = (not flags.get(family, False)) if unavailable is None else unavailable
            self._save(v)
            return bool(flags[family])

    def execute(self, action: str, temp_c: float | None, snapshot: dict[str, Any], level: int | None = None, allow_wake: bool = True) -> None:
        with store().lock:
            v = self._load()
            if action in EXTRA_CONTROLS:
                family = EXTRA_CONTROLS[action][3]
                if (v.get("unavailable_controls") or {}).get(family):
                    raise ControlUnavailable(f"{family}_unavailable", CONTROL_FAMILIES[family])
            v["asleep"] = False
            if action == "climate_on":
                v["climate_on"] = True
                v["cabin_setpoint_c"] = temp_c if temp_c is not None else TEMP_C_DEFAULT
                v["inside_temp_c"] = v["cabin_setpoint_c"]
            elif action == "climate_off":
                v["climate_on"] = False
            elif action == "defrost_on":
                v["defrost_on"] = True
            elif action == "defrost_off":
                v["defrost_on"] = False
            elif action == "lock":
                v["locked"] = True
            elif action == "unlock":
                v["locked"] = False
            elif action == "trunk_toggle":
                v["trunk_open"] = not v["trunk_open"]
            elif action == "garage_homelink":
                pass  # simulated HomeLink press; no vehicle state changes
            elif action == "frunk_open":
                v["frunk_open"] = True
            elif action in ("pet_mode_on", "pet_mode_off", "bioweapon_mode_on", "bioweapon_mode_off"):
                controls = v.setdefault("controls", {})
                controls[action] = action.endswith("_on")
            elif action in EXTRA_CONTROLS:
                controls = v.setdefault("controls", {})
                if action in ("flash_lights", "honk_horn"):
                    controls[action] = int(controls.get(action, 0)) + 1
                elif action == "seat_heat_driver":
                    if not valid_seat_level(level):
                        raise UpstreamError("invalid seat heater level")
                    controls[action] = level
                elif action in ("sentry_on", "sentry_off"):
                    v["sentry_on"] = action == "sentry_on"
                else:
                    family = EXTRA_CONTROLS[action][3]
                    controls[family] = EXTRA_CONTROLS[action][2] in ("open_cover", "turn_on")
            v["updated_at_epoch"] = time.time()
            self._save(v)


def _select_backend() -> Any:
    if BACKEND == "mock":
        return MockBackend()
    if BACKEND == "fleet":
        from fleet_backend import FleetBackend
        return FleetBackend()
    if BACKEND == "homeassistant":
        return HomeAssistantBackend()
    raise SystemExit(f"unknown VWG_BACKEND {BACKEND}")


BACKEND_IMPL: Any = _select_backend()


# ---------------------------------------------------------------- HTTP


class GatewayHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


class GatewayRequestHandler(BaseHTTPRequestHandler):
    server: GatewayHTTPServer
    protocol_version = "HTTP/1.1"
    server_version = "vehicle-watch-gateway"
    sys_version = ""

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A003
        return

    def do_GET(self) -> None:  # noqa: N802
        self._dispatch()

    def do_POST(self) -> None:  # noqa: N802
        self._dispatch()

    def do_PUT(self) -> None:  # noqa: N802
        self._dispatch()

    def do_DELETE(self) -> None:  # noqa: N802
        self._dispatch()

    def _dispatch(self) -> None:
        request_id = generate_request_id()
        try:
            self._route(request_id)
        except Exception as exc:  # never leak internals
            audit("internal_error", request_id=request_id, error=type(exc).__name__)
            try:
                self._send_error_json(502, "upstream_error", "Gateway error.", request_id)
            except Exception:
                pass

    def _route(self, request_id: str) -> None:
        path = urlsplit(self.path).path
        path_and_query = self.path
        body = self._read_body()
        if body is None:
            self._send_error_json(400, "upstream_error", "Request body too large.", request_id)
            self.close_connection = True
            return

        if path == "/v1/health" and self.command == "GET":
            self._send_json(200, {"ok": True}, request_id)
            return
        if path == "/v1/enroll" and self.command == "POST":
            self._handle_enroll(body, request_id)
            return
        if path.startswith("/admin/") or path.startswith("/ctl"):
            self._send_error_json(404, "upstream_error", "Unknown endpoint.", request_id)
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

    def _read_body(self) -> bytes | None:
        length_header = self.headers.get("Content-Length")
        if not length_header:
            return b""
        try:
            length = int(length_header)
        except ValueError:
            return b""
        if length <= 0:
            return b""
        if length > MAX_BODY_BYTES:
            return None
        return self.rfile.read(length)

    def _client_ip(self) -> str:
        # Behind the Cloudflare Tunnel, cloudflared sets CF-Connecting-IP. The
        # listener is loopback-only on the host, so only the tunnel (or a local
        # process) can reach it.
        cf = self.headers.get("CF-Connecting-IP")
        if cf and len(cf) <= 64:
            return cf.strip()
        return self.client_address[0]

    def _handle_enroll(self, body: bytes, request_id: str) -> None:
        s = store()
        now = time.time()
        client_ip = self._client_ip()
        with s.lock:
            if s.count_hits("enroll", client_ip, now, ENROLL_RATE_WINDOW_SECONDS) >= ENROLL_RATE_LIMIT_PER_WINDOW:
                audit("enroll_rate_limited", request_id=request_id, client=client_ip)
                self._send_error_json(429, "rate_limited", "Too many enrollment attempts.", request_id,
                                      extra_headers={"Retry-After": str(ENROLL_RATE_WINDOW_SECONDS)})
                return
            s.add_hit("enroll", client_ip, now)

            try:
                payload = json.loads(body.decode("utf-8") or "{}")
                if not isinstance(payload, dict):
                    raise ValueError("not an object")
            except (UnicodeDecodeError, json.JSONDecodeError, ValueError):
                self._send_error_json(400, "upstream_error", "Enrollment body must be JSON.", request_id)
                return

            pairing_code = str(payload.get("pairing_code") or "")
            device_label = str(payload.get("device_label") or "My Watch")[:64]
            public_key_spki_b64 = str(payload.get("public_key_spki_b64") or "")

            row = s.db.execute("SELECT * FROM pairing WHERE id=1").fetchone()
            active = (
                row is not None
                and not row["consumed"]
                and row["failures"] < PAIRING_MAX_FAILURES
                and now < row["expires_at"]
            )
            matches = active and hmac.compare_digest(code_hash(pairing_code), row["code_hash"])
            if not matches:
                if active:
                    failures = int(row["failures"]) + 1
                    s.db.execute(
                        "UPDATE pairing SET failures=?, consumed=? WHERE id=1",
                        (failures, 1 if failures >= PAIRING_MAX_FAILURES else 0),
                    )
                audit("enroll_rejected", request_id=request_id, client=client_ip, reason="bad_or_inactive_code")
                self._send_error_json(401, "invalid_signature", "Pairing code is invalid, expired, or locked.", request_id)
                return

            try:
                load_p256_spki(public_key_spki_b64)
            except Exception:
                failures = int(row["failures"]) + 1
                s.db.execute(
                    "UPDATE pairing SET failures=?, consumed=? WHERE id=1",
                    (failures, 1 if failures >= PAIRING_MAX_FAILURES else 0),
                )
                audit("enroll_rejected", request_id=request_id, client=client_ip, reason="bad_public_key")
                self._send_error_json(400, "invalid_signature",
                                      "public_key_spki_b64 must be standard base64 SPKI for ECDSA P-256.", request_id)
                return

            # Atomic single-use consume.
            cur = s.db.execute("UPDATE pairing SET consumed=1 WHERE id=1 AND consumed=0")
            if cur.rowcount != 1:
                self._send_error_json(401, "invalid_signature", "Pairing code is invalid, expired, or locked.", request_id)
                return
            device_id = generate_device_id()
            s.db.execute(
                "INSERT INTO devices (device_id, device_label, public_key_spki_b64, created_at) VALUES (?, ?, ?, ?)",
                (device_id, device_label, public_key_spki_b64, now),
            )
            response = {
                "ok": True,
                "device_id": device_id,
                "vehicle_alias": VEHICLE_ALIAS,
                "server_time": utc_now_iso(now),
            }
        audit("enroll_ok", request_id=request_id, client=client_ip, device_id=device_id, device_label=device_label)
        self._send_json(201, response, request_id)

    def _authenticate(self, path_and_query: str, body: bytes, request_id: str):
        s = store()
        now = time.time()
        device_id = self.headers.get(HEADER_DEVICE)
        timestamp = self.headers.get(HEADER_TIMESTAMP)
        nonce = self.headers.get(HEADER_NONCE)
        signature = self.headers.get(HEADER_SIGNATURE)

        def error(status: int, code: str, message: str):
            payload: dict[str, Any] = {"ok": False, "error": code, "message": message, "request_id": request_id}
            if code == "timestamp_skew":
                payload["server_time"] = utc_now_iso(now)
            audit("auth_rejected", request_id=request_id, device_id=(device_id or "")[:40], path=urlsplit(self.path).path[:80], reason=code)
            return status, payload, {}

        if not device_id or not timestamp or not nonce or not signature:
            return error(401, "invalid_signature", "Signed request headers are required.")

        with s.lock:
            device = s.db.execute("SELECT * FROM devices WHERE device_id=?", (device_id,)).fetchone()
            if device is None:
                return error(401, "invalid_signature", "Unknown device.")
            if device["revoked"]:
                return error(401, "device_revoked", "Device revoked.")

            try:
                timestamp_epoch = int(timestamp)
            except ValueError:
                return error(401, "timestamp_skew", "Timestamp must be unix epoch seconds.")
            if abs(now - timestamp_epoch) > TIMESTAMP_SKEW_SECONDS:
                return error(401, "timestamp_skew", "Timestamp is outside the allowed skew window.")

            if not nonce_is_acceptable(nonce):
                return error(401, "invalid_signature", "Nonce must be UUIDv4 or at least 16 bytes.")

            try:
                public_key = load_p256_spki(device["public_key_spki_b64"])
            except Exception:
                return error(401, "invalid_signature", "Stored public key invalid.")
            canonical = canonical_string(self.command, path_and_query, body, timestamp, nonce).encode("utf-8")
            if not verify_der_signature(public_key, signature, canonical):
                return error(401, "invalid_signature", "Signature verification failed.")

            s.db.execute("DELETE FROM nonces WHERE seen_at < ?", (now - NONCE_REPLAY_TTL_SECONDS,))
            try:
                s.db.execute("INSERT INTO nonces (device_id, nonce, seen_at) VALUES (?, ?, ?)", (device_id, nonce, now))
            except sqlite3.IntegrityError:
                return error(401, "replay_detected", "Nonce was already used.")
            s.db.execute("UPDATE devices SET last_seen_at=? WHERE device_id=?", (now, device_id))
        return None

    def _handle_status(self, device_id: str, request_id: str) -> None:
        s = store()
        now = time.time()
        with s.lock:
            if s.count_hits("status", device_id, now, 60.0) >= STATUS_RATE_LIMIT_PER_MIN:
                self._send_error_json(429, "rate_limited", "Status rate limit exceeded.", request_id,
                                      extra_headers={"Retry-After": "5"})
                return
            s.add_hit("status", device_id, now)
        try:
            snap = BACKEND_IMPL.snapshot()
        except UpstreamError as exc:
            audit("status_upstream_error", request_id=request_id, device_id=device_id, error=str(exc)[:120])
            self._send_error_json(502, "upstream_error", "Cached vehicle status unavailable.", request_id)
            return
        except Exception as exc:
            from fleet_backend import FleetError
            if not isinstance(exc, FleetError):
                raise
            audit("status_upstream_error", request_id=request_id, device_id=device_id, error=exc.code)
            self._send_error_json(502, "upstream_error", "Cached vehicle status unavailable.", request_id)
            return
        updated = float(snap.get("updated_at_epoch") or now)
        payload = {
            "ok": True,
            "asleep": bool(snap["asleep"]),
            "updated_at": utc_now_iso(updated),
            "stale_seconds": max(0, int(now - updated)),
            "battery_pct": int(snap["battery_pct"]),
            "range_mi": int(snap["range_mi"]),
            "charging_state": str(snap["charging_state"]),
            "locked": bool(snap["locked"]),
            "climate_on": bool(snap["climate_on"]),
            "inside_temp_c": float(snap["inside_temp_c"]),
            "outside_temp_c": float(snap["outside_temp_c"]),
            "defrost_on": bool(snap["defrost_on"]),
            "sentry_on": bool(snap["sentry_on"]),
            "trunk_open": bool(snap["trunk_open"]),
            "frunk_open": bool(snap["frunk_open"]),
        }
        audit("status_ok", request_id=request_id, device_id=device_id)
        self._send_json(200, payload, request_id)

    def _handle_command(self, device_id: str, action: str, body: bytes, request_id: str) -> None:
        s = store()
        now = time.time()
        if action not in COMMAND_ALLOWLIST:
            audit("command_rejected", request_id=request_id, device_id=device_id, action=action[:40], reason="command_not_allowed")
            self._send_error_json(403, "command_not_allowed", "Command is not on the v1 allowlist.", request_id)
            return

        try:
            payload = json.loads(body.decode("utf-8") or "{}")
            if not isinstance(payload, dict):
                raise ValueError("not an object")
        except (UnicodeDecodeError, json.JSONDecodeError, ValueError):
            self._send_error_json(400, "upstream_error", "Command body must be JSON.", request_id)
            return

        allow_wake = payload.get("allow_wake", True)
        if not isinstance(allow_wake, bool):
            self._send_error_json(400, "upstream_error", "allow_wake must be a boolean.", request_id)
            return
        idempotency_key = payload.get("idempotency_key")
        if not isinstance(idempotency_key, str) or not idempotency_key or len(idempotency_key) > 128:
            self._send_error_json(400, "upstream_error", "idempotency_key is required.", request_id)
            return
        level = None
        if action == "seat_heat_driver":
            level = payload.get("level")
            if not valid_seat_level(level):
                self._send_error_json(400, "invalid_request", "level must be an integer from 0 to 3.", request_id)
                return
        try:
            temp_c = clamp_temp_c(payload.get("temp_c")) if action == "climate_on" else None
        except ValueError:
            self._send_error_json(400, "upstream_error", "temp_c must be a number.", request_id)
            return

        with s.lock:
            s.db.execute("DELETE FROM idempotency WHERE created_at < ?", (now - IDEMPOTENCY_TTL_SECONDS,))
            cached = s.db.execute(
                "SELECT action, response_json FROM idempotency WHERE device_id=? AND idem_key=?",
                (device_id, idempotency_key),
            ).fetchone()
            if cached is not None:
                audit("command_idempotent_replay", request_id=request_id, device_id=device_id, action=action)
                self._send_json(200, json.loads(cached["response_json"]), request_id)
                return

            action_key = f"{device_id}|{action}"
            last_action_at = s.last_hit("cmd_action", action_key)
            if s.count_hits("cmd", device_id, now, 60.0) >= COMMAND_RATE_LIMIT_PER_MIN or (
                last_action_at is not None and now - last_action_at < COMMAND_ACTION_COOLDOWN_SECONDS
            ):
                audit("command_rate_limited", request_id=request_id, device_id=device_id, action=action)
                self._send_error_json(429, "rate_limited", "Command rate limit exceeded.", request_id,
                                      extra_headers={"Retry-After": "5"})
                return

            if not COMMANDS_ENABLED:
                audit("command_disabled", request_id=request_id, device_id=device_id, action=action)
                self._send_error_json(502, "upstream_error", "Vehicle commands are disabled.", request_id)
                return

            try:
                snap = BACKEND_IMPL.snapshot()
            except UpstreamError as exc:
                audit("command_upstream_error", request_id=request_id, device_id=device_id, action=action, error=str(exc)[:120])
                self._send_error_json(502, "upstream_error", "Vehicle state unavailable.", request_id)
                return
            except Exception as exc:
                from fleet_backend import FleetError
                if not isinstance(exc, FleetError):
                    raise
                audit("command_upstream_error", request_id=request_id, device_id=device_id, action=action, error=exc.code)
                self._send_error_json(502, "upstream_error", "Vehicle state unavailable.", request_id)
                return

            woke_car = False
            if snap.get("asleep"):
                if not allow_wake:
                    audit("command_vehicle_asleep", request_id=request_id, device_id=device_id, action=action)
                    self._send_error_json(409, "vehicle_asleep", "Vehicle is asleep and allow_wake is false.", request_id)
                    return
                woke_car = True

            # Reserve idempotency slot before executing so concurrent retries cannot double-fire.
            s.db.execute(
                "INSERT INTO idempotency (device_id, idem_key, action, response_json, created_at) VALUES (?, ?, ?, ?, ?)",
                (device_id, idempotency_key, action, json.dumps({"ok": False, "error": "upstream_error",
                                                                  "message": "Command still in progress.",
                                                                  "request_id": request_id}), now),
            )
            s.add_hit("cmd", device_id, now)
            s.add_hit("cmd_action", action_key, now)

        try:
            if action == "seat_heat_driver":
                BACKEND_IMPL.execute(action, temp_c, snap, level=level, allow_wake=allow_wake)
            else:
                BACKEND_IMPL.execute(action, temp_c, snap, allow_wake=allow_wake)
        except ControlUnavailable as exc:
            with s.lock:
                s.db.execute("DELETE FROM idempotency WHERE device_id=? AND idem_key=?", (device_id, idempotency_key))
            audit("command_failed", request_id=request_id, device_id=device_id, action=action, error=str(exc)[:120])
            self._send_error_json(409, exc.code, f"{exc.label} is unavailable.", request_id)
            return
        except HomelinkUnavailable as exc:
            with s.lock:
                s.db.execute("DELETE FROM idempotency WHERE device_id=? AND idem_key=?", (device_id, idempotency_key))
            audit("command_failed", request_id=request_id, device_id=device_id, action=action, error=str(exc)[:120])
            self._send_error_json(409, "homelink_unavailable", "HomeLink is unavailable.", request_id)
            return
        except FrunkUnavailable as exc:
            with s.lock:
                s.db.execute("DELETE FROM idempotency WHERE device_id=? AND idem_key=?", (device_id, idempotency_key))
            audit("command_failed", request_id=request_id, device_id=device_id, action=action, error=str(exc)[:120])
            self._send_error_json(409, "frunk_unavailable", "Frunk is unavailable.", request_id)
            return
        except UpstreamError as exc:
            with s.lock:
                s.db.execute("DELETE FROM idempotency WHERE device_id=? AND idem_key=?", (device_id, idempotency_key))
            audit("command_failed", request_id=request_id, device_id=device_id, action=action, error=str(exc)[:120])
            self._send_error_json(502, "upstream_error", "Vehicle command failed.", request_id)
            return
        except Exception as exc:
            from fleet_backend import FleetError
            if not isinstance(exc, FleetError):
                raise
            with s.lock:
                s.db.execute("DELETE FROM idempotency WHERE device_id=? AND idem_key=?", (device_id, idempotency_key))
            audit("command_failed", request_id=request_id, device_id=device_id, action=action, error=exc.code,
                  reason=exc.message[:160], **({"level": level} if action == "seat_heat_driver" else {}))
            self._send_error_json(exc.status, exc.code, exc.message, request_id)
            return

        response = {
            "ok": True,
            "action": action,
            "request_id": request_id,
            "woke_car": woke_car,
            "executed_at": utc_now_iso(time.time()),
        }
        with s.lock:
            s.db.execute(
                "UPDATE idempotency SET response_json=? WHERE device_id=? AND idem_key=?",
                (json.dumps(response), device_id, idempotency_key),
            )
        audit("command_ok", request_id=request_id, device_id=device_id, action=action, woke_car=woke_car,
              temp_c=temp_c, backend=BACKEND_IMPL.name, **({"level": level} if action == "seat_heat_driver" else {}))
        self._send_json(200, response, request_id)

    def _send_error_json(self, status: int, code: str, message: str, request_id: str,
                         extra_headers: dict[str, str] | None = None) -> None:
        payload: dict[str, Any] = {"ok": False, "error": code, "message": message, "request_id": request_id}
        if code == "vehicle_refused" and message.startswith("Car refused: "):
            payload["reason"] = message[len("Car refused: "):]
        if code == "timestamp_skew":
            payload["server_time"] = utc_now_iso(time.time())
        self._send_json(status, payload, request_id, extra_headers=extra_headers)

    def _send_json(self, status: int, payload: dict[str, Any], request_id: str,
                   extra_headers: dict[str, str] | None = None) -> None:
        body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        self.send_response_only(status)
        self.send_header("Server", self.version_string())
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Date", http_date(time.time()))
        self.send_header("X-Request-Id", request_id)
        if extra_headers:
            for key, value in extra_headers.items():
                self.send_header(key, value)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)


# ---------------------------------------------------------------- local control socket


def ctl_handle(req: dict[str, Any]) -> dict[str, Any]:
    s = store()
    now = time.time()
    op = req.get("op")
    if op == "pair":
        with s.lock:
            code, expires = s.issue_pairing_code(now)
        audit("pairing_code_issued", expires_at=utc_now_iso(expires))
        return {"ok": True, "pairing_code": code, "expires_at": utc_now_iso(expires), "ttl_seconds": PAIRING_TTL_SECONDS}
    if op == "list":
        with s.lock:
            rows = s.db.execute("SELECT * FROM devices ORDER BY created_at").fetchall()
            p = s.db.execute("SELECT * FROM pairing WHERE id=1").fetchone()
        pairing_active = bool(p is not None and not p["consumed"] and p["failures"] < PAIRING_MAX_FAILURES and now < p["expires_at"])
        return {
            "ok": True,
            "backend": BACKEND_IMPL.name,
            "commands_enabled": COMMANDS_ENABLED,
            "pairing_active": pairing_active,
            "pairing_expires_at": utc_now_iso(p["expires_at"]) if p is not None else None,
            "pairing_failures": int(p["failures"]) if p is not None else 0,
            "devices": [
                {
                    "device_id": r["device_id"],
                    "device_label": r["device_label"],
                    "revoked": bool(r["revoked"]),
                    "created_at": utc_now_iso(r["created_at"]),
                    "last_seen_at": utc_now_iso(r["last_seen_at"]) if r["last_seen_at"] else None,
                }
                for r in rows
            ],
        }
    if op == "revoke":
        device_id = str(req.get("device_id") or "")
        with s.lock:
            cur = s.db.execute("UPDATE devices SET revoked=1, revoked_at=? WHERE device_id=?", (now, device_id))
        if cur.rowcount != 1:
            return {"ok": False, "error": "unknown_device", "device_id": device_id}
        audit("device_revoked", device_id=device_id)
        return {"ok": True, "device_id": device_id, "revoked": True}
    if op == "mock_unavailable" and BACKEND_IMPL.name == "mock":
        family = req.get("family")
        unavailable = req.get("unavailable")
        if not isinstance(family, str) or family not in CONTROL_FAMILIES:
            return {"ok": False, "error": "unknown_control_family"}
        if unavailable is not None and not isinstance(unavailable, bool):
            return {"ok": False, "error": "unavailable must be a boolean"}
        return {"ok": True, "family": family, "unavailable": BACKEND_IMPL.set_unavailable(family, unavailable)}
    if op == "mock_asleep" and BACKEND_IMPL.name == "mock":
        return {"ok": True, "asleep": BACKEND_IMPL.set_asleep(req.get("asleep"))}
    return {"ok": False, "error": "unknown_op"}


class CtlHandler(socketserver.StreamRequestHandler):
    def handle(self) -> None:
        raw = self.rfile.readline(4096)
        try:
            req = json.loads(raw.decode("utf-8") or "{}")
            resp = ctl_handle(req if isinstance(req, dict) else {})
        except Exception as exc:
            resp = {"ok": False, "error": type(exc).__name__}
        self.wfile.write((json.dumps(resp) + "\n").encode("utf-8"))


class CtlServer(socketserver.ThreadingUnixStreamServer):
    daemon_threads = True


def start_ctl() -> CtlServer:
    try:
        os.unlink(CTL_SOCKET)
    except FileNotFoundError:
        pass
    server = CtlServer(CTL_SOCKET, CtlHandler)
    os.chmod(CTL_SOCKET, 0o600)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


def main() -> None:
    global STORE
    os.makedirs(DATA_DIR, exist_ok=True)
    STORE = Store(DB_PATH)
    start_ctl()
    httpd = GatewayHTTPServer((LISTEN_HOST, LISTEN_PORT), GatewayRequestHandler)
    audit("gateway_start", backend=BACKEND_IMPL.name, port=LISTEN_PORT, commands_enabled=COMMANDS_ENABLED)
    print(f"vehicle-watch-gateway listening on {LISTEN_HOST}:{LISTEN_PORT} backend={BACKEND_IMPL.name}", flush=True)
    httpd.serve_forever()


if __name__ == "__main__":
    sys.exit(main())
