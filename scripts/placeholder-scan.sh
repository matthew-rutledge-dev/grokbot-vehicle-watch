#!/usr/bin/env bash
# Fail CI if committed files contain likely secrets or non-placeholder infrastructure.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"

fail=0

scan() {
  local label="$1"
  local pattern="$2"
  if git grep -n -I -E "$pattern" -- \
      ':!LICENSE' \
      ':!gradle/wrapper/gradle-wrapper.jar' \
      ':!scripts/placeholder-scan.sh' \
      >/tmp/placeholder-scan.out 2>/dev/null; then
    echo "Placeholder scan failed ($label):"
    cat /tmp/placeholder-scan.out
    fail=1
  fi
}

# 17-character VIN-like tokens (A-HJ-NPR-Z0-9).
scan "VIN-like token" '\b[A-HJ-NPR-Z0-9]{17}\b'

# RFC1918 addresses.
scan "private IPv4" '\b(10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}|192\.168\.[0-9]{1,3}\.[0-9]{1,3}|172\.(1[6-9]|2[0-9]|3[0-1])\.[0-9]{1,3}\.[0-9]{1,3})\b'

# Real-looking gateway hosts: allow only the documented example hostname.
if git grep -n -I -E 'https://[A-Za-z0-9.-]+' -- \
    ':!LICENSE' \
    ':!gradle/wrapper/gradle-wrapper.jar' \
    ':!scripts/placeholder-scan.sh' \
    | grep -v 'https://watch-gateway.example.com' \
    | grep -v 'https://developer.android.com' \
    | grep -v 'https://www.apache.org' \
    | grep -v 'https://github.com' \
    | grep -v 'https://services.gradle.org' \
    | grep -v 'https://schemas.android.com' \
    >/tmp/placeholder-scan-urls.out; then
  echo "Placeholder scan failed (non-example https URL):"
  cat /tmp/placeholder-scan-urls.out
  fail=1
fi

if [[ "$fail" -ne 0 ]]; then
  exit 1
fi

echo "Placeholder scan passed."
