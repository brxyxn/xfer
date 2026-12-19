#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
app=build/Xfer.app
mkdir -p "$app/Contents/MacOS"
cp macos/Info.plist "$app/Contents/"
resources="$app/Contents/Resources"
mkdir -p "$resources"
cp macos/Resources/Xfer.icns macos/Resources/XferTemplate*.png "$resources/"
if [[ -n "${XFER_VERSION:-}" ]]; then
  plutil -replace CFBundleShortVersionString -string "$XFER_VERSION" "$app/Contents/Info.plist"
  plutil -replace CFBundleVersion -string "$XFER_VERSION" "$app/Contents/Info.plist"
fi

compile() {
  swiftc -O -module-cache-path build/modules -target "$1-apple-macos14" macos/*.swift -o "$2"
}

binary="$app/Contents/MacOS/Xfer"
if [[ "${1:-}" == --universal ]]; then
  compile arm64 build/Xfer-arm64
  compile x86_64 build/Xfer-x86_64
  lipo -create build/Xfer-arm64 build/Xfer-x86_64 -output "$binary"
  lipo "$binary" -verify_arch arm64
  lipo "$binary" -verify_arch x86_64
else
  compile "$(uname -m)" "$binary"
fi
codesign --force --sign - --entitlements macos/Xfer.entitlements "$app"
codesign --verify --strict "$app"
