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
    | python3 -c '
import re, sys
allowed = {
    "https://fleet-auth.prd.vn.cloud.tesla.com",
    "https://fleet-api.prd.na.vn.cloud.tesla.com",
    "https://fleet-api.prd.eu.vn.cloud.tesla.com",
    "https://127.0.0.1",
    "https://tesla-proxy.example.com",
}
found = False
for line in sys.stdin:
    urls = re.findall(r"https://[A-Za-z0-9.-]+", line)
    if line.startswith("gateway/") and urls and all(u in allowed for u in urls):
        continue
    sys.stdout.write(line)
    found = True
sys.exit(0 if found else 1)
' >/tmp/placeholder-scan-urls.out; then
  echo "Placeholder scan failed (non-example https URL):"
  cat /tmp/placeholder-scan-urls.out
  fail=1
fi


# Additional deployment-specific checks for the published gateway.
gscan() {
  local label="$1"
  local pattern="$2"
  if git grep -n -I -i -E "$pattern" -- gateway ':!gateway/.gitignore' >/tmp/placeholder-scan-gateway.out 2>/dev/null; then
    echo "Placeholder scan failed ($label):"
    cat /tmp/placeholder-scan-gateway.out
    fail=1
  fi
}
gscan "gateway private host" '[a-z0-9][.]local([:/]|$)'

# Deployment-specific terms come from the environment, never from this repository.
set +e
private_result=$(python3 - <<'PY'
import os, re, subprocess, sys

raw = os.environ.get("PLACEHOLDER_PRIVATE_TERMS", "")
terms = [t.strip().lower() for t in re.split(r"[|\r\n]+", raw) if t.strip()]
if not terms:
    print("Notice: PLACEHOLDER_PRIVATE_TERMS is unset or empty; skipping private-term check.")
    sys.exit(0)

files = subprocess.check_output(["git", "ls-files", "-z"]).decode("utf-8", "surrogateescape").split("\0")
failed = False
for name in files:
    if not name:
        continue
    if any(t in name.lower() for t in terms):
        print("Placeholder scan failed (private term in a tracked file name).")
        failed = True
        continue
    try:
        with open(name, "rb") as fh:
            data = fh.read()
    except (IsADirectoryError, FileNotFoundError):
        continue
    content = data.decode("utf-8", "replace")
    for number, line in enumerate(content.splitlines(), 1):
        lower = line.lower()
        if any(t in lower for t in terms):
            print(f"Placeholder scan failed (private term): {name}:{number}")
            failed = True
sys.exit(1 if failed else 0)
PY
)
private_status=$?
set -e
if [[ -n "$private_result" ]]; then
  printf '%s\n' "$private_result"
fi
if [[ $private_status -ne 0 ]]; then
  if [[ -z "$private_result" ]]; then
    echo "Placeholder scan failed (could not check private terms)."
  fi
  fail=1
fi
gscan "gateway LAN address" '192[.]168[.]'
gscan "gateway private path" '/opt/sites|/root(/|$)|/home/[A-Za-z0-9_-]+'
gscan "gateway vault reference" 'vault'
gscan "gateway CA or key material" '-----BEGIN '

if git grep -n -I -o -E '(dev|req)_[0-9a-f]{16}' -- gateway | grep -v -E ':(dev|req)_0{16}$' >/tmp/placeholder-scan-ids.out; then
  echo "Placeholder scan failed (gateway device or request id):"
  cat /tmp/placeholder-scan-ids.out
  fail=1
fi

gateway_files=$(git ls-files -- gateway)
if printf '%s
' "$gateway_files" >/tmp/placeholder-scan-all-files.out; then :; fi
if grep -E -e '^gateway/(data|secrets)/' -e '^gateway/(docker-compose|compose)([.]override)?[.]yml$' -e '^gateway/[.]env($|[.])' -e '[.](jsonl|crt|cer|pem|key|p12|pfx|sqlite|sqlite3|db|token)$' -e '(fleet_seed|fleet-tokens|ha_token)' /tmp/placeholder-scan-all-files.out | grep -v -x -F 'gateway/.env.example' >/tmp/placeholder-scan-files.out; then
  echo "Placeholder scan failed (gateway runtime or secret file):"
  cat /tmp/placeholder-scan-files.out
  fail=1
fi


# Check each URL in gateway files individually. These are public Tesla API
# endpoints, loopback addresses, and documented example hosts.
gateway_urls=$(git grep -n -I -o -E 'https?://[A-Za-z0-9.-]+' -- gateway ':!scripts/placeholder-scan.sh' || true)
if [ -n "$gateway_urls" ]; then
  unexpected=$(printf '%s
' "$gateway_urls" | grep -v -E '[:]https?://(127[.]0[.]0[.]1|localhost|github[.]com|([a-z0-9-]+[.])*example[.]com|fleet-auth[.]prd[.]vn[.]cloud[.]tesla[.]com|fleet-api[.]prd[.](na|eu)[.]vn[.]cloud[.]tesla[.]com)$' || true)
  if [ -n "$unexpected" ]; then
    echo "Placeholder scan failed (unexpected gateway URL):"
    printf '%s
' "$unexpected"
    fail=1
  fi
fi

if [[ "$fail" -ne 0 ]]; then
  exit 1
fi

echo "Placeholder scan passed."
