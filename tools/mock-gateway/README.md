# Mock v1 Auth Gateway

Local Python 3.11+ stand-in for the VehicleWatch HTTPS gateway. It implements the same canonical signing string, `X-Watch-*` headers, JSON field names, and error codes as `core/crypto`, `core/network`, and `core/model`.

Use this process to exercise enrollment, signed status, allowlisted commands, and error paths (`invalid_signature`, `timestamp_skew`, `replay_detected`, `device_revoked`, `command_not_allowed`, `vehicle_asleep`) without a live vehicle.

## Setup

```bash
cd tools/mock-gateway
python3 -m venv .venv
. .venv/bin/activate
pip install -r requirements.txt
```

Do not commit `.venv/`.

## Run

```bash
python server.py --host 127.0.0.1 --port 8787
```

On startup the server prints a single-use pairing code (5-minute TTL, locked after 5 failed attempts). Optional flags:

| Flag | Purpose |
|---|---|
| `--pairing-code TEST-CODE` | Use a fixed pairing code instead of a generated one |
| `--pairing-ttl 300` | Pairing TTL in seconds |
| `--asleep` | Start with the simulated vehicle asleep |
| `--certfile cert.pem --keyfile key.pem` | Serve HTTPS with a local certificate |

Health check:

```bash
curl -sS http://127.0.0.1:8787/v1/health
```

## Loopback admin helpers

These endpoints accept connections from `127.0.0.1` only.

```bash
# Issue a fresh pairing code
curl -sS -X POST http://127.0.0.1:8787/admin/pairing-code -H 'Content-Type: application/json' -d '{}'

# Toggle or set simulated sleep (status never wakes the car)
curl -sS -X POST http://127.0.0.1:8787/admin/asleep -H 'Content-Type: application/json' -d '{"asleep":true}'

# Revoke an enrolled device_id
curl -sS -X POST http://127.0.0.1:8787/admin/revoke -H 'Content-Type: application/json' -d '{"device_id":"dev_example"}'

# Inspect pairing, sleep, and enrolled devices
curl -sS http://127.0.0.1:8787/admin/state
```

After `device_revoked`, signed calls from that watch fail with `401 {"ok":false,"error":"device_revoked"}`. After setting `asleep` to true, `POST /v1/commands/{action}` with `"allow_wake": false` returns `409 vehicle_asleep`.

### Additional control availability

`POST /admin/controls` with `{"family": "windows", "available": false}` makes the corresponding commands return `409 windows_unavailable`. Omit `available` to toggle the state. Families: `flash_lights`, `honk_horn`, `charge_port`, `charge`, `sentry`, `windows`, `seat_heat`, `steering_wheel_heat`.

## Tests

From the repository root:

```bash
python3 -m venv /tmp/mock-gateway-venv
/tmp/mock-gateway-venv/bin/pip install -r tools/mock-gateway/requirements.txt
/tmp/mock-gateway-venv/bin/pytest tools/mock-gateway/test_server.py
```

The suite generates real ECDSA P-256 keys, signs the Kotlin canonical string, and covers enrollment, signature verification, skew, replay, revocation, cached status, all twenty-two allowlisted commands, and pairing expiry/lockout.

## Watch or emulator testing

The Wear OS app requires HTTPS except for local unit tests. `AndroidManifest.xml` sets `usesCleartextTraffic=false`, so a physical watch or emulator should reach this mock through TLS.

### Emulator with `adb reverse`

1. Start the mock on the development machine (`127.0.0.1:8787`).
2. Reverse the port into the emulator or a USB-connected watch:

   ```bash
   adb reverse tcp:8787 tcp:8787
   ```

3. Terminate TLS on the development machine (self-signed is enough for a lab watch) and reverse the HTTPS port instead, or run the mock with `--certfile` / `--keyfile`.
4. Point the watch at the mock over HTTPS on loopback port 8787 only when a debug build is configured to trust that local certificate. Production pairing should use `https://watch-gateway.example.com`.

Generate a local self-signed certificate (placeholders only):

```bash
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes \
  -keyout /tmp/mock-gateway-key.pem -out /tmp/mock-gateway-cert.pem -days 2 \
  -subj "/CN=localhost"
python server.py --host 127.0.0.1 --port 8787 \
  --certfile /tmp/mock-gateway-cert.pem --keyfile /tmp/mock-gateway-key.pem
```

### Wireless Pixel Watch

Pair the watch with `adb pair` / `adb connect` as described in [docs/SIDELOAD.md](../../docs/SIDELOAD.md), then use `adb reverse` so the watch can reach the mock on loopback. Keep real LAN addresses, hostnames, and pairing codes out of committed files.

### Self-hosted gateway

After the mock path works, enroll the watch against your own gateway at `https://watch-gateway.example.com` using a freshly issued pairing code. See [docs/API_CONTRACT.md](../../docs/API_CONTRACT.md) for the normative request and response shapes.


## Fleet error toggles

`POST /admin/fleet` sets simulated Fleet outcomes. Loopback only.

```json
{"vehicle_refused": true, "reason": "door_open"}
```

- `vehicle_refused: true` makes commands return `409 vehicle_refused`. `message` is `Car refused: <reason>` and `reason` repeats the reason.
- `key_not_paired: true` returns `409 key_not_paired`.
- `location_available: false` returns `409 homelink_unavailable` for `garage_homelink` and `409 windows_unavailable` for `windows_vent` and `windows_close`.
- `upstream_error: true` returns `502 upstream_error`.

`pet_mode_on`, `pet_mode_off`, `bioweapon_mode_on`, and `bioweapon_mode_off` are on the command allowlist.
