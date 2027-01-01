#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-only
# Builds build/AutoHotspotBar.app. Needs only the Xcode Command Line Tools.
set -eu
cd "$(dirname "$0")"

MIN_MACOS=12.0
VERSION=2.1.1
# Apple Silicon and Intel in one binary. Set ARCHS=arm64 or ARCHS=x86_64 for a faster build of
# one of them.
ARCHS=${ARCHS:-"arm64 x86_64"}
APP=build/AutoHotspotBar.app
WORK=build/intermediates

rm -rf "$APP" "$WORK"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources" "$WORK"

SLICES=""
for ARCH in $ARCHS; do
    # A warning stops the build, so none slips in unnoticed.
    swiftc -O -swift-version 5 -warnings-as-errors -module-name AutoHotspotBar \
        -target "$ARCH-apple-macos$MIN_MACOS" \
        -framework AppKit -framework IOBluetooth -framework CoreBluetooth -framework Foundation \
        -framework Network -framework CryptoKit -framework Security -framework ServiceManagement \
        Sources/*.swift -o "$WORK/AutoHotspotBar-$ARCH"
    SLICES="$SLICES $WORK/AutoHotspotBar-$ARCH"
done
# shellcheck disable=SC2086
lipo -create $SLICES -output "$APP/Contents/MacOS/AutoHotspotBar"

# The icon is drawn by code, so that no binary has to be kept in the repository.
swiftc -O -swift-version 5 -warnings-as-errors Tools/MakeIcon.swift -o "$WORK/make-icon"
"$WORK/make-icon" "$WORK/AppIcon.iconset"
iconutil --convert icns "$WORK/AppIcon.iconset" --output "$APP/Contents/Resources/AppIcon.icns"

cat > "$APP/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleIdentifier</key><string>io.github.brunoalumn.autohotspot.mac</string>
    <key>CFBundleName</key><string>AutoHotspot</string>
    <key>CFBundleDisplayName</key><string>AutoHotspot</string>
    <key>CFBundleExecutable</key><string>AutoHotspotBar</string>
    <key>CFBundleIconFile</key><string>AppIcon</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>CFBundleInfoDictionaryVersion</key><string>6.0</string>
    <key>CFBundleShortVersionString</key><string>$VERSION</string>
    <key>CFBundleVersion</key><string>5</string>
    <key>LSMinimumSystemVersion</key><string>$MIN_MACOS</string>
    <key>LSApplicationCategoryType</key><string>public.app-category.utilities</string>
    <key>LSUIElement</key><true/>
    <key>NSHighResolutionCapable</key><true/>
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
codesign --verify --strict "$APP"
rm -rf "$WORK"
echo "Built $APP $VERSION ($(lipo -archs "$APP/Contents/MacOS/AutoHotspotBar"))"
