"""Tesla Fleet API backend for vehicle-watch-gateway.

Status never wakes the car: connectivity comes from GET /api/1/vehicles, and
vehicle_data is requested only when that list says the car is online. Commands
are signed by tesla-http-proxy. wake_up is sent only when the caller already
decided allow_wake is true and the car is asleep.

The refresh token lives in this gateway's own token store. It is seeded from a
operator-provided seed file.
A rotated refresh token is written to the store before the new access token is
used. The gateway uses only its own token store.
"""

from __future__ import annotations

import fcntl
import hashlib
import json
import os
import socket
import ssl
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Callable

FLEET_ACTIONS = {
    "lock": ("door_lock", {}),
    "unlock": ("door_unlock", {}),
    "climate_on": ("auto_conditioning_start", {}),
    "climate_off": ("auto_conditioning_stop", {}),
    "defrost_on": ("set_preconditioning_max", {"on": True}),
    "defrost_off": ("set_preconditioning_max", {"on": False}),
    "trunk_toggle": ("actuate_trunk", {"which_trunk": "rear"}),
    "frunk_open": ("actuate_trunk", {"which_trunk": "front"}),
    "flash_lights": ("flash_lights", {}),
    "honk_horn": ("honk_horn", {}),
    "charge_port_open": ("charge_port_door_open", {}),
    "charge_port_close": ("charge_port_door_close", {}),
    "charge_start": ("charge_start", {}),
    "charge_stop": ("charge_stop", {}),
    "sentry_on": ("set_sentry_mode", {"on": True}),
    "sentry_off": ("set_sentry_mode", {"on": False}),
    "steering_wheel_heat_on": ("remote_steering_wheel_heater_request", {"on": True}),
    "steering_wheel_heat_off": ("remote_steering_wheel_heater_request", {"on": False}),
    "pet_mode_on": ("set_climate_keeper_mode", {"climate_keeper_mode": 2}),
    "pet_mode_off": ("set_climate_keeper_mode", {"climate_keeper_mode": 0}),
    "bioweapon_mode_on": ("set_bioweapon_mode", {"on": True, "manual_override": True}),
    "bioweapon_mode_off": ("set_bioweapon_mode", {"on": False, "manual_override": True}),
}

CHARGING_LABELS = {
    "starting": "Starting",
    "charging": "Charging",
    "stopped": "Stopped",
    "complete": "Complete",
    "disconnected": "Disconnected",
    "nopower": "NoPower",
    "no_power": "NoPower",
}

DEFAULT_AUTH_BASE = "https://fleet-auth.prd.vn.cloud.tesla.com"
DEFAULT_FLEET_BASE = "https://fleet-api.prd.na.vn.cloud.tesla.com"
DEFAULT_CA_SUBJECT = "VehicleWatch example proxy CA"
DEFAULT_CA_SHA256 = "0000000000000000000000000000000000000000000000000000000000000000"


class FleetError(Exception):
    def __init__(self, code: str, message: str, status: int = 502) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.status = status


def _read_json(path: str) -> dict[str, Any] | None:
    try:
        with open(path, "r", encoding="utf-8") as fh:
            data = json.load(fh)
    except FileNotFoundError:
        return None
    except (OSError, json.JSONDecodeError) as exc:
        raise FleetError("upstream_error", "Fleet token file unreadable") from exc
    if not isinstance(data, dict):
        raise FleetError("upstream_error", "Fleet token file is not an object")
    return data


def _atomic_write(path: str, data: dict[str, Any], mode: int = 0o600) -> None:
    directory = os.path.dirname(path) or "."
    tmp = f"{path}.{os.getpid()}.tmp"
    payload = json.dumps(data, indent=2, sort_keys=True)
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
    try:
        os.write(fd, payload.encode("utf-8"))
        os.fsync(fd)
    finally:
        os.close(fd)
    os.replace(tmp, path)
    os.chmod(path, mode)


def _fingerprint_seed(seed: dict[str, Any]) -> str:
    token = str(seed.get("refresh_token") or "")
    stamp = str(seed.get("updated_at") or seed.get("expires_at") or "")
    return hashlib.sha256((token + "\n" + stamp).encode("utf-8")).hexdigest()


class TokenStore:
    """Gateway-owned refresh-token store with a seed/re-sync path."""

    def __init__(self, store_path: str, seed_path: str) -> None:
        self.store_path = store_path
        self.seed_path = seed_path
        self.lock_path = store_path + ".lock"

    def _locked(self, fn: Callable[[], Any]) -> Any:
        directory = os.path.dirname(self.store_path) or "."
        os.makedirs(directory, exist_ok=True)
        fd = os.open(self.lock_path, os.O_CREAT | os.O_RDWR, 0o600)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX)
            return fn()
        finally:
            fcntl.flock(fd, fcntl.LOCK_UN)
            os.close(fd)

    def load(self) -> dict[str, Any]:
        return self._locked(self._load_unlocked)

    def _load_unlocked(self) -> dict[str, Any]:
        store = _read_json(self.store_path) or {}
        seed = _read_json(self.seed_path)
        if seed and seed.get("refresh_token"):
            seed_fp = _fingerprint_seed(seed)
            if not store.get("refresh_token") or store.get("seed_fingerprint") != seed_fp:
                store = dict(seed)
                store["seed_fingerprint"] = seed_fp
                store["source"] = "seed"
                _atomic_write(self.store_path, store)
        if not store.get("refresh_token"):
            raise FleetError("upstream_error", "Fleet refresh token is not configured")
        return store

    def save_rotation(self, previous: dict[str, Any], refresh_token: str) -> dict[str, Any]:
        def _save() -> dict[str, Any]:
            current = _read_json(self.store_path) or dict(previous)
            current["refresh_token"] = refresh_token
            current["refresh_issued_at"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
            current["updated_at"] = current["refresh_issued_at"]
            if previous.get("seed_fingerprint"):
                current["seed_fingerprint"] = previous["seed_fingerprint"]
            current.pop("access_token", None)
            _atomic_write(self.store_path, current)
            return current

        return self._locked(_save)


def _cert_sha256(path: str) -> tuple[str, str]:
    from cryptography import x509

    with open(path, "rb") as fh:
        pem = fh.read()
    cert = x509.load_pem_x509_certificate(pem)
    der = cert.public_bytes(__import__("cryptography.hazmat.primitives.serialization", fromlist=["Encoding"]).Encoding.DER)
    subject = cert.subject.rfc4514_string()
    return hashlib.sha256(der).hexdigest(), subject


class FleetBackend:
    name = "fleet"

    def __init__(self) -> None:
        self.data_dir = os.environ.get("VWG_DATA_DIR", "/data")
        self.store = TokenStore(
            os.environ.get("VWG_FLEET_TOKEN_STORE", os.path.join(self.data_dir, "fleet-tokens.json")),
            os.environ.get("VWG_FLEET_SEED_FILE", "/run/secrets/fleet_seed.json"),
        )
        self.cache_path = os.environ.get("VWG_FLEET_STATUS_CACHE", os.path.join(self.data_dir, "fleet-status-cache.json"))
        self.ttl = float(os.environ.get("VWG_FLEET_STATUS_TTL_SECONDS", "30"))
        self.timeout = float(os.environ.get("VWG_FLEET_TIMEOUT_SECONDS", "20"))
        self.auth_base = os.environ.get("VWG_FLEET_AUTH_BASE_URL", DEFAULT_AUTH_BASE).rstrip("/")
        self.proxy_url = os.environ.get("VWG_FLEET_PROXY_URL", "https://127.0.0.1:4443").rstrip("/")
        self.ca_path = os.environ.get("VWG_FLEET_PROXY_CA_FILE", "/run/secrets/tesla-proxy-ca.crt")
        self.ca_pin = os.environ.get("VWG_FLEET_PROXY_CA_SHA256", DEFAULT_CA_SHA256).replace(":", "").lower()
        self.ca_subject = os.environ.get("VWG_FLEET_PROXY_CA_SUBJECT") or DEFAULT_CA_SUBJECT
        self.vin = os.environ.get("VWG_FLEET_VIN", "").strip()
        self.vin_suffix = os.environ.get("VWG_FLEET_VIN_SUFFIX", "").strip()
        self._access: str | None = None
        self._access_exp = 0.0
        self._lock = threading_lock()
        self._ssl: ssl.SSLContext | None = None

    def _proxy_context(self) -> ssl.SSLContext:
        if self._ssl is not None:
            return self._ssl
        if not os.path.isfile(self.ca_path):
            raise FleetError("upstream_error", "Tesla proxy CA file is missing")
        digest, subject = _cert_sha256(self.ca_path)
        if digest != self.ca_pin or self.ca_subject not in subject:
            raise FleetError("upstream_error", "Tesla proxy CA is not the pinned CA")
        ctx = ssl.create_default_context(cafile=self.ca_path)
        self._ssl = ctx
        return ctx

    def _http(
        self,
        method: str,
        url: str,
        *,
        token: str | None = None,
        payload: dict[str, Any] | None = None,
        form: dict[str, str] | None = None,
        proxy: bool = False,
    ) -> tuple[int, Any]:
        data = None
        headers = {"Accept": "application/json"}
        if form is not None:
            data = urllib.parse.urlencode(form).encode("utf-8")
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        elif payload is not None:
            data = json.dumps(payload).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, method=method, headers=headers)
        if token:
            req.add_header("Authorization", "Bearer " + token)
        context = self._proxy_context() if proxy else None
        try:
            with urllib.request.urlopen(req, timeout=self.timeout, context=context) as resp:
                raw = resp.read()
                status = resp.status
        except urllib.error.HTTPError as exc:
            raw = exc.read() if exc.fp else b""
            status = exc.code
        except (urllib.error.URLError, socket.timeout, TimeoutError, OSError, ssl.SSLError) as exc:
            raise FleetError("upstream_error", f"Fleet upstream unreachable: {type(exc).__name__}") from exc
        if not raw:
            return status, {}
        try:
            return status, json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            return status, {"error": raw.decode("utf-8", "replace")[:300]}

    def _access_token(self, force: bool = False) -> str:
        with self._lock:
            if not force and self._access and time.time() < self._access_exp - 60:
                return self._access
            stored = self.store.load()
            client_id = str(stored.get("client_id") or os.environ.get("VWG_FLEET_CLIENT_ID") or "")
            if not client_id:
                raise FleetError("upstream_error", "Fleet client id is not configured")
            form = {
                "grant_type": "refresh_token",
                "client_id": client_id,
                "refresh_token": str(stored["refresh_token"]),
            }
            audience = stored.get("audience")
            if isinstance(audience, str) and audience:
                form["audience"] = audience
            status, body = self._http("POST", self.auth_base + "/oauth2/v3/token", form=form)
            if status != 200 or not isinstance(body, dict) or not body.get("access_token"):
                raise FleetError("upstream_error", "Fleet token refresh failed")
            nxt = body.get("refresh_token") or stored["refresh_token"]
            # Persist the rotated refresh token before the access token is used.
            self.store.save_rotation(stored, str(nxt))
            self._access = str(body["access_token"])
            self._access_exp = time.time() + float(body.get("expires_in") or 3600)
            return self._access

    def _fleet_base(self, stored: dict[str, Any] | None = None) -> str:
        env_base = os.environ.get("VWG_FLEET_BASE_URL", "").strip()
        if env_base:
            return env_base.rstrip("/")
        if stored and isinstance(stored.get("base_url"), str) and stored["base_url"]:
            return str(stored["base_url"]).rstrip("/")
        region = ""
        if stored and isinstance(stored.get("region"), str):
            region = stored["region"].lower()
        if region == "eu":
            return "https://fleet-api.prd.eu.vn.cloud.tesla.com"
        return DEFAULT_FLEET_BASE

    def _authed(self, method: str, path: str, payload: dict[str, Any] | None = None, proxy: bool = False) -> tuple[int, Any]:
        token = self._access_token()
        stored = self.store.load()
        base = self.proxy_url if proxy else self._fleet_base(stored)
        status, body = self._http(method, base + path, token=token, payload=payload, proxy=proxy)
        if status == 401:
            token = self._access_token(force=True)
            status, body = self._http(method, base + path, token=token, payload=payload, proxy=proxy)
        return status, body

    def _vehicles(self) -> list[dict[str, Any]]:
        status, body = self._authed("GET", "/api/1/vehicles")
        if status != 200 or not isinstance(body, dict) or not isinstance(body.get("response"), list):
            raise FleetError("upstream_error", "Fleet vehicle list failed")
        return [v for v in body["response"] if isinstance(v, dict)]

    def _select(self, vehicles: list[dict[str, Any]]) -> dict[str, Any]:
        if self.vin:
            for v in vehicles:
                if str(v.get("vin") or "") == self.vin:
                    return v
            raise FleetError("upstream_error", "Configured vehicle is not on this Fleet account")
        if self.vin_suffix:
            matches = [v for v in vehicles if str(v.get("vin") or "").endswith(self.vin_suffix)]
            if len(matches) == 1:
                return matches[0]
            raise FleetError("upstream_error", "Configured vehicle suffix did not match one vehicle")
        if len(vehicles) == 1:
            return vehicles[0]
        raise FleetError("upstream_error", "Fleet vehicle is not uniquely identified")

    def _read_cache(self) -> dict[str, Any] | None:
        try:
            data = _read_json(self.cache_path)
        except FleetError:
            return None
        return data

    def _write_cache(self, snap: dict[str, Any]) -> None:
        try:
            _atomic_write(self.cache_path, snap)
        except OSError:
            pass

    def snapshot(self) -> dict[str, Any]:
        cached = self._read_cache()
        now = time.time()
        if cached and now - float(cached.get("fetched_at_epoch") or 0) < self.ttl:
            return cached
        vehicle = self._select(self._vehicles())
        state = str(vehicle.get("state") or "")
        ident = str(vehicle.get("vin") or vehicle.get("id_s") or vehicle.get("id") or "")
        if state != "online":
            if cached:
                cached = dict(cached)
                cached["asleep"] = True
                cached["fetched_at_epoch"] = now
                self._write_cache(cached)
                return cached
            snap = _empty_snapshot(asleep=True)
            snap["fetched_at_epoch"] = now
            self._write_cache(snap)
            return snap
        query = urllib.parse.urlencode({"endpoints": "charge_state;climate_state;vehicle_state;drive_state;location_data"})
        status, body = self._authed("GET", f"/api/1/vehicles/{urllib.parse.quote(ident)}/vehicle_data?{query}")
        if status == 408 or _looks_asleep(status, body):
            if cached:
                cached = dict(cached)
                cached["asleep"] = True
                cached["fetched_at_epoch"] = now
                return cached
            snap = _empty_snapshot(asleep=True)
            snap["fetched_at_epoch"] = now
            return snap
        if status != 200 or not isinstance(body, dict) or not isinstance(body.get("response"), dict):
            if cached:
                return cached
            raise FleetError("upstream_error", "Fleet vehicle data failed")
        snap = _snapshot_from_vehicle_data(body["response"])
        snap["asleep"] = False
        snap["fetched_at_epoch"] = now
        snap["vin_suffix"] = str(vehicle.get("vin") or "")[-6:]
        self._write_cache(snap)
        return snap

    def _location(self, snap: dict[str, Any]) -> tuple[float, float] | None:
        lat = snap.get("latitude")
        lon = snap.get("longitude")
        if isinstance(lat, (int, float)) and isinstance(lon, (int, float)) and abs(lat) <= 90 and abs(lon) <= 180:
            if lat == 0 and lon == 0:
                return None
            return float(lat), float(lon)
        return None

    def _wake(self, ident: str) -> None:
        status, body = self._authed("POST", f"/api/1/vehicles/{urllib.parse.quote(ident)}/wake_up", {})
        if status >= 400:
            raise FleetError("upstream_error", "Fleet wake failed")
        deadline = time.time() + float(os.environ.get("VWG_FLEET_WAKE_WAIT_SECONDS", "25"))
        while time.time() < deadline:
            vehicle = self._select(self._vehicles())
            if str(vehicle.get("state") or "") == "online":
                return
            time.sleep(2)
        raise FleetError("vehicle_asleep", "Vehicle is asleep.", 409)

    def execute(self, action: str, temp_c: float | None, snapshot: dict[str, Any], level: int | None = None, allow_wake: bool = True) -> None:
        vehicle = self._select(self._vehicles())
        ident = str(vehicle.get("vin") or vehicle.get("id_s") or vehicle.get("id") or "")
        state = str(vehicle.get("state") or "")
        if state != "online":
            if not allow_wake:
                raise FleetError("vehicle_asleep", "Vehicle is asleep and allow_wake is false.", 409)
            self._wake(ident)
            vehicle = self._select(self._vehicles())
            ident = str(vehicle.get("vin") or ident)
        if action == "frunk_open" and snapshot.get("frunk_open"):
            return
        if action == "steering_wheel_heat_on" and snapshot.get("climate_on") is False:
            raise FleetError("vehicle_refused", "Car refused: climate_off", 409)
        if action == "seat_heat_driver" and isinstance(level, int) and level > 0 and snapshot.get("climate_on") is False:
            raise FleetError("vehicle_refused", "Car refused: climate_off", 409)
        if action == "garage_homelink":
            loc = self._location(snapshot)
            if loc is None:
                raise FleetError("homelink_unavailable", "HomeLink location is unavailable.", 409)
            endpoint, body = "trigger_homelink", {"lat": loc[0], "lon": loc[1]}
        elif action in ("windows_vent", "windows_close"):
            loc = self._location(snapshot)
            if loc is None:
                raise FleetError("windows_unavailable", "Window location is unavailable.", 409)
            endpoint = "window_control"
            body = {"command": "vent" if action == "windows_vent" else "close", "lat": loc[0], "lon": loc[1]}
        elif action == "seat_heat_driver":
            if type(level) is not int or not 0 <= level <= 3:
                raise FleetError("invalid_request", "level must be an integer from 0 to 3.", 400)
            endpoint = "remote_seat_heater_request"
            body = {"seat_position": 0, "seat_heater_level": level, "heater": 0, "level": level}
        elif action in FLEET_ACTIONS:
            endpoint, body = FLEET_ACTIONS[action]
            body = dict(body)
        else:
            raise FleetError("upstream_error", "unmapped action")
        self._command(ident, endpoint, body)
        self._update_cached_climate(action)

    def _update_cached_climate(self, action: str) -> None:
        if action in ("climate_on", "defrost_on", "pet_mode_on", "bioweapon_mode_on"):
            new_state = True
        elif action in ("climate_off", "pet_mode_off"):
            new_state = False
        else:
            return
        cached = self._read_cache()
        if isinstance(cached, dict):
            cached = dict(cached)
            cached["climate_on"] = new_state
            self._write_cache(cached)

    def _command(self, ident: str, endpoint: str, body: dict[str, Any]) -> None:
        path = f"/api/1/vehicles/{urllib.parse.quote(ident)}/command/{endpoint}"
        status, resp = self._authed("POST", path, body, proxy=True)
        self._raise_for_command(status, resp)

    def _raise_for_command(self, status: int, resp: Any) -> None:
        text = _error_text(resp)
        lowered = text.lower()
        if status == 408 or _looks_asleep(status, resp):
            raise FleetError("vehicle_asleep", "Vehicle is asleep.", 409)
        if status == 412 or "key not paired" in lowered or "virtual_key" in lowered or "virtual key" in lowered:
            raise FleetError("key_not_paired", "Virtual key is not paired.", 409)
        result = None
        reason = ""
        if isinstance(resp, dict):
            inner = resp.get("response") if isinstance(resp.get("response"), dict) else resp
            if isinstance(inner, dict):
                result = inner.get("result")
                reason = str(inner.get("reason") or "")
        if result is False or "could not execute command" in lowered or "vehicle refused" in lowered:
            reason = _clean_reason(reason or text)
            raise FleetError("vehicle_refused", f"Car refused: {reason or 'no reason given'}", 409)
        if status >= 400 or result is False:
            raise FleetError("upstream_error", "Vehicle command failed.")
        if status >= 300:
            raise FleetError("upstream_error", "Vehicle command failed.")


def threading_lock() -> Any:
    import threading
    return threading.Lock()


def _empty_snapshot(asleep: bool) -> dict[str, Any]:
    return {
        "asleep": asleep,
        "updated_at_epoch": time.time(),
        "battery_pct": 0,
        "range_mi": 0,
        "charging_state": "Unknown",
        "locked": False,
        "climate_on": False,
        "inside_temp_c": 0.0,
        "outside_temp_c": 0.0,
        "defrost_on": False,
        "sentry_on": False,
        "trunk_open": False,
        "frunk_open": False,
    }


def _snapshot_from_vehicle_data(data: dict[str, Any]) -> dict[str, Any]:
    charge = data.get("charge_state") if isinstance(data.get("charge_state"), dict) else {}
    climate = data.get("climate_state") if isinstance(data.get("climate_state"), dict) else {}
    vehicle = data.get("vehicle_state") if isinstance(data.get("vehicle_state"), dict) else {}
    drive = data.get("drive_state") if isinstance(data.get("drive_state"), dict) else {}
    charging = str(charge.get("charging_state") or "")
    label = CHARGING_LABELS.get(charging.lower(), charging.capitalize() if charging else "Unknown")
    battery = charge.get("battery_level")
    rng = charge.get("battery_range")
    inside = climate.get("inside_temp")
    outside = climate.get("outside_temp")
    defrost = climate.get("defrost_mode")
    ts = data.get("drive_state", {}).get("timestamp") if isinstance(data.get("drive_state"), dict) else None
    updated = time.time()
    if isinstance(ts, (int, float)) and ts > 10_000_000_000:
        updated = float(ts) / 1000.0
    elif isinstance(ts, (int, float)) and ts > 0:
        updated = float(ts)
    lat = drive.get("latitude")
    lon = drive.get("longitude")
    snap = {
        "asleep": str(data.get("state") or "online") != "online",
        "updated_at_epoch": updated,
        "battery_pct": int(round(battery)) if isinstance(battery, (int, float)) else 0,
        "range_mi": int(round(rng)) if isinstance(rng, (int, float)) else 0,
        "charging_state": label,
        "locked": bool(vehicle.get("locked")),
        "climate_on": bool(climate.get("is_climate_on")),
        "inside_temp_c": round(float(inside), 1) if isinstance(inside, (int, float)) else 0.0,
        "outside_temp_c": round(float(outside), 1) if isinstance(outside, (int, float)) else 0.0,
        "defrost_on": bool(defrost) and defrost not in (0, "off", "Off"),
        "sentry_on": bool(vehicle.get("sentry_mode")),
        "trunk_open": vehicle.get("rt") not in (0, None, False),
        "frunk_open": vehicle.get("ft") not in (0, None, False),
    }
    if isinstance(lat, (int, float)) and isinstance(lon, (int, float)):
        snap["latitude"] = float(lat)
        snap["longitude"] = float(lon)
    return snap


def _error_text(resp: Any) -> str:
    if isinstance(resp, str):
        return resp
    if not isinstance(resp, dict):
        return ""
    parts = []
    for key in ("error", "error_description", "reason", "message"):
        val = resp.get(key)
        if isinstance(val, str):
            parts.append(val)
    inner = resp.get("response")
    if isinstance(inner, dict):
        for key in ("reason", "error", "string"):
            val = inner.get(key)
            if isinstance(val, str):
                parts.append(val)
    elif isinstance(inner, str):
        parts.append(inner)
    return " ".join(parts)


def _looks_asleep(status: int, resp: Any) -> bool:
    text = _error_text(resp).lower()
    if status == 408:
        return True
    needles = ("asleep", "offline", "could_not_wake", "vehicle unavailable")
    if status == 408:
        return True
    return status >= 400 and any(n in text for n in needles)


def _clean_reason(reason: str) -> str:
    text = reason.strip()
    marker = "car could not execute command:"
    low = text.lower()
    if marker in low:
        text = text[low.index(marker) + len(marker):].strip()
    text = "".join(ch for ch in text if ch.isprintable()).strip()
    low_clean = text.lower()
    if "climate_off" in low_clean or ("climate" in low_clean and "off" in low_clean) or ("hvac" in low_clean and "off" in low_clean):
        return "climate_off"
    return text[:120]
