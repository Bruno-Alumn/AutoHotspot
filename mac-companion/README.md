# AutoHotspot for Mac

A menu-bar app for the phones you share a hotspot from. It shows each phone's remaining data, mobile signal and battery, wakes the best one with a single click, and turns hotspots off again, over Bluetooth when the phone is near and over an encrypted Wi-Fi or Tailscale link when it isn't.

```bash
cd mac-companion
./build.sh
open build/AutoHotspotBar.app
```

Building needs macOS 12 or later and the Xcode Command Line Tools (`xcode-select --install`). The phones need AutoHotspot 1.9.0 or later for everything below; older versions still answer status, wake and turn-off requests over Bluetooth.

## Setup

1. On the phone, set up AutoHotspot as a host and turn on **Remote wake** (see the [main README](../README.md)).
2. Pair the phone with this Mac in **System Settings › Bluetooth**.
3. Open AutoHotspotBar and allow Bluetooth access. macOS also asks for access to the local network the first time the app looks for a phone on your Wi-Fi.

Paired phones running AutoHotspot appear by themselves. If one doesn't, tick it under **Choose Paired Phones**.

## The menu

Each phone has a header with what it last reported:

```
Galaxy S24 Ultra  [Bluetooth]
▂▄▆█ 5G · 81% ⚡
42.4 GB left · 3.5 GB/day · 12 of 30 days left
```

- The badge says how the phone answered: **Bluetooth** when it is near, **Wi-Fi** on your home network, **Tailscale** from anywhere else.
- The second line is the mobile network (5G, LTE…) with signal bars, and the battery with a bolt while charging. A battery under 20% that isn't charging turns orange.
- The third line is the data plan: GB left, what that allows per day until the plan renews, and where the billing cycle stands. It turns orange when little is left and red under 1 GB.
- Figures from a phone that didn't answer the last check stay, marked with the time they are from.

| Item | What it does |
| --- | --- |
| **Connect Best Phone** (⌘B) | Asks every phone at once and wakes the hotspot of the best one. The line under it (a tooltip before macOS 14.4) says which phone that would be right now, and why. |
| **Wake Hotspot** | Asks this phone to turn its hotspot on. |
| **Turn Off Hotspot** | Turns it off again. |
| **Turn Off In › 30 Minutes / 60 Minutes** | Turns the hotspot off after that time. The countdown shows in the phone's header and next to the menu-bar icon. **Cancel Timer** stops it. |
| **Ring Phone** | Rings the phone at full alarm volume for 15 seconds, even on silent, to find it in a bag or a couch. |
| **Wi-Fi & Tailscale** | The link used when the phone is out of Bluetooth range: its state, **Set Address…**, **Test Link** and **Sync Over Bluetooth**. See below. |
| **Refresh All** (⌘R) | Checks every phone now. |

After a command, the menu-bar icon briefly shows a tick if the phone got the request or a warning if it didn't. Open the menu for details, such as a phone refusing to share because its battery or data is low.

### How the best phone is chosen

The same way as **Connect best phone** on Android:

1. A phone that answers over Bluetooth right now beats any that doesn't. One that only answers over Wi-Fi or Tailscale isn't next to this Mac, so its hotspot is out of reach.
2. Phones with under 1 GB left, or under 20% battery and not charging, come last.
3. Among the rest, the most GB per day until the plan renews wins, then the fuller battery, then the one that is charging.

Phones that were near at the last check get up to ten seconds to answer; the others three and a half.

### Turn-off timers

The timer runs on this Mac, which sends the turn-off request when it ends, so the Mac has to be able to reach the phone then. Timers survive quitting the app and putting the Mac to sleep: one that ended in the meantime is sent as soon as the app is back, unless that is five minutes late or more, in which case it is dropped rather than sent late.

## Out of Bluetooth range: Wi-Fi and Tailscale

The first time a phone answers over Bluetooth, the Mac and the phone agree on a key for each other. From then on the Mac can reach the phone on TCP port 47831 over your home Wi-Fi, or over [Tailscale](https://tailscale.com) from anywhere, whenever Bluetooth doesn't get through. Bluetooth is always tried first, and a hotspot is only useful nearby, so over this link you mostly check on a phone, ring it or turn its hotspot off.

- **Encrypted.** Every request and reply is sealed with AES-256-GCM under that key, which never leaves the two devices: it is exchanged over the Bluetooth pairing and kept in your login keychain. Anything not sealed with it is dropped unanswered. A request is good once and for two minutes, so recording and replaying one does nothing.
- **Found automatically.** Phones tell the Mac their addresses when they sync, and announce themselves on the local network (Bonjour, `_autohotspot._tcp`), so a new address from the router is picked up without doing anything.
- **Or set by hand.** If the phone isn't found, for example on Tailscale with MagicDNS, enter its name or IP address under **Wi-Fi & Tailscale › Set Address…**. It is tried along with the addresses found automatically.
- **The Mac only asks.** It opens no port and announces nothing on the network.

**Test Link** sends one encrypted request over Wi-Fi or Tailscale, never Bluetooth, and says what it found:

| Result | Meaning |
| --- | --- |
| Reachable via Wi-Fi · 23 ms | The link works. |
| Key mismatch — sync over Bluetooth | Something answers at that address, but not with this phone's key. Bring the phone near and choose **Sync Over Bluetooth**. |
| Clock skew — the clocks are 5 min apart | The phone only accepts requests stamped within two minutes of its own clock. Turn on automatic date and time on both. |
| Unreachable — check Wi-Fi or Tailscale… | No address took a connection. Both need to be on the same Wi-Fi, or both on Tailscale. |
| Not synced yet / No address yet | The phone hasn't been near since the app was set up, or it had no Wi-Fi or Tailscale address when it synced. |

Unticking a phone under **Choose Paired Phones**, or unpairing it in System Settings, deletes its key from this Mac.

## Good to know

- **Wake Hotspot** asks the phone to turn its hotspot on. The Mac doesn't join the Wi-Fi for you, but macOS can do so if you have saved that network with auto-join on.
- A phone with **Share calls & texts** or login codes on asks **Share calls, texts and codes with** this Mac after the first sync. Answer no: the Mac shows none of them, and the link works either way.
- The default build is signed ad hoc, so after a rebuild macOS may ask for Bluetooth access again, and for your password before the app can read its keys from the keychain. To avoid both, build with your own certificate: `CODESIGN_IDENTITY="Apple Development: …" ./build.sh`.
- Nothing leaves your devices: the app talks to your paired phones and to nothing else.

## Tests

```bash
./test.sh
```

Builds and runs the test suite with the Command Line Tools alone, no Xcode needed. It covers:

- reading `STATUS` replies, including the newer `net`, `sig` and `cyc` fields and replies from older phones without them;
- the `AHW1:` AES-256-GCM frames: sealing and opening, a known frame checked byte for byte against Java's `AES/GCM/NoPadding`, tampering, wrong keys, old and replayed frames;
- the key exchange and the addresses a link remembers;
- the scoring behind **Connect Best Phone**, with the cases of the Android app's own tests;
- whole encrypted requests and replies over this machine's loopback address.

When a JDK, the Android SDK and a built Android app (`./gradlew assembleDebug`) are around, the suite also compiles the Android app's own `HotspotProtocol`, `WifiCrypto` and `WifiPeerTransport` and runs the Mac's side against them. Otherwise that part is skipped and says so.

## Source layout

| File | What is in it |
| --- | --- |
| `HotspotProtocol.swift` | Commands, replies and the `STATUS` fields, as in `HotspotProtocol.java` |
| `WifiCrypto.swift` | `AHW1:` frames and the replay guard, as in `WifiCrypto.java` |
| `WifiTransport.swift` | One encrypted request and reply over TCP, and the Bonjour search |
| `WifiLink.swift` | What is kept per phone for the link, and the `WIFI_SYNC` key exchange |
| `BluetoothLink.swift` | The RFCOMM link, one phone at a time |
| `PhoneCourier.swift` | Sends a request over Bluetooth first, then Wi-Fi or Tailscale |
| `SmartPick.swift` | The scoring behind **Connect Best Phone**, as in `SmartHostPicker.java` |
| `PhoneStore.swift`, `Keychain.swift` | Chosen phones, links and timers; keys in the keychain |
| `PhoneText.swift`, `MenuStyle.swift` | Wording, fonts, colours and symbols |
| `MenuController.swift`, `main.swift` | The menu itself |
