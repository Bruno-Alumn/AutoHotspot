#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-only
# Builds build/AutoHotspotBar.app. Needs only the Xcode Command Line Tools.
set -eu
cd "$(dirname "$0")"

MIN_MACOS=12.0
VERSION=2.0.0
APP=build/AutoHotspotBar.app

rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS"

# A warning stops the build, so none slips in unnoticed.
swiftc -O -swift-version 5 -warnings-as-errors -module-name AutoHotspotBar \
    -target "$(uname -m)-apple-macos$MIN_MACOS" \
    -framework AppKit -framework IOBluetooth -framework CoreBluetooth -framework Foundation \
    -framework Network -framework CryptoKit -framework Security \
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
    <key>CFBundleShortVersionString</key><string>$VERSION</string>
    <key>CFBundleVersion</key><string>3</string>
    <key>LSMinimumSystemVersion</key><string>$MIN_MACOS</string>
    <key>LSUIElement</key><true/>
    <key>NSBluetoothAlwaysUsageDescription</key>
    <string>AutoHotspot uses Bluetooth to check your paired phones and switch their hotspots on or off.</string>
    <key>NSLocalNetworkUsageDescription</key>
    <string>AutoHotspot looks for your phones on this network, so it can reach them when they are out of Bluetooth range.</string>
    <key>NSBonjourServices</key>
    <array>
        <string>_autohotspot._tcp</string>
    </array>
</dict>
</plist>
PLIST

plutil -lint "$APP/Contents/Info.plist"
# "-" is an ad-hoc signature. Set CODESIGN_IDENTITY to use a certificate instead.
codesign --force --sign "${CODESIGN_IDENTITY:--}" --identifier io.github.brunoalumn.autohotspot.mac "$APP"
echo "Built $APP"
