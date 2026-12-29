# Sideload VehicleWatch onto a Pixel Watch

This guide builds the Wear OS APK, installs it on a Google Pixel Watch over wireless debugging, and points the watch at either the local mock gateway or a self-hosted gateway.

Placeholders only. Do not commit real VINs, tokens, pairing codes, LAN addresses, private hostnames, keystores, or personal identifiers. Gateway example: `https://watch-gateway.example.com`.

The current tree is a scaffold: enrollment and dashboard screens are not fully wired yet. Sideloading still lets you install the APK, confirm the launcher activity, and prepare the watch for later pairing builds.

## Prerequisites

- JDK 17 or newer
- Android SDK with platform 37.2, build-tools 37.0.0, and `platform-tools` (`adb`)
- A Google Pixel Watch with Wear OS, Developer Options enabled
- USB or the same Wi-Fi network for wireless debugging
- Optional: Python 3.11+ for `tools/mock-gateway`

Copy the SDK path example (gitignored after copy):

```bash
cp local.properties.example local.properties
# set sdk.dir to your Android SDK
```

Optional local gateway override (gitignored):

```bash
cp config/gateway.example.properties config/gateway.properties
```

Keep committed defaults at `gatewayBaseUrl=https://watch-gateway.example.com`.

## Build a debug APK

From the repository root:

```bash
./gradlew :app:assembleDebug
```

Output:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Install that debug APK for day-to-day watch testing.

## App signing and updates

CI artifacts and maintainer builds are signed with one stable project key. Install each new build over the previous one with `adb install -r` to preserve enrollment and the watch's Android Keystore key.

The keystore and its passwords stay outside this repository. For a local build, export these environment variables (Gradle properties with the same names also work; environment variables take precedence):

```bash
export VW_KEYSTORE_PATH=/path/to/vehiclewatch.jks
export VW_KEYSTORE_PASSWORD='<keystore-password>'
export VW_KEY_ALIAS=vehiclewatch
export VW_KEY_PASSWORD='<key-password>'
./gradlew :app:assembleDebug
```

GitHub Actions reads the base64-encoded keystore from the `VW_KEYSTORE_B64` repository secret and the other values from `VW_KEYSTORE_PASSWORD`, `VW_KEY_ALIAS`, and `VW_KEY_PASSWORD`. If no project key is configured, as with forks, Gradle warns and uses the default debug keystore so contributors can still build.

Switching between differently signed builds fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` and requires uninstalling the existing app first. Uninstalling wipes the app's Android Keystore key and enrollment, so you must pair the watch again with a new pairing code. Both debug and release builds use the project key when it is configured.

## Release signing setup

With the project signing configuration above, both debug and release APKs are signed by the same key:

```bash
./gradlew :app:assembleRelease
"$ANDROID_HOME/build-tools/37.0.0/apksigner" verify --print-certs app/build/outputs/apk/release/app-release.apk
```

If you need to distribute your own fork, create a separate keystore and supply it through the same variables. Reuse that keystore for all later builds of your fork:

```bash
keytool -genkeypair -v \
  -storetype JKS -keystore "$HOME/vehiclewatch-release.jks" \
  -alias vehiclewatch \
  -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=VehicleWatch Dev"
```

Store the keystore and passwords outside the git tree. `*.jks`, `*.keystore`, `keystore.properties`, and `signing.env` are gitignored.

Do not copy the keystore, passwords, or signed artifacts that contain personal paths into the repository.

## Enable Developer Options on the Pixel Watch

1. On the watch, open **Settings > System > About**.
2. Tap **Build number** seven times until Developer Options unlock.
3. Open **Settings > System > Developer options** (wording can vary slightly by Wear OS version).
4. Turn on **ADB debugging**.
5. Turn on **Wireless debugging**.

Keep the watch awake and on the charger if wireless debugging drops during pairing.

## Pair and connect with `adb`

Wireless debugging shows a pairing address and a pairing code on the watch.

1. On the watch, open **Wireless debugging > Pair new device** (or **Pair device with pairing code**). Note the `host:port` and the pairing code shown on the watch. Treat that code as a secret; do not paste it into committed docs or screenshots.
2. On the development machine:

   ```bash
   adb pair <watch-pairing-host>:<pairing-port>
   ```

   Enter the pairing code when `adb` prompts.

3. Connect using the IP address and port shown on the Wireless debugging screen (the connect port is different from the pairing port):

   ```bash
   adb connect <watch-connect-host>:<connect-port>
   adb devices
   ```

   The watch should appear as `device`. If it shows `offline` or `unauthorized`, toggle Wireless debugging and pair again.

4. If more than one device is attached, pass the watch serial:

   ```bash
   adb -s <watch-serial> get-state
   ```

USB debugging also works when the watch or a Wear OS emulator is visible to `adb devices`.

## Install the APK

Debug:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Signed release:

```bash
adb install -r app-release-signed.apk
```

Launch **VehicleWatch** from the watch app list. The scaffold screen shows the configured gateway placeholder.

Uninstall if you need a clean reinstall:

```bash
adb uninstall dev.vehiclewatch.wear
```

## Test against the local mock gateway

See [tools/mock-gateway/README.md](../tools/mock-gateway/README.md) for setup. Short path:

```bash
cd tools/mock-gateway
python3 -m venv .venv
. .venv/bin/activate
pip install -r requirements.txt
python server.py --host 127.0.0.1 --port 8787
```

The mock prints a pairing code. Confirm health from the development machine:

```bash
curl -sS http://127.0.0.1:8787/v1/health
```

The watch app sets `usesCleartextTraffic=false` and requires HTTPS for non-test traffic. For on-watch calls:

1. Generate a local self-signed certificate (lab use only):

   ```bash
   openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes \
     -keyout /tmp/mock-gateway-key.pem -out /tmp/mock-gateway-cert.pem -days 2 \
     -subj "/CN=localhost"
   ```

2. Restart the mock with TLS:

   ```bash
   python server.py --host 127.0.0.1 --port 8787 \
     --certfile /tmp/mock-gateway-cert.pem --keyfile /tmp/mock-gateway-key.pem
   ```

3. Reverse the port so the watch or emulator can reach the mock on loopback:

   ```bash
   adb reverse tcp:8787 tcp:8787
   ```

4. A later debug build can trust that local certificate and call the mock over HTTPS on loopback port 8787. Until enrollment UI lands, exercise the mock from the development machine with the pytest suite, or with a small script that signs requests the same way as `CanonicalRequestSigner`.

Useful mock admin calls (loopback only) while testing error paths:

```bash
curl -sS -X POST http://127.0.0.1:8787/admin/asleep \
  -H 'Content-Type: application/json' -d '{"asleep":true}'
curl -sS -X POST http://127.0.0.1:8787/admin/revoke \
  -H 'Content-Type: application/json' -d '{"device_id":"dev_example"}'
curl -sS -X POST http://127.0.0.1:8787/admin/pairing-code \
  -H 'Content-Type: application/json' -d '{}'
```

Use HTTPS admin URLs when the mock is running with TLS.

## Enroll against a self-hosted gateway

When a gateway is deployed at the placeholder host:

1. Issue a fresh pairing code on the gateway host. Codes are single-use, expire after 5 minutes, and lock after 5 failed attempts.
2. On the watch pairing screen (when enrollment UI is wired), enter:
   - Gateway base URL: `https://watch-gateway.example.com`
   - Pairing code from the gateway operator
   - Device label: the watch model name, not a personal name
3. The watch generates a non-exportable ECDSA P-256 key in Android Keystore and calls `POST /v1/enroll`.
4. Confirm `GET /v1/health` succeeds and a signed `GET /v1/status` returns cached vehicle fields without waking the car.

The watch never stores Tesla Fleet tokens. Those stay on the gateway. If the gateway returns `device_revoked`, the watch should wipe enrollment and require a new pairing code.

Contract details: [API_CONTRACT.md](API_CONTRACT.md). Architecture notes: [ARCHITECTURE.md](ARCHITECTURE.md).

## Troubleshooting

| Symptom | What to check |
|---|---|
| `adb devices` is empty | Wireless debugging is on; `adb pair` succeeded; connect port matches the watch screen |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | Uninstall `dev.vehiclewatch.wear`, then install again |
| Watch cannot reach the mock | `adb reverse` is active; mock is bound to `127.0.0.1`; TLS is enabled for on-watch HTTPS |
| `timestamp_skew` | Watch clock, or retry after the client refreshes offset from `Date` / `server_time` |
| `invalid_signature` | Canonical path, raw body bytes, unpadded base64url signature, enrolled public key |
| `device_revoked` | Pair again with a new code after the operator issues one |

Keep `adb` pairing codes, wireless-debugging addresses, and gateway operator secrets out of git, issues, and screenshots.
