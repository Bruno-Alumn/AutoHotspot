<div align="center">

<img src="docs/media/icon.png" width="128" height="128" alt="AutoHotspot app icon">

# AutoHotspot

**Your other phone's hotspot, one tap away.**

Turn on a paired Android phone's hotspot over Bluetooth, without touching it or locking yourself into one brand.

<a href="https://github.com/Bruno-Alumn/AutoHotspot/releases/latest"><img src="https://img.shields.io/badge/Download_for_Android-155FE6?style=for-the-badge&logo=android&logoColor=white" alt="Download AutoHotspot for Android" height="36"></a>

<a href="https://github.com/Bruno-Alumn/AutoHotspot/releases/latest"><img src="https://img.shields.io/github/v/release/Bruno-Alumn/AutoHotspot?style=flat-square&color=155FE6&label=release" alt="Latest release"></a>
<img src="https://img.shields.io/badge/Android-12%2B-1f2937?style=flat-square&logo=android&logoColor=white" alt="Android 12 or later">
<img src="https://img.shields.io/badge/macOS-12%2B-1f2937?style=flat-square&logo=apple&logoColor=white" alt="macOS 12 or later companion">
<a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-2774c8?style=flat-square" alt="GPL-3.0 license"></a>

[Features](#features) · [Install](#install) · [Using AutoHotspot](#using-autohotspot) · [Troubleshooting](#troubleshooting) · [Privacy](#privacy) · [Contribute](#contribute)

</div>

---

AutoHotspot lets one Android phone wake and turn off another phone's hotspot
over a direct Bluetooth link. Tap **Connect** from your Quick Settings tile,
home screen widget or the app, and the phone in your bag turns on its hotspot
and reports its battery, signal and remaining mobile data back to you. It works
between different brands with no root, no cloud relay and no carrier add-on.

<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/media/home-dark.png">
    <img src="docs/media/home-light.png" width="340" alt="AutoHotspot on a receiver phone: two paired hotspot phones (Galaxy S24 Ultra at 81% battery with 64.2 GB left and Galaxy Z Flip5 at 54% battery with 18.6 GB left), each with a data gauge and Connect button, above a docked Connect best phone button.">
  </picture>
</div>

## Features

**Targeted hotspot control**

- Wakes one specific paired phone over Bluetooth RFCOMM so waking one phone never wakes another.
- **Connect best phone** polls all paired phones in parallel and wakes the strongest mix of data, battery and signal.
- Turns the hotspot off on a timer or when you join a saved Wi-Fi network, from the app, tile, widget or Mac menu bar.

**Live battery, signal and data balance**

- Tracks prepaid and monthly cellular and tethered usage locally via Usage Access, with a 7-day burn chart.
- Reports remaining GB, renewal countdown, 5G or LTE signal bars, battery and live **Home Wi-Fi** or **Tailscale** route chips.
- Enforces configurable battery and data guardrails on the host and alerts you with a one-tap switch when active data runs low.

**Extras over the same direct link**

- Rings a paired phone at full alarm volume over Bluetooth, even when muted, to find it in a bag or couch.
- Supports optional Vodafone ES renewal SMS sync, login-code forwarding and battery charge or low-level alerts.
- Tracks live session traffic and warns when Android treats a phone hotspot as unmetered Wi-Fi.

**Calls and texts from your other phone**

- Optional and off by default: answer, answer on speaker, decline, or decline with customizable **Quick replies** on incoming calls.
- Read incoming texts, reply inline, or compose brand-new messages via **Send text** from the host phone's SIM.
- Falls back from Bluetooth to AES-256-GCM over Wi-Fi or Tailscale, with **Test link**, **Send test alert** and memory-only **Recent activity**.

## Install

1. Download `AutoHotspot-v<version>.apk` from the
   [latest release](https://github.com/Bruno-Alumn/AutoHotspot/releases/latest)
   on each Android phone.
2. Open the APK and allow your browser or file manager to install apps when Android asks.
3. Open **AutoHotspot**, pick **Sender**, **Receiver** or **Both**, and grant **Nearby devices** when prompted.

AutoHotspot runs on Android 12 or later, requires no root, and checks GitHub Releases for updates inside the app.

> **A note about signing:** Releases are signed with a consistent private release key (APK signature schemes v1, v2 and v3), so updates install in place without clearing your settings or permissions. On Android 13 or later, Android may block **Usage Access** or **SMS** for sideloaded apps until you open **App info › ⋮ › Allow restricted settings** once.

## Using AutoHotspot

1. **Pair the phones in Android Bluetooth settings.** Both phones need AutoHotspot installed, and each phone only talks to devices you pair and add.
2. **Set up the hotspot phone.** Open **AutoHotspot**, choose **Sender** (or **Both**), turn on **Remote wake**, and follow **Settings › Sharing › Samsung Routine** so the phone toggles its hotspot when it receives a trigger notification. On Samsung phones this takes one Mode & Routine; other brands can trigger on the same notification through MacroDroid or Tasker.
3. **Add the phone on your Receiver.** Open **AutoHotspot**, choose **Receiver** (or **Both**), tap **Add phone**, pick the paired host, and tap **Connect**.

| Action | What it does |
|:--|:--|
| Tap **Connect** on a phone card | Wakes that phone's hotspot over Bluetooth and watches for Wi-Fi to join |
| Tap **Connect best phone** | Polls all paired phones and wakes the highest-scoring one |
| Tap the **Auto Hotspot** Quick Settings tile | Opens the phone picker, or wakes the best phone directly if set in **Settings › Connecting** |
| Tap **⋮** on a phone card | Turn off the hotspot, set a turn-off timer, ring the phone, **Send text**, edit details or remove it |
| Turn on **Settings › Calls & texts › Share calls & texts** on both phones | Shows the Sender's calls and texts on the Receiver, with answer, **Quick replies**, inline reply and **Send text** |
| Open **Settings › Calls & texts** diagnostics | Run **Test link** per phone, send a 1-tap **Send test alert**, or inspect memory-only **Recent activity** |
| Tap **Settings** in the top bar | Switch roles, tune limits and alerts, manage Vodafone SMS sync, permissions and updates |

Everything beyond daily connecting lives in **Settings** so the home screen stays focused on your phones.

### Mac menu bar companion

A native Swift menu bar app ([`mac-companion/`](mac-companion/README.md)) runs on macOS 12 or later (Apple Silicon and Intel). It checks battery, 5G/LTE signal and remaining GB, runs **Connect Best Phone**, rings phones, schedules turn-off timers, tests encrypted Wi-Fi/Tailscale links, offers an optional live menu-bar readout, supports **Launch at Login** and checks GitHub Releases for updates.

Download `AutoHotspotBar-macos-v<version>.zip` from the [latest release](https://github.com/Bruno-Alumn/AutoHotspot/releases/latest), or build from source:

```sh
cd mac-companion && ./build.sh && open build/AutoHotspotBar.app
```

## Troubleshooting

<details>
<summary><strong>The wake command succeeds, but the hotspot does not turn on</strong></summary>

Open **Settings › Sharing › Samsung Routine** on the hotspot phone and check that the routine matches the notification text from **AutoHotspot** exactly. Also check **Settings › Access › Background battery use** so Android does not pause the listener while the screen is off.
</details>

<details>
<summary><strong>"Usage Access" or "SMS" switch is greyed out in Android Settings</strong></summary>

Android 13 and later restrict sensitive permissions for apps installed outside a store. Open Android **Settings › Apps › AutoHotspot**, tap **⋮** in the top right, tap **Allow restricted settings**, then return to **Settings › Access** in AutoHotspot.
</details>

<details>
<summary><strong>The phone wakes the hotspot, but does not join Wi-Fi automatically</strong></summary>

Join the hotspot Wi-Fi network manually once on the receiving phone and make sure **Auto-reconnect** is enabled for that network in Android Wi-Fi settings. Android only hands off automatically to saved networks.
</details>

<details>
<summary><strong>A paired phone does not appear in the list</strong></summary>

Make sure both phones are paired in Android Bluetooth settings, Bluetooth is turned on, and **Nearby devices** is allowed in **Settings › Access**.
</details>

<details>
<summary><strong>Calls or texts only arrive when the phones are close</strong></summary>

Open **Settings › Calls & texts › Wi-Fi / Tailscale link** while the phones are close, tap **Sync now over Bluetooth**, then tap **Test link** to check latency, key status and clock alignment. Away from home, both phones need Tailscale connected and clocks within two minutes of each other. Use **Settings › Calls & texts › Send test alert** to verify delivery end to end.
</details>

<details>
<summary><strong>Nothing from the Sender shows up on the other phone</strong></summary>

After the first sync, open **Settings** on the Sender and answer **Share with…?** for that phone. Until you do, it gets no calls, texts or codes.
</details>

## Privacy

AutoHotspot has no accounts, analytics or telemetry, and never sends your
device names, balances, battery readings, calls or SMS messages to anyone but
your own phones. Links run directly between phones you pair, and SMS parsing
for Vodafone alerts and login codes happens only on-device when you turn those
switches on.

When Bluetooth is out of range, phones that have synced talk over your Wi-Fi or
Tailscale on TCP port 47831. Every message is sealed with AES-256-GCM, using a
key the two phones agree on over their Bluetooth bond, and anything else is
dropped unanswered. While it listens, the app announces an unnamed
`_autohotspot._tcp` service on the local network so your phones can find each
other.

With **Share calls & texts** or login codes on, a Sender shares only with phones
you added on it or said yes to: when another phone syncs, **Settings** asks
first. Change your mind for one phone in **Wi-Fi / Tailscale link**. Forgetting a
phone there or unpairing it in Android's Bluetooth settings deletes its key.
**Recent activity** keeps at most 10 events (route and outcome only, never
message bodies or phone numbers) in memory and clears when the app restarts.
Android cloud backup and device-to-device transfer are disabled
(`allowBackup="false"` and `data_extraction_rules.xml`) so keys never leave the
device.

The only internet service AutoHotspot contacts is `api.github.com` and
`github.com`, when you check for or download an app update from this repository.

### Permissions

| Permission | Why it's needed |
|:--|:--|
| **Nearby devices** (`BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`) | Finds paired phones and opens the direct Bluetooth link to send hotspot, status, ring and login-code commands. Marked `neverForLocation`. |
| **Background listener** (`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`) | Keeps the host Bluetooth and encrypted TCP listener running reliably in the background when **Remote wake**, login codes or **Share calls & texts** is on. |
| **Notifications** (`POST_NOTIFICATIONS`) | Keeps the host listener alive on the hotspot phone, triggers the hotspot Routine, and shows low-battery, switch, ring and login-code alerts. |
| **Wi-Fi & network state** (`ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `ACCESS_NETWORK_STATE`) | Checks whether your phone joined Wi-Fi after waking a hotspot, detects unmetered Wi-Fi, and turns off the hotspot when you join another network. |
| **Usage Access** (`PACKAGE_USAGE_STATS`, optional) | Reads cellular and tethered mobile data counters on the hotspot phone to calculate remaining GB and the 7-day burn chart. |
| **Basic phone state** (`READ_BASIC_PHONE_STATE`, optional) | Reads the cellular network type (5G or LTE) and signal bar count on the hotspot phone. |
| **SMS** (`RECEIVE_SMS`, `SEND_SMS`, optional) | Off by default. Reads incoming SMS on the hotspot phone only when you enable Vodafone balance sync, login codes or **Share calls & texts**, and sends inline replies, **Quick replies** and **Send text** messages from another phone. Message bodies are never stored or logged. |
| **Phone, call log & contacts** (`READ_PHONE_STATE`, `READ_CALL_LOG`, `ANSWER_PHONE_CALLS`, `READ_CONTACTS`, optional) | Asked only on a Sender with **Share calls & texts** on. Notices a ringing call and its number, answers or declines it on request, and shows the contact's name. After a call it checks whether Android logged it as missed or rejected; nothing else in your call history is read. |
| **Audio settings** (`MODIFY_AUDIO_SETTINGS`) | Switches the speaker on when you answer remotely with **Speaker**. |
| **Local discovery** (`CHANGE_WIFI_MULTICAST_STATE`) | Lets your phones find each other on the same Wi-Fi. |
| **Internet & install packages** (`INTERNET`, `REQUEST_INSTALL_PACKAGES`) | Checks GitHub Releases for newer versions and lets you install a downloaded APK update inside the app. |
| **Run at startup** (`RECEIVE_BOOT_COMPLETED`) | Restarts the listener after a reboot when **Remote wake**, login codes or **Share calls & texts** is on. |

## Contribute

- **Found something broken?** [Open an issue](https://github.com/Bruno-Alumn/AutoHotspot/issues/new) with your phone models, Android versions and what happened.
- **Want to help?** Fork the repository, run the unit tests, and open a pull request against `main`. Say what you changed and what you tested on real phones.

Much of AutoHotspot was built with AI coding agents, then compiled, tested and
exercised on real hardware before merging.

<details>
<summary><strong>Build from source</strong></summary>
<br>

Requires JDK 17 and the Android SDK (compileSdk 36, minSdk 31, targetSdk 35).

```sh
git clone https://github.com/Bruno-Alumn/AutoHotspot.git
cd AutoHotspot
./gradlew testDebugUnitTest assembleDebug
```

For a signed release APK, create a local `keystore.properties` (gitignored) with
`storeFile`, `storePassword`, `keyAlias` and `keyPassword`, then run
`./gradlew assembleRelease`.

To build the Mac companion on macOS 12 or later with Xcode Command Line Tools:

```sh
cd mac-companion && ./build.sh
```

</details>

<details>
<summary><strong>Architecture</strong></summary>
<br>

```
   Receiver phone / Mac                     Sender phone (SIM)
   ┌────────────────────────┐               ┌──────────────────────────────┐
   │ AutoHotspot (Client)   │  BT RFCOMM    │ HotspotHostService           │
   │  Home / QS Tile        │◄─────────────►│  HOTSPOT_ON / OFF / WIFI_SYNC│
   │  Widget / Smart Pick   │  or AES-GCM   │  STATUS (GB, 5G/LTE, bat)    │
   │  Calls / Texts / Codes │  TCP :47831   │  RING / OTP / CALL_* / SMS_* │
   │  Send text / Test alert│               │  RELAY_TEST                  │
   └────────────────────────┘               └──────────────┬───────────────┘
                                                           │ notification
                                                           ▼
                                               Samsung Modes & Routines
                                                  (toggles Mobile Hotspot)
```

Because Android blocks third-party apps from toggling system tethering directly
without root, the host posts a targeted local notification when it receives
`HOTSPOT_ON` or `HOTSPOT_OFF`. A Samsung Mode & Routine (or equivalent
automation rule) watches for that notification and toggles the system hotspot.
Each RFCOMM socket connects directly to one bonded Bluetooth MAC address using
UUID `e9d4f2a0-7b1c-4a3e-9f5d-2c8b1e4a6d90`.

Both links feed one command handler. Over TCP each line is
`AHW1:<base64(iv | ciphertext | tag)>`, holding a JSON envelope with an id, a
timestamp and the sender. Frames more than two minutes off or seen before are
dropped, and events carry their own id so a text sent over both links is
handled once. Asking again at a phone's other address gets a new envelope id but
keeps an optional request id, so a lost reply doesn't ring or wake it twice;
versions without it ignore it.

</details>

<details>
<summary><strong>Project documentation</strong></summary>
<br>

| Document | Contents |
|:--|:--|
| [Changelog](CHANGELOG.md) | What changed in each release |
| [Mac companion](mac-companion/README.md) | Building and pairing the macOS menu bar app |

</details>

---

**GPL-3.0:** © 2026 Bruno-Alumn. See [LICENSE](LICENSE).

<sub>More apps by Bruno-Alumn: [SolStream](https://github.com/Bruno-Alumn/SolStream) · [Tuckaway](https://github.com/Bruno-Alumn/Tuckaway) · [ThockBox](https://github.com/Bruno-Alumn/ThockBox) · [Rinsewrite](https://github.com/Bruno-Alumn/Rinsewrite) · [TailClip](https://github.com/Bruno-Alumn/TailClip)</sub>
