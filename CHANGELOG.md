# Changelog

All notable changes to AutoHotspot are documented here.

## 2.1.1

**Android**
- Hardened OTP forwarding so codes respect `mayRelay()` sharing checks, guarded pending foreground-service starts with `AtomicInteger`, validated `BootReceiver` intents, and tightened dual-SIM call/SMS subscription selection and speakerphone timer cleanup.
- Fixed encrypted Wi-Fi/Tailscale link edge cases: cancellable exchange and dial socket cleanup, monotonic replay/timeout clocks, strict 256-bit key and newline-safe `ReplayGuard` validation, strict RFC 4291 IPv6 parsing, and NSD listener cleanup.
- Fixed Android 12–16 askable permission filtering, bounded `DAILY_BURN_EXECUTOR`, added fold/unfold inset handling and API 33+ `OnBackInvokedCallback`, added `data_extraction_rules.xml` and a monochrome adaptive icon, and cleared all source and resource lint warnings.

**macOS menu bar companion (`AutoHotspotBar.app`)**
- Fixed unpadded base64 decoding, JSON boolean and `NaN` parsing, `WifiExchange` timer cleanup, strict `inet_pton` IP validation, and mid-open `BluetoothLink` cancellation.
- Hardened updater URL traversal checks, fixed macOS 13 Ventura SF Symbol fallbacks, preserved Tuckaway `autosaveName` visibility handling, and added `codesign --verify --strict` to `build.sh`.

## 2.1.0

**Android**
- Added **Send text** in each paired phone's `⋮` menu on Receiver so you can compose and send brand-new SMS messages through a synced Samsung phone's SIM over Bluetooth, Home Wi-Fi, or Tailscale, with a contact picker that requires no extra `READ_CONTACTS` permission and safe retry deduplication.
- Added **Recent activity** (`RelayLog`) under **Settings › Calls & texts**: a 10-entry memory-only ring buffer showing recent relayed calls, texts, codes, and sent texts with their route (`Bluetooth`, `Home Wi-Fi`, `Tailscale`) and outcome (never storing message bodies).
- Added **Send test alert** (`RELAY_TEST`) under **Settings › Calls & texts** to test incoming call and text alerts end-to-end across paired phones or preview locally in one tap.

**macOS menu bar companion (`AutoHotspotBar.app`)**
- Built as a universal `arm64 + x86_64` binary with a custom build-time vector `AppIcon.icns`.
- Added **Launch at Login** (`SMAppService.mainApp`), a built-in GitHub Releases update checker (**Check for Updates…** and opt-in automatic daily checks), and an optional **Show Best Phone in Menu Bar** live readout (`81% · 64G`).

## 2.0.0

**Android**
- Added live **Home Wi-Fi** and **Tailscale** route chips on home cards when a phone answers remotely (Bluetooth cards stay unchanged).
- Added a **Test link** button per phone in **Settings › Calls & texts › Wi-Fi / Tailscale link** with round-trip latency and actionable diagnostics for key mismatch, clock skew, or unreachable hosts.
- Added automatic network address monitoring (`AddressWatch`): when Wi-Fi or VPN addresses change while listening, the phone re-advertises over mDNS and announces its new IP to synced peers over the encrypted link.
- Added customizable **Quick replies** (up to 5 presets, pre-filled with 4 defaults) directly on the incoming-call **Reply SMS** action and in **Settings › Calls & texts**.
- Hardened Bluetooth restart key retention, foreground service startup, call-ID isolation across back-to-back calls, dual-SIM "ask every time" SMS sending, and off-main-thread SMS relay.

**macOS menu bar companion (`AutoHotspotBar.app`)**
- Added AES-256-GCM encrypted Wi-Fi / Tailscale TCP transport (`CryptoKit`) and Bonjour `_autohotspot._tcp` discovery matching Android's `AHW1:` wire format, with automatic Bluetooth `WIFI_SYNC` key exchange stored in Login Keychain.
- Added live 5G/LTE cellular network and signal bar display, charging indicators, cycle headroom, 1-click **Connect Best Phone**, **Ring Phone**, **Turn off in 30m / 60m** local sleep timers, and **Test link** diagnostics.
- Added explicit `autosaveName` and bundle-ID signing for **Tuckaway** menu-bar manager visible-section persistence, plus 111 Swift & Android-JVM interop tests.

## 1.9.0

- Added **Share calls & texts** (off by default): incoming calls on a Sender phone show up on your Receiver with **Answer**, **Speaker**, **Decline** and **Reply SMS**, plus missed-call alerts with an inline reply.
- Added full SMS forwarding with inline **Reply**, sent as a real text through the phone the message came to. Login codes inside a forwarded text get a **Copy** button instead of a second alert.
- Added an encrypted Wi-Fi and Tailscale link (AES-256-GCM) that takes over when Bluetooth is out of range. Phones swap keys and addresses by themselves over their Bluetooth bond and find each other again on the home Wi-Fi.
- Phone status, wake, turn-off, ring and login codes now also work over that link; the phone's card says **At home · Wi-Fi** or **Live · Tailscale**.
- **Connect best phone** and switch suggestions prefer phones close enough for Bluetooth.
- Login codes now also reach Receivers from phones set up only as Sender.
- Added **Settings › Calls & texts** with a synced-phone list, manual addresses and a per-phone sharing switch. A Sender asks before it shares with a phone that synced by itself, and unpairing a phone deletes its key.

## 1.8.0

- Moved secondary controls, role selection, thresholds, permissions, Routine setup, and app updates into a dedicated **Settings** screen.
- Simplified the home screen: Receiver shows only your phones and a docked **Connect best phone** button; Sender shows only the **Remote wake** row and the **Mobile data** card once setup is finished.
- Added a single attention slot on Home for permissions, updates, first-time setup steps, and the Quick Settings tile tip.
- Added progressive-disclosure live lines on phone cards with inline sleep timer pills, Wi-Fi join status, and dismissible metered-network nudges.
- Replaced text-glyph signal bars with a custom-drawn `SignalBarsView` and cleaned up the 7-day burn chart with a dashed daily budget line.
- Fixed wakes triggered from the Quick Settings tile, home screen widget, and switch notification so they start session tracking and auto-off.
- Fixed the sleep timer so turning off a hotspot also ends its active usage session.
- Fixed the **Connect** button staying grey after a command finished.

## 1.7.0

- Added 1-tap **Connect best phone** parallel scoring across paired hotspot phones.
- Added automatic hotspot turn-off when joining another Wi-Fi network, plus real Wi-Fi join confirmation.
- Added live session data and duration tracking with a metered Wi-Fi warning.
- Added low-battery and low-data guardrails on Sender phones and 1-tap switch notifications on Receiver phones.
- Added an OLED home screen widget and Instant Smart-Wake mode for the Quick Settings tile.
- Added opt-in Vodafone ES renewal/alert SMS auto-sync and offline Bluetooth SMS 2FA code forwarding.
- Added cellular network type and signal bars telemetry, offline Bluetooth Ring My Phone, hotspot auto-sleep timer, battery alerts, and a 7-day burn chart.
- Added the native macOS menu bar companion app in `mac-companion/`.

## 1.6.0

- Rebuilt the Android UI with Material 3 light and pure-black OLED dark themes, persistent phone cards, segmented data gauges with cycle-pace ticks, and drag-to-dismiss Quick Settings picker sheet.

## 1.5.0

- Added Receiver, Sender, and Both device role selection.
- Fixed hairline divider and progress bar layout heights inside scroll views.

## 1.4.0

- Added responsive layouts for narrow cover screens, standard slab phones, and unfolded foldables.

## 1.3.0

- Added local prepaid mobile data tracking via Android Usage Access and offline Bluetooth status telemetry (battery, charging state, remaining GB, renewal cycle).

## 1.2.0

- Initial public release: offline Bluetooth RFCOMM wake and turn-off, Samsung Modes & Routines bridge, Quick Settings tile, and in-app GitHub Releases updater.
