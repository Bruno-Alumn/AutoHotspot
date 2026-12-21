# AutoHotspot for Mac

A menu-bar app that shows each paired phone's remaining data and battery, and wakes or turns off its hotspot over Bluetooth.

```bash
cd mac-companion
./build.sh
open build/AutoHotspotBar.app
```

Building needs macOS 12 or later and the Xcode Command Line Tools (`xcode-select --install`).

## Setup

1. On the phone, set up AutoHotspot as a host and turn on **Allow remote wake** (see the [main README](../README.md)).
2. Pair the phone with this Mac in System Settings > Bluetooth.
3. Open AutoHotspotBar and allow Bluetooth access.

Paired phones running AutoHotspot appear by themselves. If one doesn't, tick it under **Choose Paired Phones**.

## Good to know

- **Wake Hotspot** asks the phone to turn its hotspot on. The Mac doesn't join the Wi-Fi for you, but macOS can do so if you have saved that network with auto-join on.
- After a command, the menu-bar icon briefly shows a tick if the phone got the request or a warning if it didn't. Open the menu for details.
- The default build is signed ad hoc, so macOS may ask for Bluetooth access again after a rebuild. To avoid that, build with your own certificate: `CODESIGN_IDENTITY="Apple Development: …" ./build.sh`.
