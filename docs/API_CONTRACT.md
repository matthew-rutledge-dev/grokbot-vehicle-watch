# VehicleWatch v1 Gateway API and Signing Contract

This document is the normative client contract implemented by `core/crypto`, `core/network`, and `core/model`. The local mock in `tools/mock-gateway/` follows the same bytes on the wire.

Base URL placeholder: `https://watch-gateway.example.com`

Public-repo rule: placeholders only. Do not put real VINs, tokens, pairing codes, device IDs, LAN addresses, or private hostnames in requests, logs, or committed files.

## Transport

- Production calls use HTTPS.
- JSON request and response bodies are UTF-8.
- Success and error objects include boolean `ok`.
- Error shape:

```json
{"ok": false, "error": "<code>", "message": "<safe text>", "request_id": "req_example"}
```

The watch client keys off the `error` string. HTTP status is informational.

| Code | Typical HTTP status | Meaning |
|---|---|---|
| `invalid_signature` | 401 | Missing or invalid `X-Watch-*` headers, unknown device, or failed ECDSA verify |
| `timestamp_skew` | 401 | `X-Watch-Timestamp` is outside ±60 seconds of server time |
| `replay_detected` | 401 | `X-Watch-Nonce` was reused for this device inside the 120 s cache |
| `device_revoked` | 401 | Device was revoked; the watch should wipe enrollment and return to pairing |
| `command_not_allowed` | 403 | `{action}` is not on the v1 allowlist |
| `rate_limited` | 429 | Enroll, status, or command rate limit; honor `Retry-After` when present |
| `vehicle_asleep` | 409 | Command requested with `allow_wake: false` while the vehicle is asleep |
| `homelink_unavailable` | 409 | `garage_homelink` requested while the HomeLink entity is missing, `unavailable`, or `unknown`; nothing is pressed |
| `frunk_unavailable` | 409 | `frunk_open` requested while the frunk entity is missing, `unavailable`, or `unknown`; nothing is opened |
| `flash_lights_unavailable` | 409 | Flash lights control is missing, `unavailable`, or has no usable state; no command is sent |
| `honk_horn_unavailable` | 409 | Horn control is missing, `unavailable`, or has no usable state; no command is sent |
| `charge_port_unavailable` | 409 | Charge port control is missing, `unavailable`, or has no usable state; no command is sent |
| `charge_unavailable` | 409 | Charging control is missing, `unavailable`, or has no usable state; no command is sent |
| `sentry_unavailable` | 409 | Sentry mode control is missing, `unavailable`, or has no usable state; no command is sent |
| `windows_unavailable` | 409 | Windows control is missing, `unavailable`, or has no usable state; no command is sent |
| `seat_heat_unavailable` | 409 | Driver seat heater control is missing, `unavailable`, or has no usable state; no command is sent |
| `steering_wheel_heat_unavailable` | 409 | Steering wheel heater control is missing, `unavailable`, or has no usable state; no command is sent |
| `invalid_request` | 400 | Missing or invalid command parameter (for example, `seat_heat_driver` `level` outside `0..3`) |
| `vehicle_refused` | 409 | The vehicle refused the command. `message` is `Car refused: <reason>`, and `reason` repeats the car's reason, for example `door_open` |
| `key_not_paired` | 409 | The Fleet virtual key is not paired with the vehicle |
| `upstream_error` | 502 | Gateway or vehicle upstream failure |

`timestamp_skew` responses include `server_time` (ISO-8601 UTC) so the client can refresh its clock offset. Every response should include an HTTP `Date` header.

## Unsigned endpoints

### `GET /v1/health`

Unauthenticated connectivity and clock probe.

`200 OK`:

```json
{"ok": true}
```

The client estimates `clockOffsetSeconds = serverEpoch - localEpoch` from the `Date` header.

### `POST /v1/enroll`

Unsigned one-time pairing.

Request:

```json
{
  "pairing_code": "ABCD-EFGH",
  "device_label": "My Watch",
  "public_key_spki_b64": "<standard base64 SubjectPublicKeyInfo DER>",
  "key_attestation_chain_b64": ["<optional standard-base64 DER cert>"]
}
```

Rules:

- Pairing code is single-use, 5-minute TTL, and invalidated after 5 failed attempts.
- Enroll is rate-limited to 5 attempts / 15 minutes per client address.
- `public_key_spki_b64` is **standard** base64 (with padding) of the P-256 SubjectPublicKeyInfo DER (`PublicKey.getEncoded()` on Android).
- `key_attestation_chain_b64` is optional in v1: leaf-first standard-base64 X.509 DER certificates.
- `device_label` defaults to the watch model name and must never be a personal identifier.

`201 Created`:

```json
{
  "ok": true,
  "device_id": "dev_a1b2c3d4e5f60718",
  "vehicle_alias": "My Vehicle",
  "server_time": "2026-12-26T17:50:00Z"
}
```

The client stores `device_id`, `vehicle_alias`, and the gateway base URL. The private key never leaves Android Keystore.

## Signed requests

All `/v1/*` paths other than `/v1/health` and `/v1/enroll` require these headers:

| Header | Value |
|---|---|
| `X-Watch-Device` | `device_id` from enrollment |
| `X-Watch-Timestamp` | Unix epoch seconds as a decimal string. Server allows ±60 s skew. |
| `X-Watch-Nonce` | UUIDv4, or at least 16 random bytes encoded as unpadded base64url or hex. Fresh nonce on every attempt, including retries. |
| `X-Watch-Signature` | Unpadded base64url of the ASN.1 DER `SHA256withECDSA` signature. No `=` padding. |

The watch signer uses 16 `SecureRandom` bytes, unpadded base64url, for the nonce.

### Canonical string

UTF-8, `\n`-delimited, **no trailing newline**:

```text
<METHOD_UPPER>
<PATH_AND_QUERY>
<SHA256_HEX_LOWER_OF_RAW_BODY>
<X-Watch-Timestamp>
<X-Watch-Nonce>
```

- `METHOD_UPPER` is the HTTP method in uppercase (`GET`, `POST`).
- `PATH_AND_QUERY` is the encoded request target, including a leading `/` and the raw query string if present. Example: `/v1/status`, `/v1/commands/climate_on`. Scheme and host are omitted.
- The body hash is lowercase hex SHA-256 of the **exact raw bytes** sent. GET requests hash the empty body: `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`.
- Serialize JSON once, hash those bytes, and send those bytes.

Example for `GET /v1/status`:

```text
GET
/v1/status
e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
1767000000
placeholder-nonce
```

Verification:

1. Resolve `X-Watch-Device` to the enrolled P-256 public key. Unknown devices fail as `invalid_signature`. Revoked devices fail as `device_revoked`.
2. Reject timestamps outside ±60 s as `timestamp_skew`.
3. Reject short or malformed nonces as `invalid_signature`.
4. Verify the DER ECDSA signature over the canonical UTF-8 bytes. Failure is `invalid_signature`.
5. Record the nonce in a 120-second per-device replay cache. Reuse is `replay_detected`.

### `GET /v1/status`

Signed. Cached vehicle snapshot only. This call never wakes the vehicle.

Rate limit: 30 requests / minute per device.

`200 OK`:

```json
{
  "ok": true,
  "asleep": false,
  "updated_at": "2026-12-26T17:48:12Z",
  "stale_seconds": 108,
  "battery_pct": 78,
  "range_mi": 238,
  "charging_state": "Disconnected",
  "locked": true,
  "climate_on": false,
  "inside_temp_c": 14.2,
  "outside_temp_c": 6.0,
  "defrost_on": false,
  "sentry_on": true,
  "trunk_open": false,
  "frunk_open": false
}
```

`stale_seconds` is the age of the cached snapshot. The watch shows "updated N min ago" from this field and does not poll in a way that would wake the car.

### `POST /v1/commands/{action}`

Signed. `{action}` must be one of:

- `climate_on`
- `climate_off`
- `defrost_on`
- `defrost_off`
- `lock`
- `unlock`
- `trunk_toggle` (rear trunk only)
- `garage_homelink` (trigger the vehicle's HomeLink)
- `frunk_open` (open the frunk only; the frunk must be closed manually)
- `flash_lights`
- `honk_horn`
- `charge_port_open`
- `charge_port_close`
- `charge_start`
- `charge_stop`
- `sentry_on`
- `sentry_off`
- `windows_vent`
- `windows_close`
- `seat_heat_driver`
- `steering_wheel_heat_on`
- `steering_wheel_heat_off`
- `pet_mode_on` (Fleet `set_climate_keeper_mode` 2, dog / pet mode)
- `pet_mode_off` (Fleet `set_climate_keeper_mode` 0)
- `bioweapon_mode_on` (Fleet `set_bioweapon_mode` on)
- `bioweapon_mode_off` (Fleet `set_bioweapon_mode` off)

Any other action returns `403` with `command_not_allowed`.

Rate limits: 10 commands / minute per device, and 1 command / 5 seconds per action.

Request body:

```json
{"allow_wake": true, "idempotency_key": "11111111-1111-4111-8111-111111111111"}
```

`garage_homelink` triggers the vehicle's HomeLink through Home Assistant `button.press` on `button.<entity_prefix>_homelink`. It uses the same signing, rate limits, idempotency, `allow_wake`, and response shape as the other commands. Before pressing, the gateway reads the cached Home Assistant state of that entity.

| Condition | HTTP status | Error |
|---|---|---|
| Missing or invalid signature | 401 | `invalid_signature` |
| HomeLink entity is missing, `unavailable`, or `unknown` | 409 | `homelink_unavailable` |
| Vehicle is asleep and `allow_wake` is `false` | 409 | `vehicle_asleep` |
| Home Assistant or the vehicle returns an error, including when the vehicle is not near a configured HomeLink location | 502 | `upstream_error` |

`frunk_open` opens the frunk through Home Assistant `cover.open_cover` on `cover.<entity_prefix>_frunk`. Before opening, the gateway reads the cached Home Assistant state of that entity. If the frunk is already `open` or `opening`, the gateway returns the normal `200 OK` response without sending a command to Home Assistant. It uses the same signing, rate limits, idempotency, `allow_wake`, and response shape as the other commands. There is no `frunk_close` or `frunk_toggle` action; both return `403 command_not_allowed`.

| Condition | HTTP status | Error |
|---|---|---|
| Missing or invalid signature | 401 | `invalid_signature` |
| Frunk entity is missing, `unavailable`, or `unknown` | 409 | `frunk_unavailable` |
| Vehicle is asleep and `allow_wake` is `false` | 409 | `vehicle_asleep` |
| Home Assistant or the vehicle returns an error | 502 | `upstream_error` |

`climate_on` may include `"temp_c": 20.5`. The gateway clamps `temp_c` to `15.0..28.0` and defaults to `20.5` when the field is omitted.

- `allow_wake` defaults to `true` when omitted.
- If the vehicle is asleep and `allow_wake` is `false`, the gateway returns `vehicle_asleep` and does not execute the command.
- If the vehicle is asleep and `allow_wake` is `true`, the gateway may wake the vehicle and set `woke_car` to `true`.
- A retry with the same `idempotency_key` returns the original result and does not execute the command again. Retries still use a fresh nonce, timestamp, and signature.

`200 OK`:

```json
{
  "ok": true,
  "action": "climate_on",
  "request_id": "req_example",
  "woke_car": false,
  "executed_at": "2026-12-26T17:50:05Z"
}
```

### Additional vehicle controls

The following commands use the same signing, rate limits, idempotency, `allow_wake`, and response shape as the other commands. The gateway reads the cached Home Assistant state before sending a command.

| Action | Home Assistant service | Entity | Unavailable error (409) |
|---|---|---|---|
| `flash_lights` | `button.press` | `button.<entity_prefix>_flash_lights` | `flash_lights_unavailable` |
| `honk_horn` | `button.press` | `button.<entity_prefix>_honk_horn` | `honk_horn_unavailable` |
| `charge_port_open` | `cover.open_cover` | `cover.<entity_prefix>_charge_port_door` | `charge_port_unavailable` |
| `charge_port_close` | `cover.close_cover` | `cover.<entity_prefix>_charge_port_door` | `charge_port_unavailable` |
| `charge_start` | `switch.turn_on` | `switch.<entity_prefix>_charge` | `charge_unavailable` |
| `charge_stop` | `switch.turn_off` | `switch.<entity_prefix>_charge` | `charge_unavailable` |
| `sentry_on` | `switch.turn_on` | `switch.<entity_prefix>_sentry_mode` | `sentry_unavailable` |
| `sentry_off` | `switch.turn_off` | `switch.<entity_prefix>_sentry_mode` | `sentry_unavailable` |
| `windows_vent` | `cover.open_cover` | `cover.<entity_prefix>_windows` | `windows_unavailable` |
| `windows_close` | `cover.close_cover` | `cover.<entity_prefix>_windows` | `windows_unavailable` |
| `seat_heat_driver` | `select.select_option` | `select.<entity_prefix>_seat_heater_front_left` | `seat_heat_unavailable` |
| `steering_wheel_heat_on` | `switch.turn_on` | `switch.<entity_prefix>_steering_wheel_heater` | `steering_wheel_heat_unavailable` |
| `steering_wheel_heat_off` | `switch.turn_off` | `switch.<entity_prefix>_steering_wheel_heater` | `steering_wheel_heat_unavailable` |

- `seat_heat_driver` requires `"level"` to be an integer from 0 to 3: 0 = off, 1 = low, 2 = medium, 3 = high. The gateway uses the matching value from the select entity's `options` attribute. A missing or invalid level returns `400 invalid_request`.
- Home Assistant reports a button as `unknown` until it has been pressed. For `flash_lights` and `honk_horn`, the gateway therefore allows a button whose state is `unknown`; `unavailable` buttons still return 409.
- If the vehicle is asleep and `allow_wake` is `false`, these commands return `409 vehicle_asleep`.
- A Home Assistant or vehicle error returns `502 upstream_error`.



### Fleet backend

The gateway backend defaults to the Tesla Fleet API. Home Assistant remains available only when `VWG_BACKEND=homeassistant`. The watch wire API, request signing, idempotency, rate limits, `allow_wake`, and audit log are unchanged.

Vehicle commands are signed by the local Tesla command proxy. Status is a short-lived cache of Fleet `vehicle_data`. A status glance reads the vehicle list for connectivity and requests `vehicle_data` only while the car is already online, so it never wakes the car.

| Action | Fleet command |
|---|---|
| `lock` / `unlock` | `door_lock` / `door_unlock` |
| `climate_on` / `climate_off` | `auto_conditioning_start` / `auto_conditioning_stop` |
| `defrost_on` / `defrost_off` | `set_preconditioning_max` on / off |
| `trunk_toggle` | `actuate_trunk` rear |
| `frunk_open` | `actuate_trunk` front; skipped when cached state says the frunk is already open |
| `garage_homelink` | `trigger_homelink` with the cached latitude and longitude |
| `flash_lights` / `honk_horn` | `flash_lights` / `honk_horn` |
| `charge_port_open` / `charge_port_close` | `charge_port_door_open` / `charge_port_door_close` |
| `charge_start` / `charge_stop` | `charge_start` / `charge_stop` |
| `sentry_on` / `sentry_off` | `set_sentry_mode` |
| `windows_vent` / `windows_close` | `window_control` vent / close with cached latitude and longitude |
| `seat_heat_driver` | `remote_seat_heater_request` heater 0, level 0–3 |
| `steering_wheel_heat_on` / `steering_wheel_heat_off` | `remote_steering_wheel_heater_request` |
| `pet_mode_on` / `pet_mode_off` | `set_climate_keeper_mode` 2 / 0 |
| `bioweapon_mode_on` / `bioweapon_mode_off` | `set_bioweapon_mode` with `manual_override: true` |

| Condition | HTTP status | Error |
|---|---|---|
| Vehicle offline or asleep, or Fleet HTTP 408 | 409 | `vehicle_asleep` |
| Car refused the command, for example `door_open` or `climate_off` | 409 | `vehicle_refused` |
| Cached location missing for HomeLink | 409 | `homelink_unavailable` |
| Cached location missing for windows | 409 | `windows_unavailable` |
| Virtual key not paired | 409 | `key_not_paired` |
| Other Fleet or proxy failure | 502 | `upstream_error` |

`steering_wheel_heat_on` and `seat_heat_driver` (levels `1`–`3`) require cabin climate to be on. When climate is off, the gateway returns `409 vehicle_refused` with `reason` `"climate_off"` and `message` `"Car refused: climate_off"` rather than auto-starting climate. Turning them off (`steering_wheel_heat_off`, `seat_heat_driver` level `0`) does not require climate to be on.

`pet_mode_on`, `pet_mode_off`, `bioweapon_mode_on`, and `bioweapon_mode_off` use the same signing, rate limits, idempotency, `allow_wake`, and success response as the other commands. When the Home Assistant backend is selected, those four actions return `409 pet_mode_unavailable` or `409 bioweapon_mode_unavailable` because that backend does not expose them.

## Revocation

An operator can revoke a lost watch by `device_id`. Subsequent signed calls from that device return `401` with `error` = `device_revoked`. The watch client then wipes local enrollment state (`device_id`, cached status), deletes the Keystore alias, and returns to the pairing screen.

Revocation does not require the watch to be online at revoke time. The next signed request observes the revoked flag.

## Client retry behavior

Implemented in `VehicleGatewayClient`:

- `timestamp_skew`: refresh clock offset from `server_time` or the health `Date` header, then retry once with a new nonce.
- `replay_detected`: retry once with a fresh nonce.
- Network timeouts: retry with the same `idempotency_key` and a new nonce.

## Reference implementation

`tools/mock-gateway/server.py` is a local, in-memory gateway for development. It verifies real P-256 `SHA256withECDSA` signatures and exposes loopback admin helpers for pairing, sleep, and revocation. It is not a production Fleet proxy and stores no Tesla credentials.
