#!/bin/bash
set -eu
cd "$(dirname "$0")/.."
app=build/Xfer.app
mkdir -p "$app/Contents/MacOS"
cp macos/Info.plist "$app/Contents/"
swiftc -O -module-cache-path build/modules -target "$(uname -m)-apple-macos14" macos/*.swift -o "$app/Contents/MacOS/Xfer"
codesign --force --sign - --entitlements macos/Xfer.entitlements "$app"
codesign --verify --strict "$app"
