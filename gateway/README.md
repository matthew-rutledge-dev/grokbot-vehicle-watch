# VehicleWatch gateway

The VehicleWatch gateway is the self-hosted server between the Wear OS watch app in this repository and a Tesla. The watch sends signed requests to the gateway over HTTPS. The gateway verifies the watch identity, accepts only the commands defined by the [API contract](../docs/API_CONTRACT.md), and forwards them to the configured vehicle backend. Vehicle credentials stay on the server; the watch never receives a Tesla or Home Assistant token.

```text
Wear OS app -- signed HTTPS --> HTTPS reverse proxy / tunnel -- loopback --> gateway
                                                                            |-- Tesla Fleet API + vehicle-command proxy
                                                                            |-- Home Assistant (optional)
                                                                            `-- simulated vehicle (mock)
```

Configure the watch app's gateway URL as described in [`../config/gateway.example.properties`](../config/gateway.example.properties) and [sideloading](../docs/SIDELOAD.md). For API development without Docker or a car, use the [mock gateway](../tools/mock-gateway/server.py).

## Files

- `gateway.py`: HTTP API, enrollment, request authentication, SQLite state, audit log, and the Home Assistant and mock backends.
- `fleet_backend.py`: Tesla Fleet API backend.
- `watch-ctl.sh` / `watch_ctl.py`: local operator commands for pairing and revoking watches.
- `Dockerfile`, `docker-compose.example.yml`, `.env.example`: container build and configuration.
- `tests/`: isolated unit tests and optional manual contract checks.

## Running with Docker Compose

Run these commands from the `gateway/` directory. Docker Compose creates missing bind-mount paths as directories, so create the data and secret files first.

```bash
cp docker-compose.example.yml docker-compose.yml
cp .env.example .env
mkdir -p data secrets
sudo chown 10001:10001 data
sudo chmod 700 data secrets
```

### Quick start with the mock backend

To try the gateway without connecting to a vehicle, edit `.env` and set `VWG_BACKEND=mock`. In `docker-compose.yml`, remove the two Fleet secret mounts, which the mock backend does not need. Then:

```bash
docker compose up -d --build
curl http://127.0.0.1:18443/v1/health
./watch-ctl.sh pair
```

### Fleet backend

1. Run Tesla's `tesla-http-proxy` from [teslamotors/vehicle-command](https://github.com/teslamotors/vehicle-command), and pair its virtual key with the vehicle. The proxy signs vehicle commands.
2. Put the proxy's CA certificate, in PEM format, at `secrets/tesla-proxy-ca.crt`. Keep the corresponding private key with the proxy.
3. Create `secrets/fleet_seed.json`:

   ```json
   {
     "refresh_token": "<replace with refresh token>",
     "client_id": "<replace with Tesla application client id>",
     "region": "na"
   }
   ```

   `refresh_token` is required, as is `client_id` (which may instead be set with `VWG_FLEET_CLIENT_ID`). Optional fields are `base_url`, `region` (`eu` selects the European endpoint; otherwise North America is the default), `audience`, and `updated_at`. Use a refresh token dedicated to this gateway because the gateway rotates it.
4. Make the files readable by the container user:

   ```bash
   sudo chown 10001:10001 secrets/fleet_seed.json secrets/tesla-proxy-ca.crt
   sudo chmod 400 secrets/fleet_seed.json secrets/tesla-proxy-ca.crt
   ```

5. Edit `.env`. Set `VWG_BACKEND=fleet`, `VWG_FLEET_PROXY_URL`, and the proxy CA values:

   ```bash
   openssl x509 -in secrets/tesla-proxy-ca.crt -outform DER | sha256sum
   openssl x509 -in secrets/tesla-proxy-ca.crt -noout -subject
   ```

   The proxy certificate must be valid for the hostname used in `VWG_FLEET_PROXY_URL`. That hostname must be reachable from inside the container; `127.0.0.1` refers to the gateway container itself. Set `VWG_FLEET_VIN` or `VWG_FLEET_VIN_SUFFIX` if the account has more than one vehicle.
6. Start the gateway and pair the watch:

   ```bash
   docker compose up -d --build
   ./watch-ctl.sh pair
   ```

Expose the loopback address `http://127.0.0.1:18443` through an HTTPS reverse proxy or tunnel, for example at `https://watch-gateway.example.com`.

### Running directly

Requires Linux with Python 3.12 or compatible, since file locking uses `fcntl`. The Python process reads OS environment variables and does not load `.env` itself.

```bash
python3 -m venv .venv
. .venv/bin/activate
pip install -r requirements.txt
mkdir -p data
VWG_BACKEND=mock VWG_DATA_DIR="$PWD/data" VWG_HOST=127.0.0.1 python3 gateway.py
```

In another terminal, run `VWG_DATA_DIR="$PWD/data" python3 watch_ctl.py pair`.

## Pairing and revoking watches

```bash
./watch-ctl.sh pair                 # single-use pairing code, valid for 5 minutes
./watch-ctl.sh list                 # enrolled devices
./watch-ctl.sh revoke <device_id>   # revoke a watch immediately
```

## Backends

Select a backend with `VWG_BACKEND`. An unknown value stops startup. Set `VWG_COMMANDS_ENABLED=0` to reject all vehicle commands while still allowing status reads.

| Backend | Behavior |
|---|---|
| `fleet` (default) | Reads status from the Tesla Fleet API and sends commands through the signed Tesla vehicle-command proxy. |
| `homeassistant` | Optional Home Assistant backend, implemented as `HomeAssistantBackend` in `gateway.py`. |
| `mock` | Simulated vehicle stored in the gateway database, for development and tests. |

**Fleet.** Status requests never wake the car. The gateway checks the vehicle list and requests `vehicle_data` only if the car is online. Status is cached for 30 seconds by default. A command to a sleeping car sends `wake_up` unless the request sets `allow_wake` to false. The gateway stores rotated refresh tokens persistently before using the new access token. Replacing the seed refresh token causes the gateway to adopt the new seed. If the cached state says climate is off, turning on steering wheel heat or setting driver seat heat above level 0 returns `409 vehicle_refused` with reason `climate_off`. The gateway does not start climate automatically. Turning either heater off is still allowed.

**Home Assistant.** Set `VWG_BACKEND=homeassistant` in `.env`, put a Home Assistant long-lived access token in `secrets/ha_token` (readable by UID 10001), and enable the Home Assistant token mount in `docker-compose.yml`. Remove the Fleet mounts if they are unused. Set `HA_BASE_URL` and `HA_ENTITY_PREFIX`; for example, the prefix `my_vehicle` maps to entities such as `lock.my_vehicle_lock` and `sensor.my_vehicle_battery_level`. Status reads only Home Assistant's cached entities. Commands call Home Assistant services. Pet Mode and Bioweapon Defense Mode are unavailable on this backend.

## Security model

- **Pairing.** An operator issues a single-use pairing code that expires after five minutes. Only the code's SHA-256 hash is stored. Enrollment is rate-limited, and five failed attempts block the code. The watch registers an ECDSA P-256 public key generated in Android Keystore.
- **Signed requests.** Status and command requests require `X-Watch-Device`, `X-Watch-Timestamp`, `X-Watch-Nonce`, and `X-Watch-Signature`. The signature covers the HTTP method, path and query, body hash, timestamp, and nonce. Timestamps must be within 60 seconds, and nonces are stored to reject replays. Only `/v1/health` and the enrollment endpoint are available without a device signature.
- **Command limits.** Only allowlisted actions are accepted. Commands use idempotency keys to prevent duplicate execution, and enrollment, status, and commands are rate-limited. Request bodies are limited to 64 KiB.
- **Administration.** Pairing, listing, and revocation are available only through the local Unix socket at `/data/ctl.sock`. There are no HTTP administration endpoints.
- **Upstream TLS.** The Fleet proxy connection requires the configured CA certificate, a matching SHA-256 fingerprint, a matching certificate subject, and normal TLS hostname verification. The example fingerprint and subject are placeholders and reject connections until configured.
- **Network exposure.** Compose publishes the gateway only on the host's loopback interface. The gateway trusts `CF-Connecting-IP` for the enrollment rate limit, so keep it behind a proxy that sets or strips this header and do not publish the port directly.
- **Container and storage.** The container runs as UID/GID 10001 with a read-only filesystem, no Linux capabilities, and `no-new-privileges`. Refresh tokens, device records, cached vehicle state, and the audit log live in `data/`. Treat that directory and `secrets/` as sensitive. Audit entries are appended to `data/audit.jsonl`.

## Tests

```bash
pip install -r requirements-dev.txt
python3 -m pytest -q
```

The default test run is isolated and uses simulated Home Assistant, Tesla, and proxy services. CI runs the same tests.

The following checks are manual and are not collected by default or run in CI:

- `bash tests/run-live-contract-tests.sh` runs contract checks against a gateway on local port 18443 and skips command execution.
- `tests/live_status_check.py` runs inside the container, enrolls a temporary device, reads status, and revokes that device.

Do not run command-execution contract tests against a gateway connected to a real vehicle.
