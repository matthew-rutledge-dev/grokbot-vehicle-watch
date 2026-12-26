# VehicleWatch

Standalone Wear OS watch app for secure vehicle control through a self-hosted Fleet HTTPS gateway.

VehicleWatch is built for the newest Google Pixel Watch with LTE. The watch talks directly to the gateway over LTE or Wi-Fi. Tesla Fleet tokens and virtual-key signing stay on the gateway. The watch stores only a non-exportable Android Keystore key and enrollment metadata.

Default gateway placeholder: `https://watch-gateway.example.com`

## Architecture (Option B LTE)

- **Zero Tesla secrets** on the watch or in the APK.
- **One-time pairing code** enrollment.
- **ECDSA P-256** request signing bound to Wear OS wrist-lock.
- **v1 commands:** cached status (never wakes the car on glance), climate, defrost, lock/unlock, rear trunk.
- **Proximity UI:** passive BLE advertisements when near the car; cached status and climate when away.

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the full Option B design and the v1 gateway contract.

## Requirements

- JDK 17 or newer
- Android SDK with platform 37.2 and build-tools 37.0.0
- Wear OS emulator or a Pixel Watch with LTE for on-device runs

## Quick start

1. Copy the SDK path example and point it at your Android SDK:

   ```bash
   cp local.properties.example local.properties
   # edit sdk.dir=...
   ```

2. Optional local gateway override (gitignored):

   ```bash
   cp config/gateway.example.properties config/gateway.properties
   # keep a placeholder or your own HTTPS gateway URL for local debug builds
   ```

   Committed defaults live in `config/gateway.example.properties`:

   ```properties
   gatewayBaseUrl=https://watch-gateway.example.com
   ```

   The debug/release build writes that value to `BuildConfig.DEFAULT_GATEWAY_BASE_URL`. After pairing, the runtime URL comes from user entry and on-device storage.

3. Build and test:

   ```bash
   ./gradlew testDebugUnitTest :core:model:test lintDebug assembleDebug
   ```

   Debug APK: `app/build/outputs/apk/debug/app-debug.apk`

## Placeholder configuration

This public repository contains placeholders only. Do not commit:

- real VINs, pairing codes, tokens, or device IDs
- LAN IPs, private hostnames, or personal identifiers
- `local.properties`, `config/gateway.properties`, keystores, or `.env` files

See `local.properties.example` and `config/gateway.example.properties`.

## Module map

| Module | Package | Role |
|---|---|---|
| `app` | `dev.vehiclewatch.wear` | Wear OS launcher, `VehicleWatch` entry screen, manifest, `BuildConfig` |
| `core:model` | `dev.vehiclewatch.wear.core.model` | v1 gateway DTOs, command allowlist, error codes, proximity state |
| `core:crypto` | `dev.vehiclewatch.wear.core.crypto` | Canonical request helpers and Keystore/signing interfaces |
| `core:network` | `dev.vehiclewatch.wear.core.network` | Gateway API interface and client config |
| `core:proximity` | `dev.vehiclewatch.wear.core.proximity` | BLE/GPS proximity monitor interface |
| `core:data` | `dev.vehiclewatch.wear.core.data` | Enrollment and cached-status stores |
| `feature:enrollment` | `dev.vehiclewatch.wear.feature.enrollment` | Pairing UI scaffold |
| `feature:dashboard` | `dev.vehiclewatch.wear.feature.dashboard` | Home, status, and command UI scaffold |
| `feature:voice` | `dev.vehiclewatch.wear.feature.voice` | Tap-to-speak scaffold |
| `feature:settings` | `dev.vehiclewatch.wear.feature.settings` | Settings scaffold |

Application ID and namespace: `dev.vehiclewatch.wear`. `minSdk` 30. `compileSdk` 37.2. `targetSdk` 37.

## PR roadmap

1. `feat/scaffold` — Gradle modules, CI, placeholder config, docs (this PR)
2. `feat/crypto-signing` — Keystore key, canonical signing, test vectors
3. `feat/network-enrollment` — gateway client, enrollment flow, error mapping
4. `feat/dashboard-guards` — context-aware UI, hold-to-confirm / two-tap
5. `feat/proximity` — BLE detection and GPS fallback
6. `feat/voice` — tap-to-speak and spoken confirmations

## License

Apache License 2.0. See [LICENSE](LICENSE).
