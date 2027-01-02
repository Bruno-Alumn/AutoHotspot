#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-only
# Builds and runs the tests. Needs only the Xcode Command Line Tools.
#
# When a JDK, the Android SDK and a built Android app are around, the tests also talk to the
# Android app's own protocol classes, compiled as they are and run on a desktop JVM. Nothing
# outside build/ is written.
set -eu
cd "$(dirname "$0")"

OUT=build/tests
mkdir -p "$OUT"

# Everything that doesn't need a menu bar or a live Bluetooth radio.
swiftc -swift-version 5 -warnings-as-errors -module-name AutoHotspotTests \
    -target "$(uname -m)-apple-macos12.0" \
    Sources/HotspotProtocol.swift Sources/PhoneText.swift Sources/SmartPick.swift \
    Sources/WifiCrypto.swift Sources/WifiLink.swift Sources/WifiTransport.swift \
    Sources/PhoneStore.swift Sources/UpdateChecker.swift \
    Sources/BluetoothLink.swift Sources/PhoneCourier.swift Sources/MenuStyle.swift \
    Tests/*.swift \
    -o "$OUT/AutoHotspotTests"

first() { for f in "$@"; do [ -e "$f" ] && { echo "$f"; return; }; done; echo ""; }

APP_SRC=../app/src/main/java
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
JAVAC=$(first "${JAVA_HOME:-/nonexistent}/bin/javac" \
    "$HOME"/.gradle/jdks/*/*/Contents/Home/bin/javac \
    "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/javac")
JSON_JAR=$(first "$HOME"/.gradle/caches/modules-2/files-2.1/org.json/json/*/*/json-*.jar)
ANDROID_JAR=$(first "$SDK"/platforms/android-*/android.jar)
R_JAR=$(first ../app/build/intermediates/compile_and_runtime_not_namespaced_r_class_jar/*/*/R.jar)

JAVA=""
CLASSPATH=""
if [ -n "$JAVAC" ] && [ -n "$JSON_JAR" ] && [ -n "$ANDROID_JAR" ] && [ -n "$R_JAR" ]; then
    rm -rf "$OUT/android"
    mkdir -p "$OUT/android"
    # org.json comes first: android.jar only holds stubs of it.
    if "$JAVAC" -nowarn -implicit:class -d "$OUT/android" -sourcepath "$APP_SRC" \
        -cp "$JSON_JAR:$R_JAR:$ANDROID_JAR" Tests/interop/InteropPhone.java; then
        JAVA="$(dirname "$JAVAC")/java"
        CLASSPATH="$OUT/android:$JSON_JAR:$ANDROID_JAR"
    else
        echo "The Android sources didn't compile on their own; skipping the tests against them." >&2
    fi
fi

AUTOHOTSPOT_INTEROP_JAVA="$JAVA" AUTOHOTSPOT_INTEROP_CLASSPATH="$CLASSPATH" \
    "$OUT/AutoHotspotTests"
