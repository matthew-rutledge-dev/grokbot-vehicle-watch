#!/usr/bin/env bash
# Verify that the R8 release APK still contains the VehicleWatch operational logs.
#
# Fails if any operational log marker is missing from the release dex files, or if the
# release dex no longer calls android.util.Log.i (for example because an R8
# -assumenosideeffects rule removed the calls). Also fails if a keep/optimization rule
# asks R8 to strip android.util.Log.
#
# Usage: scripts/check-release-logs.sh [path/to/app-release.apk]
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
apk="${1:-$root/app/build/outputs/apk/release/app-release.apk}"

if [[ ! -f "$apk" ]]; then
  echo "Release log check failed: APK not found: $apk" >&2
  exit 1
fi

# Markers written by VehicleWatchLog, the MainActivity startup timing line, and gateway warnings.
markers=(
  "action_requested action="
  "guard_armed action="
  "guard_completed action="
  "guard_cancelled action="
  "guard_blocked action="
  "hold_started label="
  "hold_completed label="
  "hold_cancelled label="
  "command_sending action="
  "command_sent action="
  "command_result action="
  "startup_activity_created elapsed_ms="
)

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
unzip -q -o "$apk" 'classes*.dex' -d "$work"

fail=0
for marker in "${markers[@]}"; do
  # grep -c (not -q) so an early grep exit cannot SIGPIPE strings under pipefail.
  if [[ "$(cat "$work"/classes*.dex | strings -a | grep -cF -- "$marker" || true)" -eq 0 ]]; then
    echo "Release log check failed: missing log marker: $marker" >&2
    fail=1
  fi
done

dexdump=""
if command -v dexdump >/dev/null 2>&1; then
  dexdump="$(command -v dexdump)"
elif [[ -n "${ANDROID_HOME:-}" && -x "$ANDROID_HOME/build-tools/37.0.0/dexdump" ]]; then
  dexdump="$ANDROID_HOME/build-tools/37.0.0/dexdump"
elif [[ -x /tmp/ww7-sdk/build-tools/37.0.0/dexdump ]]; then
  dexdump="/tmp/ww7-sdk/build-tools/37.0.0/dexdump"
fi

if [[ -n "$dexdump" ]]; then
  calls=0
  for dex in "$work"/classes*.dex; do
    n="$("$dexdump" -d "$dex" 2>/dev/null | grep -c 'Landroid/util/Log;\.i:' || true)"
    calls=$((calls + n))
  done
  if [[ "$calls" -eq 0 ]]; then
    echo "Release log check failed: no android.util.Log.i calls remain in the release dex." >&2
    fail=1
  else
    echo "Release dex contains $calls android.util.Log.i call(s)."
  fi
else
  echo "dexdump not found; checked log marker strings only."
fi

# Reject rules that would strip android.util.Log calls at optimization time.
if grep -R -n -E -- '^[[:space:]]*-assumenosideeffects.*android\.util\.Log' \
    --include='*.pro' "$root/app" "$root/core" "$root/feature" 2>/dev/null | grep -v '/build/'; then
  echo "Release log check failed: a ProGuard rule strips android.util.Log." >&2
  fail=1
fi

if [[ "$fail" -ne 0 ]]; then
  exit 1
fi
echo "Release log check passed: $apk"
