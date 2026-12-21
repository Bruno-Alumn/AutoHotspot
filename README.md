# AutoHotspot

Instant, targeted cross-brand Auto Hotspot for Android — wake a specific paired phone's Mobile Hotspot over encrypted Bluetooth and auto-join its Wi-Fi in one tap, with **zero root**, **zero ADB**, and **zero cloud account**.

Built so non-Samsung phones (like an OPPO Find N5) can enjoy Samsung-style one-tap Auto Hotspot across multiple nearby phones (e.g. a Galaxy S24 Ultra and Galaxy Z Flip5) without ever waking the wrong phone.

## Features

- **Targeted unicast Bluetooth wake** — pick the exact phone you want to connect to; other nearby phones stay completely untouched.
- **Live remaining GB & battery telemetry (offline)** — see each host phone's remaining prepaid data (e.g. Vodafone ES 28-day cycle) and battery % right inside the Quick Settings picker over Bluetooth *before* connecting.
- **Works completely offline** — Bluetooth RFCOMM wake and telemetry work when the client phone has no SIM and no Wi-Fi.
- **Quick Settings floating sheet** — pull down Quick Settings → tap **Auto Hotspot** → choose your phone → **Connect** or **Off**.
- **Zero root / zero ADB** — on Samsung host phones, triggers Mobile Hotspot cleanly through Samsung's built-in **Modes & Routines**.
- **Built-in GitHub Releases updater** — checks `Bruno-Alumn/AutoHotspot` for new signed releases and updates right from inside the app.
- **Light & OLED Dark Material 3 UI** — fast, edge-to-edge, no background bloat.

## Download

Grab the latest signed APK from [Releases](https://github.com/Bruno-Alumn/AutoHotspot/releases/latest) and install the same APK on each phone.

## Quick Setup

### 1. Pair your phones over Bluetooth
Pair your client phone (e.g. OPPO Find N5) with your host phone(s) (e.g. Galaxy S24 Ultra / Z Flip5) in standard Android Bluetooth Settings.

### 2. Enable sharing on the host phone (Samsung)
1. Open **AutoHotspot** → turn on **Allow remote wake**.
2. Open **Settings → Modes and Routines → Routines → +** (or tap **Open Routines** inside AutoHotspot):
   - **If:** *Notification received* → App: **AutoHotspot** → Keyword: `HOTSPOT_ON`
   - **Then:** *Connections* → *Mobile Hotspot* → **Turn on**
   - *(Optional)* Add a second routine with keyword `HOTSPOT_OFF` → **Turn off**.
3. Tap **Test hotspot** inside AutoHotspot to verify Mobile Hotspot switches on immediately.

### 3. Add the host phone on your client phone
1. Open **AutoHotspot** → tap **+ Add phone** → choose your paired phone.
2. Optionally enter its hotspot Wi-Fi name and password so Android auto-joins immediately once woken.
3. Tap **Quick Settings tile → Add** for 1-tap access from your notification shade.

## Building from Source

```bash
./gradlew testDebugUnitTest assembleDebug
```

For signed release builds, create a local `keystore.properties` (gitignored):

```properties
storeFile=path/to/your.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Then run:

```bash
./gradlew assembleRelease
```

## License

GPL-3.0-only
