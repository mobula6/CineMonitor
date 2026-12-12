#!/bin/bash
# Deploy CineMonitor IPA to USB-connected iPad Pro 10.5 (iOS 10.3.3, AppSync Unified).
# SAFETY: Never reboot the tethered-downgraded iPad!
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
IPA="${1:-$ROOT/build/CineMonitor.ipa}"
BUNDLE_ID="${CM_BUNDLE_ID:-com.dsh.cinemonitor}"

if [ ! -f "$IPA" ]; then
  echo "ERROR: IPA not found at $IPA. Run scripts/build.sh first." >&2
  exit 1
fi

UDID="$(idevice_id -l | head -n 1 || true)"
if [ -z "$UDID" ]; then
  echo "ERROR: No USB iOS device detected via idevice_id." >&2
  exit 1
fi

echo "[1/2] Installing $IPA onto device $UDID..."
if ideviceinstaller -u "$UDID" list 2>/dev/null | grep -q "$BUNDLE_ID"; then
  ideviceinstaller -u "$UDID" upgrade "$IPA"
else
  ideviceinstaller -u "$UDID" install "$IPA"
fi

echo "[2/2] Launching $BUNDLE_ID..."
idevicedebug -u "$UDID" --detach run "$BUNDLE_ID"
echo "Deployed and launched $BUNDLE_ID successfully."
