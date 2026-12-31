#!/usr/bin/env bash
# Runs the adapted upstream contract suite against the live gateway.
# Command-execution tests are skipped unless VWG_TEST_MOCK=1 (mock backend only),
# so this never sends a real command to the car.
set -euo pipefail
cd "${VWG_GATEWAY_DIR:-$(dirname "$0")/..}"
VWG_TEST_URL="${VWG_TEST_URL:-http://127.0.0.1:18443}" VWG_TEST_CTL="${VWG_TEST_CTL:-$PWD/watch-ctl.sh}" VWG_TEST_MOCK=0   python3 -m pytest -q -p no:cacheprovider tests/contract_live_test.py
