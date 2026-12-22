// SPDX-License-Identifier: GPL-3.0-only
import Foundation

// The same cases, phones and expected wording as the Android app's SmartHostPickerTest.java.

private let now: Int64 = 1_800_000_000_000
private let hour: Int64 = 3_600_000
private let day: Int64 = 24 * hour

private let flip = (name: "Galaxy Z Flip5", address: "aa-bb-cc-dd-ee-01")
private let ultra = (name: "Galaxy S24 Ultra", address: "aa-bb-cc-dd-ee-02")

private typealias TestPhone = (name: String, address: String)

private func live(_ phone: TestPhone, _ status: HostStatus?) -> SmartPick.Candidate {
    .init(address: phone.address, name: phone.name, status: status, live: true)
}

private func offline(_ phone: TestPhone, _ status: HostStatus?) -> SmartPick.Candidate {
    .init(address: phone.address, name: phone.name, status: status, live: false)
}

private func plan(_ remainingGb: Double, _ totalGb: Double, days: Int, battery: Int,
                  charging: Bool = false, at updatedAt: Int64 = now, cycle: Int = 28) -> HostStatus {
    HostStatus(planEnabled: true, usageAccessGranted: true, remainingGb: remainingGb,
               totalGb: totalGb, daysLeft: days, batteryPct: battery, charging: charging,
               cycleDays: cycle, updatedAtMs: updatedAt)
}

private func noPlan(battery: Int, charging: Bool = false) -> HostStatus {
    HostStatus(planEnabled: false, usageAccessGranted: false, remainingGb: 0, totalGb: 0,
               daysLeft: 0, batteryPct: battery, charging: charging, updatedAtMs: now)
}

private func pick(_ candidates: SmartPick.Candidate...) -> SmartPick.Pick? {
    SmartPick.pickBest(candidates, nowMs: now)
}

private func winner(_ candidates: SmartPick.Candidate...) -> String? {
    SmartPick.pickBest(candidates, nowMs: now)?.candidate.name
}

func smartPickTests() {
    suite("Smart Pick (Connect Best Phone)")

    // Reachability

    test("an empty list has no pick") {
        expectNil(SmartPick.pickBest([], nowMs: now))
    }

    test("live beats a much healthier offline phone") {
        let best = try unwrap(pick(
            offline(flip, plan(140, 150, days: 5, battery: 100, charging: true, at: now - hour)),
            live(ultra, plan(0.4, 150, days: 20, battery: 5))))
        expectEqual(best.candidate.name, ultra.name)
        expect(best.candidate.live)
    }

    test("all offline still picks the healthiest cached phone") {
        let best = try unwrap(pick(
            offline(ultra, nil),
            offline(flip, plan(48.2, 150, days: 10, battery: 82, at: now - 3 * hour))))
        expectEqual(best.candidate.name, flip.name)
        expect(!best.candidate.live)
        expectEqual(best.reason, "Z Flip5 · last seen 3h ago · 48.2 GB left · 82%")
    }

    // Data

    test("higher daily headroom beats more total GB") {
        // 60 GB over 20 days is 3 a day; 48.2 GB over 4 days is 12 a day.
        let best = try unwrap(pick(live(ultra, plan(60, 150, days: 20, battery: 95)),
                                   live(flip, plan(48.2, 150, days: 4, battery: 82))))
        expectEqual(best.candidate.name, flip.name)
        expectEqual(best.reason, "Z Flip5 · 48.2 GB left · 82%")
    }

    test("headroom is what is scored: GB left per day until renewal") {
        func score(_ gb: Double, days: Int) -> Double {
            SmartPick.score(live(flip, plan(gb, 150, days: days, battery: -1)), nowMs: now)
        }
        expectEqual(score(60, days: 20), 10_003)
        expectEqual(score(48, days: 4), 10_012)
        expectEqual(score(48, days: 0), 10_048, "renewal day counts as one day")
        // Capped, so an enormous plan can't outweigh being low on data or battery.
        expectEqual(score(5_000, days: 1), 10_400)
    }

    test("critical data loses even on renewal day") {
        expectEqual(winner(live(flip, plan(0.99, 150, days: 1, battery: 100, charging: true)),
                           live(ultra, plan(5, 150, days: 25, battery: 40))), ultra.name)
        expectEqual(winner(live(flip, plan(0.5, 150, days: 1, battery: 100, charging: true)),
                           live(ultra, noPlan(battery: 40))), ultra.name)
    }

    test("a cached phone whose plan renewed is not treated as empty") {
        let best = try unwrap(pick(
            offline(ultra, plan(20, 150, days: 20, battery: 80, at: now - hour)),
            offline(flip, plan(0.2, 150, days: 2, battery: 80, at: now - 3 * day))))
        expectEqual(best.candidate.name, flip.name)
        expectEqual(best.reason, "Z Flip5 · last seen 3d ago · 80% battery")
    }

    test("a renewed plan is scored by its full allowance over its own cycle") {
        // 150 GB over a 30-day cycle is 5 a day, whatever was left before the renewal.
        let renewed = offline(flip, plan(0.2, 150, days: 2, battery: -1, at: now - 3 * day, cycle: 30))
        expectEqual(SmartPick.score(renewed, nowMs: now), 5)
        let shorter = offline(flip, plan(0.2, 150, days: 2, battery: -1, at: now - 3 * day, cycle: 15))
        expectEqual(SmartPick.score(shorter, nowMs: now), 10)
    }

    // Battery

    test("low battery loses unless charging") {
        let healthy = live(ultra, plan(20, 150, days: 20, battery: 60))
        expectEqual(winner(live(flip, plan(100, 150, days: 10, battery: 19)), healthy), ultra.name)
        expectEqual(winner(live(flip, plan(100, 150, days: 10, battery: 19, charging: true)),
                           healthy), flip.name)
        expectEqual(winner(live(flip, plan(100, 150, days: 10, battery: 20)), healthy), flip.name)
    }

    test("unknown battery is not treated as low") {
        expectEqual(winner(live(flip, plan(100, 150, days: 10, battery: -1)),
                           live(ultra, plan(20, 150, days: 20, battery: 60))), flip.name)
    }

    test("battery and charging break ties in headroom") {
        expectEqual(winner(live(flip, plan(50, 150, days: 10, battery: 40)),
                           live(ultra, plan(50, 150, days: 10, battery: 90))), ultra.name)
        expectEqual(winner(live(flip, plan(50, 150, days: 10, battery: 90)),
                           live(ultra, plan(50, 150, days: 10, battery: 90, charging: true))),
                    ultra.name)
    }

    test("battery adds up to half a point and charging a tenth, as on Android") {
        func score(battery: Int, charging: Bool = false) -> Double {
            SmartPick.score(live(flip, noPlan(battery: battery, charging: charging)), nowMs: now)
        }
        expectEqual(score(battery: 100), 10_000.5)
        expectEqual(score(battery: 50), 10_000.25)
        expectEqual(score(battery: 50, charging: true), 10_000.35)
        expectEqual(score(battery: -1), 10_000, "unknown battery earns and costs nothing")
        expectEqual(score(battery: 19), 10_000 - 500 + 0.095, "low and not charging")
        expectEqual(score(battery: 19, charging: true), 10_000 + 0.095 + 0.1)
        // Being plugged in never outweighs a much fuller battery.
        expectEqual(winner(live(flip, noPlan(battery: 50, charging: true)),
                           live(ultra, noPlan(battery: 100))), ultra.name)
    }

    test("a full battery is worth less than a GB a day of headroom") {
        expectEqual(winner(live(flip, plan(50, 150, days: 10, battery: 100, charging: true)),
                           live(ultra, plan(60, 150, days: 10, battery: 21))), ultra.name)
    }

    // No plan

    test("without plans the best battery wins") {
        let best = try unwrap(pick(live(flip, noPlan(battery: 55)), live(ultra, noPlan(battery: 91))))
        expectEqual(best.candidate.name, ultra.name)
        expectEqual(best.reason, "S24 Ultra · best battery (91%)")
    }

    test("best battery is only claimed when true") {
        let best = try unwrap(pick(live(flip, noPlan(battery: 90, charging: true)),
                                   live(ultra, noPlan(battery: 91))))
        expectEqual(best.candidate.name, flip.name)
        expectEqual(best.reason, "Z Flip5 · 90% battery")
    }

    test("manual sync numbers earn no headroom") {
        let unverified = HostStatus(planEnabled: true, usageAccessGranted: false, remainingGb: 140,
                                    totalGb: 150, daysLeft: 5, batteryPct: 80, charging: false,
                                    updatedAtMs: now)
        expectEqual(winner(live(flip, unverified), live(ultra, plan(40, 150, days: 20, battery: 80))),
                    ultra.name)
        expectEqual(pick(live(flip, unverified))?.reason, "Z Flip5 · 140 GB at last sync · 80%")
    }

    // Single phone and ties

    test("a single phone is always picked") {
        let never = try unwrap(pick(offline(flip, nil)))
        expectEqual(never.candidate.name, flip.name)
        expect(!never.candidate.live)
        expectEqual(never.reason, "Z Flip5 · not seen yet")

        let drained = try unwrap(pick(live(flip, plan(0, 150, days: 10, battery: 3))))
        expectEqual(drained.candidate.name, flip.name)
        expectEqual(drained.reason, "Z Flip5 · 0.0 GB left · 3%")

        expectEqual(pick(live(flip, noPlan(battery: 91)))?.reason, "Z Flip5 · 91% battery")
        expectEqual(pick(live(flip, noPlan(battery: -1)))?.reason, "Z Flip5 · nearby")
        expectEqual(pick(live(flip, nil))?.reason, "Z Flip5 · nearby")
        expectEqual(pick(live((name: " ", address: "x"), nil))?.reason, "Phone · nearby")
    }

    test("equal phones keep list order") {
        let a = live(flip, noPlan(battery: 80))
        let b = live(ultra, noPlan(battery: 80))
        expectEqual(winner(a, b), flip.name)
        expectEqual(winner(b, a), ultra.name)
    }

    test("a phone that never answered ranks below one that was seen") {
        expectEqual(winner(offline(flip, nil), offline(ultra, noPlan(battery: 5))), ultra.name)
        expect(SmartPick.score(offline(flip, nil), nowMs: now) < 0)
    }

    // A Mac reaches a phone over Wi-Fi or Tailscale too, which says nothing about how near it is.

    test("a phone reached only over the network ranks with the ones that didn't answer") {
        let farButRich = offline(ultra, plan(140, 150, days: 5, battery: 100))
        let nearButPoor = live(flip, plan(3, 150, days: 20, battery: 30))
        expectEqual(winner(farButRich, nearButPoor), flip.name)
    }

    // Gathering answers, with Bluetooth asking one phone at a time

    test("chooses as soon as every phone has answered") {
        expect(SmartPick.gatherIsDone(elapsed: 0.4, allAnswered: true, waitingOnNearby: false))
    }

    test("waits out the window for phones that weren't near anyway, and no longer") {
        expect(!SmartPick.gatherIsDone(elapsed: 3.4, allAnswered: false, waitingOnNearby: false))
        expect(SmartPick.gatherIsDone(elapsed: 3.5, allAnswered: false, waitingOnNearby: false))
    }

    test("gives a phone that was near longer, but not forever") {
        expect(!SmartPick.gatherIsDone(elapsed: 3.5, allAnswered: false, waitingOnNearby: true))
        expect(!SmartPick.gatherIsDone(elapsed: 9.9, allAnswered: false, waitingOnNearby: true))
        expect(SmartPick.gatherIsDone(elapsed: 10, allAnswered: false, waitingOnNearby: true))
    }
}
