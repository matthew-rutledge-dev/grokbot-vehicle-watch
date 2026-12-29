# VehicleWatch — Wear OS Architecture (v1, Option B LTE)

Status: scaffold aligned to the **v1 Thin HTTPS Auth Gateway API/Auth Contract**. The gateway is specified here as a client contract; deployment is out of scope for this repository.

Public-repo rule: placeholders only. No real VINs, tokens, hostnames, LAN IPs, pairing codes, or personal identifiers in code, docs, tests, screenshots, or commit history.

App display name: **VehicleWatch**  
Android package / namespace: **`dev.vehiclewatch.wear`**  
Target hardware: newest Google Pixel Watch with LTE (`minSdk` 30, `compileSdk` 37.2, `targetSdk` 37)

---

## 0. Locked scope

- **Option B LTE**: the watch talks directly over LTE/Wi-Fi to a thin HTTPS auth gateway in front of a Fleet HTTP proxy. No phone relay.
- **Zero Tesla secrets** on the watch or in the APK. Fleet OAuth tokens and virtual-key signing stay on the gateway host.
- **One-time pairing code** enrollment; **non-exportable ECDSA P-256** key in Android Keystore, bound to Wear OS wrist-lock; every signed request covers `method + path + body + timestamp + nonce`; instant server-side revocation of a lost watch.
- **v1 commands**: cached status (never wakes on glance), preheat/climate, defrost, trunk, lock/unlock.
- **Proximity UI**: passive vehicle BLE advertisement detection (~15–30 ft, GPS fallback). Near car → **Lock/Unlock + Trunk**. Away → **Cached Status + Preheat/Climate + Defrost**. Fine location is requested on API 31+ as well so GPS fallback can meet the 25 m accuracy gate.
- **Safety**: wrist-lock enforcement, hold-to-confirm / two-tap on high-risk actions, optional tap-to-speak voice commands and spoken audio confirmations. **No voiceprint auth** (Wear OS has no secure voice biometrics).

---

## 1. Gateway contract (normative for the watch client)

Base URL placeholder: `https://watch-gateway.example.com` (user-configurable at pairing/settings).

### 1.1 Enrollment (unsigned)

`POST /v1/enroll`

```json
{
  "pairing_code": "ABCD-EFGH",
  "device_label": "My Watch",
  "public_key_spki_b64": "<base64 SubjectPublicKeyInfo DER>",
  "key_attestation_chain_b64": ["<optional>"]
}
```

- Pairing code: single-use, 5-minute TTL, invalidated after 5 failed attempts (server side). Enroll is rate-limited to 5 / 15 min per IP.
- `201 Created`:

```json
{ "ok": true, "device_id": "dev_a1b2c3d4e5f60718", "vehicle_alias": "default", "server_time": "2026-12-26T17:50:00Z" }
```

- `key_attestation_chain_b64` is optional in v1. The client sends it when the Keystore provides an attestation chain (see §3.2).
- `device_label`: default to the watch model name (`Build.MODEL`), editable by the user. Never default to anything personal.

### 1.2 Signed requests — headers (all `/v1/*` except `/v1/health` and `/v1/enroll`)

| Header | Value |
|---|---|
| `X-Watch-Device` | `<device_id>` from enrollment |
| `X-Watch-Timestamp` | `<unix_epoch_seconds>` (server allows ±60 s skew) |
| `X-Watch-Nonce` | UUIDv4, or ≥16 random bytes as hex/base64url (server keeps a 120 s replay cache per device) |
| `X-Watch-Signature` | base64url, **no padding**, of the **ASN.1 DER** `SHA256withECDSA` signature |

### 1.3 Canonical string (UTF-8, `\n`-delimited, **no trailing newline**)

```text
<METHOD_UPPER>
<PATH_AND_QUERY>
<SHA256_HEX_LOWER_OF_RAW_BODY>
<X-Watch-Timestamp>
<X-Watch-Nonce>
```

Empty-body SHA-256 = `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`.

### 1.4 Endpoints

- `GET /v1/health` (unauthenticated) → `{"ok": true}`. Used for connectivity checks and clock-offset estimation (§3.5).
- `GET /v1/status` (signed, **cached only, never wakes**) →

```json
{
  "ok": true, "asleep": false, "updated_at": "2026-12-26T17:48:12Z", "stale_seconds": 108,
  "battery_pct": 78, "range_mi": 238, "charging_state": "Disconnected", "locked": true,
  "climate_on": false, "inside_temp_c": 14.2, "outside_temp_c": 6.0, "defrost_on": false,
  "sentry_on": true, "trunk_open": false, "frunk_open": false
}
```

  Rate limit: 30/min per device.

- `POST /v1/commands/{action}` (signed). Allowlist: `climate_on`, `climate_off`, `defrost_on`, `defrost_off`, `lock`, `unlock`, `trunk_toggle` (rear trunk only), `garage_homelink`, `frunk_open` (open only), `flash_lights`, `honk_horn`, `charge_port_open`, `charge_port_close`, `charge_start`, `charge_stop`, `sentry_on`, `sentry_off`, `windows_vent`, `windows_close`, `seat_heat_driver`, `steering_wheel_heat_on`, `steering_wheel_heat_off`. Anything else → `403 command_not_allowed`.

  Body: `{"allow_wake": true, "idempotency_key": "<uuid>"}`, plus optional `"temp_c": 20.5` on `climate_on` (server clamps to 15.0–28.0, default 20.5).

  `200 OK`: `{"ok": true, "action": "climate_on", "request_id": "req_...", "woke_car": false, "executed_at": "2026-12-26T17:50:05Z"}`

  Rate limit: 10/min per device, 1 per 5 s per action.

- Error shape: `{"ok": false, "error": "<code>", "message": "<safe text>", "request_id": "..."}`

  Codes: `invalid_signature`, `timestamp_skew`, `replay_detected`, `device_revoked`, `command_not_allowed`, `rate_limited`, `vehicle_asleep`, `upstream_error`.

### 1.5 Contract points to confirm before freezing v1

1. **`PATH_AND_QUERY`**: confirm it is the exact request-target as sent (leading `/`, raw percent-encoding, query included if present). v1 endpoints have no query strings; the client will sign the literal encoded path.
2. **`public_key_spki_b64` encoding**: confirm standard base64 (with padding) vs base64url. Plan assumes standard base64 of SPKI DER.
3. **`key_attestation_chain_b64`**: confirm array of standard-base64 DER certs, leaf first.
4. **HTTP status per error code** (e.g. 401 for `invalid_signature`/`timestamp_skew`/`replay_detected`/`device_revoked`, 403 `command_not_allowed`, 429 `rate_limited`, 409/423 `vehicle_asleep`, 502 `upstream_error`). Client keys off the `error` code, not the HTTP status, so this is informational.
5. **Idempotency semantics**: confirm a retry with the same `idempotency_key` returns the original result instead of re-executing (needed for safe retries after timeouts).
6. **`allow_wake` default** when omitted, and whether `allow_wake: false` on an asleep car returns `vehicle_asleep`.
7. **Clock sync**: `GET /v1/health` has no `server_time`. The client can use the HTTP `Date` response header (1 s resolution). Ask whether adding `server_time` to `/v1/health` is acceptable.
8. **GPS fallback data**: `GET /v1/status` has no vehicle location. See §4.4 for the proposed fallback that needs no new field.
9. **Revocation UX**: confirm revoked devices get `401 device_revoked` on any signed call (client then wipes local enrollment state and returns to pairing).

---

## 2. Project layout, Gradle, and placeholder config

```text
VehicleWatch/
├── settings.gradle.kts
├── build.gradle.kts
├── gradle/libs.versions.toml
├── gradle.properties
├── local.properties.example
├── config/
│   └── gateway.example.properties    # gatewayBaseUrl=https://watch-gateway.example.com
├── app/                              # Wear OS application, navigation, manifest
├── core/
│   ├── model/                        # DTOs: StatusResponse, CommandResponse, ErrorResponse, ProximityState
│   ├── crypto/                       # Keystore key mgmt, canonical string, signer, base64url
│   ├── network/                      # OkHttp client, signing interceptor, gateway API, error mapping, clock offset
│   ├── proximity/                    # BLE scanner, near/away state machine, GPS fallback
│   └── data/                         # enrollment store (device_id, base URL), cached status store (DataStore)
├── feature/
│   ├── enrollment/                   # pairing UI (base URL + pairing code entry), key generation
│   ├── dashboard/                    # context-aware home, status, command buttons, guards
│   ├── voice/                        # tap-to-speak recognizer intent, command parser, TTS confirmations
│   └── settings/                     # base URL, voice on/off, units, proximity calibration, unpair
├── docs/
│   └── ARCHITECTURE.md
├── LICENSE
└── README.md
```

Conventions:

- **Package / namespace**: `dev.vehiclewatch.wear`. Module namespaces: `dev.vehiclewatch.wear.core.crypto`, `dev.vehiclewatch.wear.feature.dashboard`, and so on.
- **applicationId**: `dev.vehiclewatch.wear`.
- **SDK**: `minSdk 30` (Wear OS 3+), `compileSdk` 37.2, `targetSdk` 37. Watch form factor declared via `<uses-feature android:name="android.hardware.type.watch" />`.
- **UI**: Jetpack Compose for Wear OS (Material 3 for Wear: `androidx.wear.compose:compose-material3`, `compose-foundation`).
- **Network**: OkHttp + kotlinx.serialization (explicit JSON, ignores unknown fields for forward compatibility).
- **Storage**: Preferences DataStore for `device_id`, base URL, cached status, settings. **No private key material is ever stored by the app**; it lives only in Android Keystore.
- **Config placeholders**:
  - `config/gateway.example.properties`: `gatewayBaseUrl=https://watch-gateway.example.com`
  - `config/gateway.properties` (gitignored) may override for local debug builds.
  - Build reads it into `BuildConfig.DEFAULT_GATEWAY_BASE_URL`; runtime value comes from user entry at pairing and is stored in DataStore.
- **.gitignore**: `local.properties`, `config/gateway.properties`, `*.jks`, `*.keystore`, `keystore.properties`, `google-services.json`, `build/`, `.gradle/`, `.idea/`, `.env*`.
- **Signing of release builds**: debug builds only in the v1 scaffold; no keystores committed.
- **CI** (`.github/workflows/ci.yml`): `./gradlew lintDebug testDebugUnitTest assembleDebug`; plus a placeholder scan.
- **Tests**: JVM unit tests for contract models and the canonical string; Compose UI tests later.

PR sequence:

1. `feat/scaffold`: Gradle project, modules, CI, placeholder config, README/docs skeleton.
2. `feat/crypto-network`: Keystore key, canonical signing, gateway client, watch-local storage.
3. `feat/dashboard-guards`: context-aware UI, hold-to-confirm / two-tap.
4. `feat/proximity`: BLE detection + fallback.
5. `feat/voice`: tap-to-speak + TTS.

---

## 3. Keystore EC key, wrist-lock binding, and request signing

### 3.1 Key generation

```kotlin
val alias = "vehicle_watch_signing_key_v1"
fun generate(strongBox: Boolean, challenge: ByteArray?): KeyPair {
    val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
        .setDigests(KeyProperties.DIGEST_SHA256)
        .setUnlockedDeviceRequired(true)
        .apply {
            if (strongBox) setIsStrongBoxBacked(true)
            if (challenge != null) setAttestationChallenge(challenge)
        }
        .build()
    return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        .apply { initialize(spec) }
        .generateKeyPair()
}
val kp = try { generate(true, challenge) } catch (e: StrongBoxUnavailableException) { generate(false, challenge) }
```

- Public key export: `keyPair.public.encoded` is SPKI DER → standard base64 → `public_key_spki_b64`.
- Private key is non-exportable by construction (`AndroidKeyStore`).

### 3.2 Attestation (optional)

If an attestation challenge is available, generate with `setAttestationChallenge` and send `KeyStore.getCertificateChain(alias)` as base64 DER certs. Without a server-issued challenge, attestation adds little, so v1 may omit it.

### 3.3 Wrist-lock binding and Wear OS caveats

- **Precondition**: refuse to enroll unless `KeyguardManager.isDeviceSecure` is true (a PIN/pattern/password is set). Show a setup screen telling the user to set a watch lock. Without a lock, wrist-lock cannot protect the key.
- **`setUnlockedDeviceRequired(true)`** (API 28+) is the primary binding: the key cannot be used while the watch is locked. On Wear OS the watch locks when removed from the wrist (wrist detection) and when the lock timeout expires, so this ties signing to "on wrist and unlocked".
- **`setUserAuthenticationRequired(true)`** is not the default choice: with per-use auth it would prompt for the PIN on every request, and Wear OS has no fingerprint/face biometric to satisfy it silently. If stronger per-action auth is wanted later for `unlock`, use `BiometricPrompt` with `DEVICE_CREDENTIAL` at the UI layer instead.
- Before any signed call, also check `KeyguardManager.isDeviceLocked`; if locked, block and show "Unlock watch". Handle `UserNotAuthenticatedException` / `KeyPermanentlyInvalidatedException` from `Signature.initSign`.
- **Key invalidation**: keys can be invalidated if the user removes the secure lock. Detect it, delete the alias, and require re-pairing.
- Caveat: wrist detection and lock timeouts vary by OEM and user settings. Verify on the target Pixel Watch hardware.

### 3.4 Canonical request signing

```kotlin
fun canonical(method: String, pathAndQuery: String, body: ByteArray, ts: Long, nonce: String): ByteArray {
    val bodyHash = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
    return listOf(method.uppercase(), pathAndQuery, bodyHash, ts.toString(), nonce).joinToString("\n").toByteArray(Charsets.UTF_8)
}

fun sign(privateKey: PrivateKey, data: ByteArray): String {
    val der = Signature.getInstance("SHA256withECDSA").run { initSign(privateKey); update(data); sign() }
    return Base64.encodeToString(der, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
}
```

Rules:

- Sign **exactly the bytes sent**: serialize the JSON body once, hash those bytes, send those bytes. GET requests use the empty-body hash.
- `PATH_AND_QUERY` = encoded path from the request URL (e.g. `/v1/status`, `/v1/commands/climate_on`), including `?query` if ever present. No scheme/host.
- Timestamp: `clock.epochSeconds() + clockOffsetSeconds` (§3.5).
- Nonce: 16 random bytes from `SecureRandom`, base64url no padding (or UUIDv4). Fresh nonce on **every** attempt, including retries.
- Retries after network timeout reuse the same `idempotency_key` (new nonce + timestamp + signature).
- Never log signatures, nonces together with bodies, pairing codes, or `device_id` in release builds.

Test vectors to include (placeholder values):

- Empty body hash equals `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`.
- Canonical string for `GET /v1/status` has exactly 4 `\n` and no trailing newline.
- A fixed P-256 test key verifies the produced DER signature; base64url output has no `=`.

### 3.5 Clock offset

- Keep `clockOffsetSeconds = serverEpoch - localEpoch`, estimated from the `Date` header of `GET /v1/health` (and `server_time` from enrollment).
- On `timestamp_skew`: refresh offset from `/v1/health`, then retry once with a new nonce.

### 3.6 Error handling map

| Code | Client behavior |
|---|---|
| `invalid_signature` | Show generic auth error; offer diagnostics (clock, re-pair). |
| `timestamp_skew` | Resync clock offset, retry once. |
| `replay_detected` | Retry once with a fresh nonce (should not happen otherwise). |
| `device_revoked` | Wipe enrollment (`device_id`, cached status), delete key alias, return to pairing screen. |
| `command_not_allowed` | Bug guard: should never be sent by v1 UI. |
| `rate_limited` | Show "Too many requests, wait a moment"; honor `Retry-After` if present. |
| `vehicle_asleep` | Offer retry with `allow_wake: true` (after the same confirmation guard). |
| `upstream_error` | Show "Car/gateway error, try again". |

---

## 4. Passive vehicle BLE proximity (near/away)

### 4.1 What the car advertises (public, unofficial references)

- Tesla vehicles expose BLE service UUID `00000211-b2d1-43f0-9b88-960cebf8b91e` (vehicle key communication).
- Advertised local name is commonly `S` + first 16 hex chars of SHA-1(VIN) + `C` (other suffixes like beacon positions have been reported), or `Tesla ` + last 6 VIN characters on newer firmware.
- The app **never connects, pairs, or writes** to the car over BLE. It only observes advertisements. No Tesla keys involved.
- Because the name derives from the VIN, the app must **not** ship or log a real name. Matching strategy:
  1. Primary filter: service UUID `00000211-b2d1-43f0-9b88-960cebf8b91e`.
  2. Optional user-entered "my car" name hint (stored only on device) to ignore other vehicles nearby.
  3. Optional "learn my car" step: while standing next to the car, record the strongest matching advertisement's address/name locally.

### 4.2 Scan settings (battery-friendly)

- Permissions: `BLUETOOTH_SCAN` (with `neverForLocation` if location is not derived from the scan) on API 31+; `ACCESS_FINE_LOCATION` on API 30. `BLUETOOTH_CONNECT` is not needed (no connections).
- `ScanSettings`: `SCAN_MODE_LOW_POWER` normally; `SCAN_MODE_LOW_LATENCY` only for a short burst (e.g. 5–8 s) when the app is opened, so the home screen can decide near/away quickly.
- `ScanFilter` on the service UUID to enable hardware filtering where supported.
- Scan only while the app is in the foreground or for a brief window on launch. No continuous background scanning in v1.
- If Bluetooth is off or permission denied → fall back (§4.4).

### 4.3 Near/away state machine (RSSI hysteresis + debounce)

```text
States: UNKNOWN, NEAR, AWAY
Inputs: RSSI samples of matching advertisements, timestamps

NEAR threshold  (enter): median RSSI over last 3 samples >= NEAR_RSSI   (default about -75 dBm, calibrate)
AWAY threshold  (exit) : median RSSI over last 5 samples <= AWAY_RSSI   (default about -85 dBm)  OR no matching advertisement for LOST_TIMEOUT (default 20 s)
Debounce: require the enter/exit condition to hold for >= 3 s before switching
Hysteresis: NEAR_RSSI > AWAY_RSSI so the state does not flap at the boundary
```

- RSSI at ~15–30 ft varies with watch model, body blocking, and car orientation, so thresholds are defaults plus a calibration screen ("I'm next to my car" / "I'm away").
- `UNKNOWN` (no scan result yet, BT off) → use fallback; if fallback is also unknown, default to the **Away** layout (safer: no big Unlock button by default).

### 4.4 GPS / geofence fallback

- `GET /v1/status` does not include vehicle location, so v1 fallback options are:
  1. **Last BLE-confirmed location**: when BLE says NEAR, save the watch's coarse location locally as "car last seen". Later, if BLE is unavailable, compare current location to that point (near if within ~30–50 m, accounting for GPS accuracy).
  2. **User-set home/parking pin** in settings (stored locally only).
- Location permission: `ACCESS_COARSE_LOCATION` is enough; request only if the user enables fallback. Use last known location to save battery; no continuous GPS.
- If nothing is known → Away layout.

---

## 5. Context-aware UI, safety guards, voice

### 5.1 Screens (Compose for Wear OS, round-screen safe, rotary/crown scroll)

- **Pairing** (first run): enter gateway base URL (prefilled with placeholder), enter pairing code, device label; checks watch lock is set; generates key; calls `POST /v1/enroll`.
- **Home — Near**: big **Lock** / **Unlock** and **Trunk** buttons; small status strip (locked state, battery).
- **Home — Away**: **Cached Status** card (battery %, range, inside/outside temp, charging, asleep/stale age) + **Preheat/Climate** + **Defrost**.
- Manual override chip to switch layouts.
- **Settings**: base URL, voice on/off and spoken confirmations on/off, proximity calibration, units (°F/°C display; API uses `temp_c`), unpair (delete key + local state).
- Status refresh: on open and manual refresh only; never triggers a wake (server guarantees cached-only). Respect 30/min limit. Show "updated N min ago" from `stale_seconds`.

### 5.2 Guards

| Action | Guard |
|---|---|
| `lock` | single tap (low risk) |
| `unlock` | **hold-to-confirm** (~1.5 s, progress ring + haptic) |
| `trunk_toggle` | **two-tap** (tap, then "Confirm trunk" within 3 s) — opening a trunk remotely is high risk |
| `climate_on/off`, `defrost_on/off` | single tap |
| Voice-initiated `unlock` / `trunk_toggle` | same on-screen guard after recognition; voice never bypasses confirmation |

- All actions require the watch to be unlocked (§3.3).
- Disable buttons while a command is in flight; one `idempotency_key` per user intent.
- Haptic feedback on confirm/success/failure.

### 5.3 Voice (optional, tap-to-speak)

- Tap mic → `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` (system speech UI). No always-listening, no voiceprint.
- Local intent parser (keyword/regex, offline) → allowlisted actions only:
  - "lock" → `lock`; "unlock" → `unlock` (guarded)
  - "open trunk" / "trunk" → `trunk_toggle` (guarded)
  - "preheat", "warm up", "climate on", "cool down" → `climate_on`; "climate off", "turn off climate" → `climate_off`
  - "defrost", "defrost on" → `defrost_on`; "defrost off" → `defrost_off`
  - "status", "battery", "range" → `GET /v1/status`
  - "preheat to 70" → `climate_on` with `temp_c` converted from °F if needed, clamped 15–28 °C client-side too.
- Unrecognized → "Sorry, I didn't catch that" + show buttons. Never map to non-allowlisted actions (frunk, horn, etc.).
- **TTS confirmations** (`TextToSpeech`): "Car locked", "Climate on", "Trunk command sent", or the safe error message. Toggle in settings; haptic fallback if no speaker/audio.

---

## 6. Security checklist

- No Tesla secrets in app, repo, logs, or crash reports.
- Private key only in Android Keystore; non-exportable; StrongBox when available.
- HTTPS only; no cleartext (`usesCleartextTraffic=false`). Certificate pinning is not recommended by default because edge certificates rotate.
- Enrollment state wiped on `device_revoked`.
- Placeholder-only public repo; CI scan for VIN-like tokens, private IPs, and non-example hostnames.
- No live vehicle commands during development without explicit owner approval.

---

## 7. Open questions

1. Confirm Pixel Watch LTE Wear OS version on the development device for StrongBox and wrist-lock behavior testing.
2. Contract clarifications in §1.5.
3. Gateway deployment timeline. Until then, use a local mock gateway that implements the contract.
