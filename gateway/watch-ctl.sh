#!/usr/bin/env bash
# Operator helper for vehicle-watch-gateway.
#   watch-ctl.sh pair              issue a fresh single-use 5-minute pairing code
#   watch-ctl.sh list              list enrolled devices and pairing state
#   watch-ctl.sh revoke <device_id> revoke a lost/retired watch immediately
set -euo pipefail
exec docker exec vehicle-watch-gateway python /app/watch_ctl.py "$@"
