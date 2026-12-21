#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-only
# Builds build/AutoHotspotBar.app. Needs only the Xcode Command Line Tools.
set -eu
cd "$(dirname "$0")"

MIN_MACOS=12.0
APP=build/AutoHotspotBar.app

rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS"

swiftc -O -swift-version 5 -module-name AutoHotspotBar \
    -target "$(uname -m)-apple-macos$MIN_MACOS" \
    -framework AppKit -framework IOBluetooth -framework CoreBluetooth -framework Foundation \
    Sources/*.swift -o "$APP/Contents/MacOS/AutoHotspotBar"

cat > "$APP/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleIdentifier</key><string>io.github.brunoalumn.autohotspot.mac</string>
    <key>CFBundleName</key><string>AutoHotspot</string>
    <key>CFBundleExecutable</key><string>AutoHotspotBar</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>CFBundleShortVersionString</key><string>1.0.0</string>
    <key>CFBundleVersion</key><string>1</string>
    <key>LSMinimumSystemVersion</key><string>$MIN_MACOS</string>
    <key>LSUIElement</key><true/>
    <key>NSBluetoothAlwaysUsageDescription</key>
    <string>AutoHotspot uses Bluetooth to check your paired phones and switch their hotspots on or off.</string>
</dict>
</plist>
PLIST

plutil -lint "$APP/Contents/Info.plist"
# "-" is an ad-hoc signature. Set CODESIGN_IDENTITY to use a certificate instead.
codesign --force --sign "${CODESIGN_IDENTITY:--}" "$APP"
echo "Built $APP"
