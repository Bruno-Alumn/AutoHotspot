// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// Swift mirror of the scoring in the Android app's SmartHostPicker.java. Keep the two in step.
///
/// Ranks the phones so that one click can wake only the best one.
enum SmartPick {
    /// How long to wait for answers once every phone that was nearby has been asked.
    static let gatherWindow: TimeInterval = 3.5
    /// Bluetooth talks to one phone at a time on a Mac, so a phone that was nearby gets longer.
    static let gatherLimit: TimeInterval = 10
    static let lowBatteryPct = 20
    static let criticalGb = 1.0

    // Each tier outweighs everything below it: reachable, then enough data, then enough battery,
    // then daily headroom. Battery level only separates phones with similar headroom.
    private static let liveBonus = 10_000.0
    private static let neverSeenPenalty = 5_000.0
    private static let criticalDataPenalty = 1_000.0
    private static let lowBatteryPenalty = 500.0
    private static let maxHeadroom = 400.0
    /// A full battery is worth half a GB per day of headroom.
    private static let fullBatteryBonus = 0.5
    private static let chargingBonus = 0.1

    struct Candidate: Equatable {
        let address: String
        let name: String
        /// Latest known status, or nil if this phone has never answered.
        let status: HostStatus?
        /// It answered over Bluetooth just now, so it is near enough to join.
        let live: Bool
    }

    struct Pick: Equatable {
        let candidate: Candidate
        let score: Double
        let reason: String
    }

    /// The best phone, or nil only for an empty list. Equal scores keep list order.
    static func pickBest(_ candidates: [Candidate], nowMs: Int64) -> Pick? {
        var best: (candidate: Candidate, score: Double)?
        for candidate in candidates {
            let value = score(candidate, nowMs: nowMs)
            if best == nil || value > best!.score { best = (candidate, value) }
        }
        return best.map {
            Pick(candidate: $0.candidate, score: $0.score,
                 reason: reason($0.candidate, among: candidates, nowMs: nowMs))
        }
    }

    static func score(_ candidate: Candidate, nowMs: Int64) -> Double {
        var score = candidate.live ? liveBonus : 0
        guard let status = candidate.status else {
            return candidate.live ? score : score - neverSeenPenalty
        }
        if status.batteryPct >= 0 {
            if status.batteryPct < lowBatteryPct && !status.charging { score -= lowBatteryPenalty }
            score += fullBatteryBonus * Double(min(100, status.batteryPct)) / 100
            if status.charging { score += chargingBonus }
        }
        if status.hasPlan {
            if renewed(candidate, nowMs: nowMs) {
                // The cached remainder belongs to a finished cycle; assume a fresh allowance.
                if status.usageAccessGranted {
                    score += headroom(gb: status.totalGb, days: status.cycleDays)
                }
            } else {
                if status.remainingGb < criticalGb { score -= criticalDataPenalty }
                // Without usage access the number is only a manual sync, so it earns no headroom.
                if status.usageAccessGranted {
                    score += headroom(gb: status.remainingGb,
                                      days: status.adjustedDaysLeft(nowMs: nowMs))
                }
            }
        }
        return score
    }

    /// Whether the answers gathered so far are enough to choose. `waitingOnNearby` is true while
    /// a phone that answered over Bluetooth last time, or was never asked, hasn't answered yet.
    static func gatherIsDone(elapsed: TimeInterval, allAnswered: Bool,
                             waitingOnNearby: Bool) -> Bool {
        if allAnswered || elapsed >= gatherLimit { return true }
        return elapsed >= gatherWindow && !waitingOnNearby
    }

    /// GB the phone can spend per day until its plan renews.
    private static func headroom(gb: Double, days: Int) -> Double {
        min(maxHeadroom, gb / Double(max(1, days)))
    }

    private static func renewed(_ candidate: Candidate, nowMs: Int64) -> Bool {
        guard let status = candidate.status else { return false }
        return !candidate.live && status.hasRenewedSince(nowMs: nowMs)
    }

    private static func reason(_ candidate: Candidate, among all: [Candidate],
                               nowMs: Int64) -> String {
        var name = PhoneText.compactName(candidate.name)
        if name.isEmpty { name = "Phone" }
        guard let status = candidate.status else {
            return name + (candidate.live ? " · nearby" : " · not seen yet")
        }
        var text = name
        if !candidate.live {
            text += status.updatedAtMs > 0
                ? " · last seen " + PhoneText.ago(ms: nowMs - status.updatedAtMs) : " · not nearby"
        }
        if status.hasPlan && !renewed(candidate, nowMs: nowMs) {
            text += " · " + PhoneText.gb(status.remainingGb)
                + (status.usageAccessGranted ? " GB left" : " GB at last sync")
            if status.batteryPct >= 0 { text += " · \(status.batteryPct)%" }
        } else if status.batteryPct >= 0 {
            text += candidate.live && hasBestBattery(candidate, among: all)
                ? " · best battery (\(status.batteryPct)%)" : " · \(status.batteryPct)% battery"
        } else if candidate.live {
            text += " · nearby"
        }
        return text
    }

    /// Only true when it beats at least one other live phone and none matches it.
    private static func hasBestBattery(_ candidate: Candidate, among all: [Candidate]) -> Bool {
        guard let own = candidate.status?.batteryPct else { return false }
        var compared = false
        for other in all where other.address != candidate.address && other.live {
            guard let battery = other.status?.batteryPct, battery >= 0 else { continue }
            if battery >= own { return false }
            compared = true
        }
        return compared
    }
}
