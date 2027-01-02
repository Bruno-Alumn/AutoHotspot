// SPDX-License-Identifier: GPL-3.0-only
import Foundation

private let now: Int64 = 1_800_000_000_000
private let hour: Int64 = 3_600_000

/// A STATUS line exactly as the Android app's HotspotProtocol.formatStatusResponse writes it.
private let fullStatus = "STATUS:{\"host\":\"Galaxy S24 Ultra\",\"plan\":true,\"usage\":true,"
    + "\"remGb\":42.35,\"totGb\":150,\"days\":12,\"bat\":81,\"chg\":true,\"cyc\":30,"
    + "\"net\":\"5G\",\"sig\":3}"

private func status(_ fields: String) -> HostStatus? {
    HostStatus(response: "STATUS:{\(fields)}", nowMs: now)
}

func protocolTests() {
    suite("HotspotProtocol")

    test("parses every field of a v1.9 status") {
        let s = try unwrap(HostStatus(response: fullStatus, nowMs: now))
        expectEqual(s.hostName, "Galaxy S24 Ultra")
        expect(s.planEnabled && s.usageAccessGranted && s.hasLivePlanData)
        expectEqual(s.remainingGb, 42.35)
        expectEqual(s.totalGb, 150)
        expectEqual(s.daysLeft, 12)
        expectEqual(s.batteryPct, 81)
        expect(s.charging)
        expectEqual(s.cycleDays, 30)
        expectEqual(s.netType, "5G")
        expectEqual(s.signalBars, 3)
        expect(!s.needsKey)
        expectEqual(s.updatedAtMs, now)
    }

    test("net, sig and cyc are optional, as phones before v1.7 don't send them") {
        let s = try unwrap(status(
            "\"host\":\"Flip\",\"plan\":false,\"usage\":false,\"remGb\":0,\"totGb\":0,"
                + "\"days\":0,\"bat\":55,\"chg\":false"))
        expectEqual(s.netType, "")
        expectEqual(s.signalBars, -1)
        expectEqual(s.cycleDays, 28)
        expect(!s.hasPlan && !s.hasLivePlanData && !s.charging)
    }

    test("net is trimmed and each network generation comes through as sent") {
        expectEqual(status("\"net\":\" LTE \"")?.netType, "LTE")
        for net in ["5G", "LTE", "3G", "2G"] { expectEqual(status("\"net\":\"\(net)\"")?.netType, net) }
        expectEqual(status("\"net\":\"\"")?.netType, "")
    }

    test("sig is clamped to 0...4 and anything negative means unknown") {
        for (sent, bars) in [(0, 0), (1, 1), (4, 4), (5, 4), (99, 4), (-1, -1), (-7, -1)] {
            expectEqual(status("\"sig\":\(sent)")?.signalBars, bars, "sig \(sent)")
        }
        expectEqual(HostStatus.clampBars(2), 2)
    }

    test("cyc falls back to 28 days unless it is positive") {
        expectEqual(status("\"cyc\":30")?.cycleDays, 30)
        expectEqual(status("\"cyc\":1")?.cycleDays, 1)
        expectEqual(status("\"cyc\":0")?.cycleDays, 28)
        expectEqual(status("\"cyc\":-5")?.cycleDays, 28)
        expectEqual(status("\"bat\":50")?.cycleDays, 28)
    }

    test("an empty status gets the same defaults as on Android") {
        let s = try unwrap(status(""))
        expectEqual(s.hostName, "")
        expectEqual(s.batteryPct, -1)
        expectEqual(s.daysLeft, 0)
        expect(!s.planEnabled && !s.usageAccessGranted && !s.charging && !s.needsKey)
    }

    test("negative amounts are floored at zero") {
        let s = try unwrap(status("\"remGb\":-3.5,\"totGb\":-1,\"days\":-4"))
        expectEqual(s.remainingGb, 0)
        expectEqual(s.totalGb, 0)
        expectEqual(s.daysLeft, 0)
    }

    test("values of the wrong kind are read as org.json reads them") {
        // optBoolean takes true/false and their spellings, never a number.
        expectEqual(status("\"plan\":1,\"chg\":0")?.planEnabled, false)
        expectEqual(status("\"plan\":\"true\"")?.planEnabled, true)
        expectEqual(status("\"chg\":\"TRUE\"")?.charging, true)
        // optInt and optDouble take numbers written as text, and cut fractions off.
        expectEqual(status("\"bat\":\"81\"")?.batteryPct, 81)
        expectEqual(status("\"days\":12.9")?.daysLeft, 12)
        expectEqual(status("\"remGb\":\"4.5\"")?.remainingGb, 4.5)
        expectEqual(status("\"bat\":true")?.batteryPct, -1)
        expectEqual(status("\"sig\":\"x\"")?.signalBars, -1)
        expectEqual(status("\"net\":5")?.netType, "5")
        expectEqual(status("\"host\":true")?.hostName, "true")
        expectEqual(status("\"host\":false")?.hostName, "false")
        // Non-finite numbers in strings or direct init never poison status or formatting.
        let bad = try unwrap(status("\"plan\":true,\"usage\":true,\"remGb\":\"NaN\",\"totGb\":\"Infinity\""))
        expectEqual(bad.remainingGb, 0)
        expectEqual(bad.totalGb, 0)
        let direct = HostStatus(planEnabled: true, usageAccessGranted: true, remainingGb: .nan,
                                totalGb: .infinity, daysLeft: 5, batteryPct: 50, charging: false,
                                updatedAtMs: now)
        expectEqual(direct.remainingGb, 0)
        expectEqual(direct.totalGb, 0)
        expectEqual(PhoneText.gb(.nan), "0.0")
        expectEqual(PhoneText.gb(.infinity), "0.0")
    }

    test("Android's escaped slashes and non-ASCII names survive") {
        expectEqual(status("\"host\":\"Bruno\\/Flip \\u00d1 📱\"")?.hostName, "Bruno/Flip Ñ 📱")
    }

    test("nokey asks for a new key exchange") {
        let s = try unwrap(HostStatus(response: String(fullStatus.dropLast()) + ",\"nokey\":true}",
                                      nowMs: now))
        expect(s.needsKey)
        expectEqual(s.signalBars, 3)
        expectEqual(status("\"nokey\":false")?.needsKey, false)
    }

    test("surrounding whitespace is ignored, anything else isn't a status") {
        expectEqual(HostStatus(response: "  \(fullStatus)\r\n", nowMs: now)?.batteryPct, 81)
        expectEqual(HostStatus(response: "STATUS: {\"bat\":7} ", nowMs: now)?.batteryPct, 7)
        for line in ["", "STATUS:", "STATUS:[]", "STATUS:{", "STATUS:42", "PONG:Flip",
                     "status:{}", "ERR:HOST_DISABLED", "{\"bat\":7}"] {
            expectNil(HostStatus(response: line, nowMs: now), line)
        }
    }

    test("commands have Android's wire names") {
        expectEqual(HotspotCommand.on.rawValue, "HOTSPOT_ON")
        expectEqual(HotspotCommand.off.rawValue, "HOTSPOT_OFF")
        expectEqual(HotspotCommand.ping.rawValue, "PING")
        expectEqual(HotspotCommand.status.rawValue, "STATUS")
        expectEqual(HotspotCommand.ring.rawValue, "RING")
        expectEqual(HotspotService.uuid.uuidString.lowercased(),
                    "e9d4f2a0-7b1c-4a3e-9f5d-2c8b1e4a6d90")
    }

    test("each command accepts only its own answer") {
        expect(HotspotCommand.on.isSuccess("OK:HOTSPOT_ON"))
        expect(HotspotCommand.on.isSuccess(" OK:HOTSPOT_ON\n"))
        expect(!HotspotCommand.on.isSuccess("OK:HOTSPOT_OFF"))
        expect(HotspotCommand.off.isSuccess("OK:HOTSPOT_OFF"))
        expect(HotspotCommand.ring.isSuccess("OK:RING"))
        expect(!HotspotCommand.ring.isSuccess("OK:HOTSPOT_ON"))
        expect(HotspotCommand.ping.isSuccess("PONG:Bruno's Z Flip5"))
        expect(HotspotCommand.status.isSuccess(fullStatus))
        for command in [HotspotCommand.on, .off, .ring, .ping, .status] {
            expect(!command.isSuccess("ERR:UNKNOWN_COMMAND"))
            expect(!command.isSuccess(""))
        }
    }

    test("refusals are put in words") {
        expectEqual(HotspotRefusal.describe("ERR:LOW_BATTERY:12%", phoneName: "Flip"),
                    "Flip kept its hotspot off: battery is at 12%.")
        expectEqual(HotspotRefusal.describe("ERR:LOW_DATA:0.8GB\n", phoneName: "Flip"),
                    "Flip kept its hotspot off: only 0.8 GB left.")
        expectEqual(HotspotRefusal.describe("ERR:HOST_DISABLED", phoneName: "Flip"),
                    "Remote wake is off on Flip. Turn it on in AutoHotspot there.")
        expectNil(HotspotRefusal.describe("ERR:UNKNOWN_COMMAND", phoneName: "Flip"))
        expectNil(HotspotRefusal.describe("OK:HOTSPOT_ON", phoneName: "Flip"))
    }

    test("days left count down as a status ages") {
        let s = HostStatus(planEnabled: true, usageAccessGranted: true, remainingGb: 40,
                           totalGb: 150, daysLeft: 3, batteryPct: 80, charging: false,
                           updatedAtMs: now)
        expectEqual(s.adjustedDaysLeft(nowMs: now), 3)
        expectEqual(s.adjustedDaysLeft(nowMs: now + 23 * hour), 3)
        expectEqual(s.adjustedDaysLeft(nowMs: now + 25 * hour), 2)
        expectEqual(s.adjustedDaysLeft(nowMs: now + 90 * 24 * hour), 0)
        expectEqual(s.adjustedDaysLeft(nowMs: now - hour), 3)
        expect(!s.hasRenewedSince(nowMs: now + 2 * 24 * hour))
        expect(s.hasRenewedSince(nowMs: now + 3 * 24 * hour))
    }

    test("daily headroom is the GB left spread over the days left") {
        let s = try unwrap(HostStatus(response: fullStatus, nowMs: now))
        expectEqual(s.dailyHeadroomGb(nowMs: now), 42.35 / 12)
        // Six days later half the days are gone, so each remaining day gets twice as much.
        expectEqual(s.dailyHeadroomGb(nowMs: now + 6 * 24 * hour), 42.35 / 6)
        // On the last day, and past it, it is everything that is left.
        expectEqual(s.dailyHeadroomGb(nowMs: now + 40 * 24 * hour), 42.35)
        // A number from a manual sync is not measured, so it promises nothing per day.
        expectNil(status("\"plan\":true,\"usage\":false,\"remGb\":40,\"totGb\":150,\"days\":4")?
            .dailyHeadroomGb(nowMs: now))
        expectNil(status("\"bat\":50")?.dailyHeadroomGb(nowMs: now))
    }

    test("hotspotOnAgeMs parses optional onAge and ignores negative or missing values") {
        expectNil(status("\"bat\":80")?.hotspotOnAgeMs)
        expectNil(status("\"bat\":80,\"onAge\":-1")?.hotspotOnAgeMs)
        expectEqual(status("\"bat\":80,\"onAge\":0")?.hotspotOnAgeMs, 0)
        expectEqual(status("\"bat\":80,\"onAge\":45000")?.hotspotOnAgeMs, 45_000)
    }
}

func wordingTests() {
    suite("Wording")

    test("the data line shows GB left, daily headroom and the cycle") {
        let s = try unwrap(HostStatus(response: fullStatus, nowMs: now))
        expectEqual(PhoneText.data(s, fresh: true, nowMs: now),
                    "42.4 GB left · 3.5 GB/day · 12 of 30 days left")
        expectEqual(PhoneText.data(try unwrap(status(
            "\"plan\":true,\"usage\":true,\"remGb\":150,\"totGb\":150,\"days\":1,\"cyc\":28")),
            fresh: true, nowMs: now), "150 GB left · 150 GB/day · 1 of 28 days left")
        // More days left than the cycle is long: the cycle length is wrong, so leave it out.
        expectEqual(PhoneText.data(try unwrap(status(
            "\"plan\":true,\"usage\":true,\"remGb\":10,\"totGb\":20,\"days\":40,\"cyc\":28")),
            fresh: true, nowMs: now), "10.0 GB left · 0.2 GB/day · 40 days left")
    }

    test("the data line says so when there is nothing measured to show") {
        expectEqual(PhoneText.data(try unwrap(status("\"bat\":50")), fresh: true, nowMs: now),
                    "No data plan set on the phone")
        let synced = try unwrap(status(
            "\"plan\":true,\"usage\":false,\"remGb\":140,\"totGb\":150,\"days\":5"))
        expectEqual(PhoneText.data(synced, fresh: true, nowMs: now), "140 GB at last sync")
        let old = try unwrap(HostStatus(response: fullStatus, nowMs: now - 13 * 24 * hour))
        expectEqual(PhoneText.data(old, fresh: false, nowMs: now), "Plan renewed since last update")
    }

    test("low and almost-used-up data stand out") {
        func tone(_ gb: Double, of total: Double, usage: Bool = true) -> PhoneText.Tone {
            PhoneText.dataTone(HostStatus(planEnabled: true, usageAccessGranted: usage,
                                          remainingGb: gb, totalGb: total, daysLeft: 10,
                                          batteryPct: 50, charging: false, updatedAtMs: now),
                               fresh: true, nowMs: now)
        }
        expectEqual(tone(100, of: 150), .normal)
        expectEqual(tone(32, of: 150), .low)
        expectEqual(tone(11, of: 150), .critical)
        expectEqual(tone(0.9, of: 2), .critical)
        expectEqual(tone(0.9, of: 2, usage: false), .normal)
    }

    test("signal, battery and amounts read as on the phones") {
        let s = try unwrap(HostStatus(response: fullStatus, nowMs: now))
        expectEqual(PhoneText.signal(s), "5G · 3/4")
        expectEqual(PhoneText.signal(try unwrap(status("\"sig\":2"))), "2/4 bars")
        expectEqual(PhoneText.signal(try unwrap(status("\"net\":\"LTE\""))), "LTE")
        expectEqual(PhoneText.signal(try unwrap(status(""))), "")
        expectEqual([4, 3, 2, 1, 0, -1].map(PhoneText.signalQuality),
                    ["Strong", "Strong", "Fair", "Weak", "Weak", ""])
        expectEqual(PhoneText.battery(s), "81% battery, charging")
        expectEqual(PhoneText.battery(try unwrap(status(""))), "")
        expectEqual([0, 0.04, 48.25, 99.94, 99.95, 150].map(PhoneText.gb),
                    ["0.0", "0.0", "48.2", "99.9", "100", "150"])
        expectEqual(PhoneText.summary(s, fresh: true, nowMs: now),
                    "42.4 GB left · 3.5 GB/day · 12 of 30 days left · 81% battery, charging · 5G · 3/4")
        expectEqual(PhoneText.spokenSignal(s), "5G, 3 of 4 bars")
        expectEqual(PhoneText.spokenSignal(try unwrap(status("\"sig\":2"))), "2 of 4 bars")
        expectEqual(PhoneText.spokenSignal(try unwrap(status("\"net\":\"LTE\""))), "LTE")
        expectEqual(PhoneText.spokenSignal(try unwrap(status(""))), "")
        expectEqual(PhoneText.spokenSummary(s, fresh: true, nowMs: now),
                    "42.4 GB left · 3.5 GB/day · 12 of 30 days left, 81% battery, charging, 5G, 3 of 4 bars")
    }

    test("ages and names are shortened the same way as on Android") {
        expectEqual([0, 59_999, 60_000, 59 * 60_000, hour, 23 * hour, 24 * hour, 72 * hour, -5]
            .map(PhoneText.ago), ["just now", "just now", "1m ago", "59m ago", "1h ago", "23h ago",
                                  "1d ago", "3d ago", "just now"])
        expectEqual(PhoneText.compactName("Galaxy Z Flip5"), "Z Flip5")
        expectEqual(PhoneText.compactName(" galaxy S24 Ultra "), "S24 Ultra")
        expectEqual(PhoneText.compactName("Galaxy "), "Galaxy")
        expectEqual(PhoneText.compactName("Find N5"), "Find N5")
    }

    test("routes are named Bluetooth, Wi-Fi and Tailscale") {
        expectEqual(Route.bluetooth.badge, "Bluetooth")
        expectEqual(Route.lan.badge, "Wi-Fi")
        expectEqual(Route.tailscale.badge, "Tailscale")
        expectNil(Route.none.badge)
        expect(Route.lan.isWifi && Route.tailscale.isWifi)
        expect(!Route.bluetooth.isWifi && !Route.none.isWifi)
    }

    test("a turn-off timer counts down in whole minutes") {
        expectEqual(OffTimer.presetMinutes, [30, 60])
        expectEqual([30 * 60_000, 29 * 60_000 + 31_000, 29 * 60_000 + 29_000, 60 * 60_000,
                     65 * 60_000, 59_999, 0, -1].map { OffTimer.short(remainingMs: $0) },
                    ["30m", "30m", "29m", "1h", "1h 5m", "<1m", "", ""])
        expectEqual(OffTimer.remainingMs(fireAtMs: now + 5, nowMs: now), 5)
        expectEqual(OffTimer.remainingMs(fireAtMs: now - 5, nowMs: now), 0)
        expectEqual(OffTimer.activeShort(remainingMs: 0), "<1m")
        expectEqual(OffTimer.activeShort(remainingMs: 30_000), "<1m")
        expectEqual(OffTimer.activeShort(remainingMs: 90_000), "2m")
        expectEqual([0, 59_999, 60_000, 24 * 60_000, 60 * 60_000, 61 * 60_000, 125 * 60_000]
                        .map { OffTimer.spoken(remainingMs: $0) },
                    ["less than a minute", "less than a minute", "1 minute", "24 minutes",
                     "1 hour", "1 hour 1 minute", "2 hours 5 minutes"])
    }

    test("a timer missed by five minutes or more is dropped after a relaunch") {
        expectEqual(OffTimer.restoreDelayMs(fireAtMs: now + 90_000, nowMs: now), 90_000)
        expectEqual(OffTimer.restoreDelayMs(fireAtMs: now - 60_000, nowMs: now), 0)
        expectEqual(OffTimer.restoreDelayMs(fireAtMs: now - 299_999, nowMs: now), 0)
        expectNil(OffTimer.restoreDelayMs(fireAtMs: now - 300_000, nowMs: now))
        // A timer accepted at 4m58s overdue and delayed 5s to let radios settle is not dropped at 5m03s.
        expectEqual(OffTimer.restoreDelayMs(fireAtMs: now - 303_000, nowMs: now, graceMs: 10_000), 0)
        expectNil(OffTimer.restoreDelayMs(fireAtMs: now - 310_000, nowMs: now, graceMs: 10_000))
    }

    // The cases of the Android app's WifiLinkTestTest.java.

    func probe(_ outcome: WifiTransport.Probe.Outcome, _ payload: String = "", ip: String = "",
               ms: Int = 0, ahead: Int64 = 0) -> WifiTransport.Probe {
        WifiTransport.Probe(outcome: outcome, payload: payload, remoteIp: ip, roundTripMs: ms,
                            clockAheadMs: ahead)
    }

    test("a link test says which link answered and how fast") {
        expect(PhoneText.linkTest(probe(.answered, "PONG:S24", ip: "100.101.1.2", ms: 42))
            == (true, "Reachable via Tailscale · 42 ms"))
        expect(PhoneText.linkTest(probe(.answered, "PONG:S24", ip: "192.168.1.20", ms: 8))
            == (true, "Reachable via Wi-Fi · 8 ms"))
        expect(PhoneText.linkTest(probe(.answered, "PONG:S24", ip: "fd7a:115c:a1e0::1", ms: 17))
            == (true, "Reachable via Tailscale · 17 ms"))
        // A phone that isn't sharing its hotspot turns the PING down, over a link that works.
        expect(PhoneText.linkTest(probe(.answered, "ERR:HOST_DISABLED", ip: "192.168.1.20", ms: 12))
            == (true, "Reachable via Wi-Fi · 12 ms"))
    }

    test("a link test tells a wrong key, no connection and a wrong clock apart") {
        expect(PhoneText.linkTest(probe(.noAnswer, ip: "192.168.1.20"))
            == (false, "Key mismatch — sync over Bluetooth"))
        expect(PhoneText.linkTest(probe(.unreachable))
            == (false, "Unreachable — check Wi-Fi or Tailscale on the phone and this Mac"))
        let ahead = PhoneText.linkTest(probe(.clockSkew, WifiTransport.clockSkewReply,
                                             ip: "192.168.1.20", ms: 9, ahead: 5 * 60_000 + 2_000))
        expect(ahead == (false, "Clock skew — the clocks are 5 min apart. "
            + "Set the phone and this Mac to automatic time."), ahead.text)
        let behind = PhoneText.linkTest(probe(.clockSkew, WifiTransport.clockSkewReply,
                                              ip: "192.168.1.20", ms: 9, ahead: -5 * 60_000))
        expectEqual(behind.text, ahead.text, "ahead or behind reads the same")
    }

    test("a link test that can't go out says what is missing") {
        expect(PhoneText.linkTest(nil, synced: false)
            == (false, "Not synced yet — sync over Bluetooth"))
        expect(PhoneText.linkTest(nil, synced: true) == (false,
            "No address yet — sync while the phone and this Mac are on Wi-Fi or Tailscale"))
    }

    test("latency and time spans are rounded as on Android") {
        expectEqual(PhoneText.latency(ms: 0), "<1 ms")
        expectEqual(PhoneText.latency(ms: 1), "1 ms")
        expectEqual(PhoneText.latency(ms: 999), "999 ms")
        expectEqual(PhoneText.latency(ms: 3_840), "3840 ms")
        expectEqual(PhoneText.latency(ms: 12_400), "12 s")
        expectEqual(PhoneText.latency(ms: -5), "<1 ms")
        expectEqual(PhoneText.span(ms: 10_000), "under a minute")
        expectEqual(PhoneText.span(ms: 125_000), "2 min")
        expectEqual(PhoneText.span(ms: 89 * 60_000), "89 min")
        expectEqual(PhoneText.span(ms: 100 * 60_000), "2 h")
        expectEqual(PhoneText.span(ms: 47 * 3_600_000), "47 h")
        expectEqual(PhoneText.span(ms: 72 * 3_600_000), "3 days")
        expectEqual(PhoneText.span(ms: 365 * 24 * 3_600_000), "365 days")
    }
}
