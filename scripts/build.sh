#!/bin/bash
# Zero-Xcode iOS 10.3.3 ARM64 build script for CineMonitor.
# Usage:
#   scripts/build.sh --smoke   # Compile App/ skeleton only (Metal 1.2 runtime smoke test)
#   scripts/build.sh           # Compile all modules under CineMonitor/
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODE="full"
if [ "${1:-}" = "--smoke" ]; then
  MODE="smoke"
fi

SDK="${IOS10_SDK:-}"
if [ -z "$SDK" ]; then
  for candidate in \
    "$HOME/sdk/iPhoneOS10.3.sdk" \
    "$HOME/theos/sdks/iPhoneOS10.3.sdk"; do
    if [ -d "$candidate/System/Library/Frameworks/UIKit.framework" ]; then
      SDK="$candidate"
      break
    fi
  done
fi

if [ -z "$SDK" ] || [ ! -d "$SDK/System/Library/Frameworks/UIKit.framework" ]; then
  echo "ERROR: iPhoneOS10.3.sdk not found. Set IOS10_SDK or restore to ~/sdk/iPhoneOS10.3.sdk" >&2
  exit 1
fi

APP_NAME="CineMonitor"
BUNDLE_ID="${CM_BUNDLE_ID:-com.dsh.cinemonitor}"
TEAM_PREFIX="${CM_TEAM_PREFIX:-DSHCINE010}"
OUT="$ROOT/build"
APP="$OUT/$APP_NAME.app"
IPA="$OUT/$APP_NAME.ipa"

mkdir -p "$OUT"
rm -rf "$APP"
mkdir -p "$APP"

echo "[1/5] Collect sources (mode=$MODE, sdk=$SDK)"
MODE_FLAGS=()
if [ "$MODE" = "smoke" ]; then
  OBJC_SOURCES="$ROOT/CineMonitor/App/main.m $ROOT/CineMonitor/App/AppDelegate.m"
  C_SOURCES=""
  MODE_FLAGS+=("-DCM_SMOKE_ONLY=1")
else
  OBJC_SOURCES=$(find "$ROOT/CineMonitor" -name '*.m' -print | sort)
  C_SOURCES=$(find "$ROOT/CineMonitor" -name '*.c' -print | sort)
fi

EXTRA_INCLUDES=()
EXTRA_LIBS=()
TP_PREFIX="$ROOT/third_party/ios-arm64"
if [ "$MODE" != "smoke" ] && [ -d "$TP_PREFIX/include" ]; then
  EXTRA_INCLUDES+=("-I" "$TP_PREFIX/include")
fi
if [ "$MODE" != "smoke" ] && [ -d "$TP_PREFIX/lib" ]; then
  # Deterministic link order for WebRTC + Opus + FFmpeg HEVC static libs (dependents before dependencies)
  for libname in libjuice-static.a libjuice.a libusrsctp.a libsrtp2.a libmbedtls.a libmbedx509.a libmbedcrypto.a libopus.a libavcodec.a libavutil.a; do
    if [ -f "$TP_PREFIX/lib/$libname" ]; then
      EXTRA_LIBS+=("$TP_PREFIX/lib/$libname")
    fi
  done
  EXTRA_LIBS+=("-liconv" "-lz")
fi

echo "[2/5] Compile ARM64 iOS 10.0+ binary (SDK 10.3)"
OBJS=()
OBJ_DIR="$OUT/obj"
rm -rf "$OBJ_DIR"
mkdir -p "$OBJ_DIR"

COMMON_FLAGS=(
  -target arm64-apple-ios10.0
  -miphoneos-version-min=10.0
  -isysroot "$SDK"
  -O2 -g0
  -Wall -Wextra -Wno-unused-parameter -Wno-deprecated-declarations -Wno-nullability-completeness
  -I "$ROOT/CineMonitor"
  -I "$ROOT/CineMonitor/App"
  -I "$ROOT/CineMonitor/Protocol"
  -I "$ROOT/CineMonitor/Media"
  -I "$ROOT/CineMonitor/Render"
  -I "$ROOT/CineMonitor/UI"
)
if [ ${#EXTRA_INCLUDES[@]} -gt 0 ]; then
  COMMON_FLAGS+=("${EXTRA_INCLUDES[@]}")
fi
if [ ${#MODE_FLAGS[@]} -gt 0 ]; then
  COMMON_FLAGS+=("${MODE_FLAGS[@]}")
fi

idx=0
for src in $C_SOURCES; do
  [ -z "$src" ] && continue
  obj="$OBJ_DIR/c_${idx}_$(basename "$src").o"
  clang "${COMMON_FLAGS[@]}" -std=c99 -c "$src" -o "$obj"
  OBJS+=("$obj")
  idx=$((idx + 1))
done

for src in $OBJC_SOURCES; do
  [ -z "$src" ] && continue
  obj="$OBJ_DIR/m_${idx}_$(basename "$src").o"
  clang "${COMMON_FLAGS[@]}" -fobjc-arc -fno-objc-arc-exceptions -c "$src" -o "$obj"
  OBJS+=("$obj")
  idx=$((idx + 1))
done

LINK_CMD=(
  clang
  -target arm64-apple-ios10.0
  -miphoneos-version-min=10.0
  -isysroot "$SDK"
  -fobjc-arc
  -framework UIKit
  -framework Foundation
  -framework CoreGraphics
  -framework QuartzCore
  -framework CoreFoundation
  -framework CoreVideo
  -framework CoreMedia
  -framework VideoToolbox
  -framework Metal
  -framework AVFoundation
  -framework AudioToolbox
  -framework Accelerate
  -framework Security
  -framework SystemConfiguration
  -framework CFNetwork
  -Wl,-ld_classic
  # Legacy SDKSettings.plist is not read by recent clang. Keep deployment at
  # 10.0, but report the real SDK to UIKit (ProMotion timing arrived in 10.3).
  -Wl,-platform_version,ios,10.0,"$(/usr/libexec/PlistBuddy -c 'Print :Version' "$SDK/SDKSettings.plist")"
  -Wl,-undefined,dynamic_lookup
  -Wl,-needed_framework,Foundation
  -Wl,-needed_framework,UIKit
  -Wl,-map,"$OUT/linkmap.txt"
  -o "$APP/$APP_NAME"
  "${OBJS[@]}"
)
if [ ${#EXTRA_LIBS[@]} -gt 0 ]; then
  LINK_CMD+=("${EXTRA_LIBS[@]}")
fi

"${LINK_CMD[@]}" 2>&1 | tee "$OUT/compile.log"

if [ ! -x "$APP/$APP_NAME" ]; then
  echo "ERROR: link failed; inspect $OUT/compile.log" >&2
  exit 1
fi

echo "[3/5] Copy Info.plist, AppIcons, lproj localizations & resources"
cp "$ROOT/Resources/Info.plist" "$APP/Info.plist"
if ls "$ROOT/Resources/"*.png >/dev/null 2>&1; then
  cp "$ROOT/Resources/"*.png "$APP/"
fi
if ls "$ROOT/Resources/AppIcon/"*.png >/dev/null 2>&1; then
  cp "$ROOT/Resources/AppIcon/"*.png "$APP/"
fi
for lproj in "$ROOT/Resources/"*.lproj; do
  if [ -d "$lproj" ]; then
    cp -R "$lproj" "$APP/"
  fi
done
plutil -lint "$APP/Info.plist" >/dev/null

echo "[4/5] Ad-hoc sign with ldid"
ENTITLEMENTS="$OUT/.entitlements.plist"
cat > "$ENTITLEMENTS" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>application-identifier</key><string>${TEAM_PREFIX}.${BUNDLE_ID}</string>
  <key>keychain-access-groups</key><array><string>${TEAM_PREFIX}.${BUNDLE_ID}</string></array>
  <key>get-task-allow</key><true/>
</dict></plist>
PLIST

strip -x "$APP/$APP_NAME" 2>/dev/null || true
codesign --remove-signature "$APP/$APP_NAME" 2>/dev/null || true
ldid -S"$ENTITLEMENTS" "$APP/$APP_NAME"
rm -f "$ENTITLEMENTS"
chmod +x "$APP/$APP_NAME"

echo "[5/5] Package IPA"
rm -f "$IPA"
rm -rf "$OUT/_pkg"
mkdir -p "$OUT/_pkg/Payload"
cp -R "$APP" "$OUT/_pkg/Payload/"
(cd "$OUT/_pkg" && zip -qry "$IPA" Payload)
rm -rf "$OUT/_pkg"

echo "Built $IPA ($(du -h "$IPA" | cut -f1)) [mode=$MODE]"
