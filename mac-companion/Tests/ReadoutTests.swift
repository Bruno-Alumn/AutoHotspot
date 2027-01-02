// SPDX-License-Identifier: GPL-3.0-only
import Foundation

private let now: Int64 = 1_800_000_000_000
private let minute: Int64 = 60_000

private func phone(battery: Int = 81, gb: Double = 64.2, of total: Double = 150,
                   plan: Bool = true, usage: Bool = true, at updatedAt: Int64 = now) -> HostStatus {
    HostStatus(planEnabled: plan, usageAccessGranted: usage, remainingGb: gb, totalGb: total,
               daysLeft: 12, batteryPct: battery, charging: false, updatedAtMs: updatedAt)
}

func readoutTests() {
    suite("Readout in the menu bar")

    test("shows battery and data left in a few characters") {
        expectEqual(BarReadout.text(phone(), nowMs: now), "81% · 64G")
        expectEqual(BarReadout.text(phone(battery: 100, gb: 150), nowMs: now), "100% · 150G")
        expectEqual(BarReadout.text(phone(battery: 5, gb: 0.4), nowMs: now), "5% · 0.4G")
        expectEqual(BarReadout.text(phone(battery: 0, gb: 0), nowMs: now), "0% · 0.0G")
    }

    test("keeps tenths of a GB only under 10 GB") {
        expectEqual(BarReadout.gb(4.24), "4.2G")
        expectEqual(BarReadout.gb(9.94), "9.9G")
        expectEqual(BarReadout.gb(9.96), "10G")
        expectEqual(BarReadout.gb(10), "10G")
        expectEqual(BarReadout.gb(63.6), "64G")
        expectEqual(BarReadout.gb(999.4), "999G")
        expectEqual(BarReadout.gb(-3), "0.0G")
        expectEqual(BarReadout.gb(.nan), "0.0G")
        expectEqual(BarReadout.gb(.infinity), "0.0G")
    }

    test("leaves out what the phone doesn't measure") {
        expectEqual(BarReadout.text(phone(battery: -1), nowMs: now), "64G")
        expectEqual(BarReadout.text(phone(plan: false), nowMs: now), "81%")
        expectEqual(BarReadout.text(phone(of: 0), nowMs: now), "81%")
        // Without usage access the GB are from a manual sync, not a measurement.
        expectEqual(BarReadout.text(phone(usage: false), nowMs: now), "81%")
        expectEqual(BarReadout.text(phone(battery: -1, plan: false), nowMs: now), "")
        expectEqual(BarReadout.text(phone(battery: 250), nowMs: now), "100% · 64G")
    }

    test("is empty without a phone, and for figures that have grown old") {
        expectEqual(BarReadout.text(nil, nowMs: now), "")
        expectEqual(BarReadout.text(phone(at: now - 14 * minute), nowMs: now), "81% · 64G")
        expectEqual(BarReadout.text(phone(at: now - 15 * minute), nowMs: now), "")
        expectEqual(BarReadout.text(phone(at: now - 24 * 60 * minute), nowMs: now), "")
        expectEqual(BarReadout.text(phone(at: 0), nowMs: now), "")
        // One missed check doesn't empty it: three fit into the time figures stay on show.
        expect(Double(BarReadout.maxAgeMs) / 1000 >= 3 * BarReadout.refreshEvery)
    }

    test("only changes length when a number gains or loses a digit") {
        // Digits are all one width in the menu bar's font, so equal length means equal width.
        let lengths = Set((10...99).flatMap { battery in
            [10.0, 42.4, 99.4].map { BarReadout.text(phone(battery: battery, gb: $0), nowMs: now).count }
        })
        expectEqual(lengths, [9])
        for battery in 0...100 {
            let text = BarReadout.text(phone(battery: battery, gb: 7.5), nowMs: now)
            expect(text.count <= 11, text)
            expect(text.allSatisfy { $0.isNumber || " ·%.G".contains($0) }, text)
        }
    }

    test("puts the countdown after the readout, with a space before both") {
        expectEqual(BarReadout.title(readout: "", countdown: ""), "")
        expectEqual(BarReadout.title(readout: "81% · 64G", countdown: ""), " 81% · 64G")
        expectEqual(BarReadout.title(readout: "", countdown: "24m"), " 24m")
        expectEqual(BarReadout.title(readout: "81% · 64G", countdown: "1h 5m"), " 81% · 64G · 1h 5m")
        expectEqual(BarReadout.title(
            readout: BarReadout.text(phone(), nowMs: now),
            countdown: OffTimer.short(remainingMs: 30 * minute)), " 81% · 64G · 30m")
        // A timer that has just run out leaves nothing behind.
        expectEqual(BarReadout.title(readout: "", countdown: OffTimer.short(remainingMs: 0)), "")
    }

    test("drops future-dated readings after a backward clock jump") {
        expectEqual(BarReadout.text(phone(at: now + 60_000), nowMs: now), "")
    }
}
