// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// How a phone last answered.
enum Route: String {
    case none
    case bluetooth
    case lan
    case tailscale

    /// Reached over the network: the phone answers, but may be too far away to join its hotspot.
    var isWifi: Bool { self == .lan || self == .tailscale }

    /// The small label shown next to the phone's name.
    var badge: String? {
        switch self {
        case .none: return nil
        case .bluetooth: return "Bluetooth"
        case .lan: return "Wi-Fi"
        case .tailscale: return "Tailscale"
        }
    }
}

/// Wording shared by the menu and Smart Pick, following the Android app's PeerUiModel.java.
enum PhoneText {
    private static let locale = Locale(identifier: "en_US_POSIX")

    /// "42.3", or "150" from 100 GB up.
    static func gb(_ value: Double) -> String {
        let safe = value.isFinite ? max(0, value) : 0
        return String(format: safe >= 99.95 ? "%.0f" : "%.1f", locale: locale, safe)
    }

    static func ago(ms: Int64) -> String {
        let minutes = max(0, ms) / 60_000
        if minutes < 1 { return "just now" }
        if minutes < 60 { return "\(minutes)m ago" }
        let hours = minutes / 60
        return hours < 24 ? "\(hours)h ago" : "\(hours / 24)d ago"
    }

    /// Drops the brand prefix, which says nothing when every phone is a Galaxy.
    static func compactName(_ name: String) -> String {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let prefix = "Galaxy "
        guard trimmed.count > prefix.count,
              trimmed.range(of: prefix, options: [.caseInsensitive, .anchored]) != nil else {
            return trimmed
        }
        return String(trimmed.dropFirst(prefix.count)).trimmingCharacters(in: .whitespaces)
    }

    /// "5G · 3/4", "3/4 bars" without a network type, "5G" without bars, or empty.
    static func signal(_ status: HostStatus) -> String {
        if status.signalBars < 0 { return status.netType }
        let level = "\(status.signalBars)/\(HostStatus.maxBars)"
        return status.netType.isEmpty ? level + " bars" : status.netType + " · " + level
    }

    /// `signal` in words for VoiceOver, which reads "3/4" as three quarters.
    static func spokenSignal(_ status: HostStatus) -> String {
        if status.signalBars < 0 { return status.netType }
        let level = "\(status.signalBars) of \(HostStatus.maxBars) bars"
        return status.netType.isEmpty ? level : status.netType + ", " + level
    }

    /// "Strong", "Fair", "Weak", or empty when the phone didn't report its signal.
    static func signalQuality(bars: Int) -> String {
        if bars < 0 { return "" }
        return bars >= 3 ? "Strong" : bars == 2 ? "Fair" : "Weak"
    }

    /// "81% battery, charging", or empty when the phone couldn't read it.
    static func battery(_ status: HostStatus) -> String {
        status.batteryPct < 0 ? "" : "\(status.batteryPct)% battery" + (status.charging ? ", charging" : "")
    }

    /// "42.3 GB left · 3.5 GB/day · 12 of 28 days left". `fresh` is false for a status the
    /// phone gave earlier, whose plan may have renewed since.
    static func data(_ status: HostStatus, fresh: Bool, nowMs: Int64) -> String {
        guard status.hasPlan else { return "No data plan set on the phone" }
        if !fresh, status.hasRenewedSince(nowMs: nowMs) { return "Plan renewed since last update" }
        guard status.usageAccessGranted else { return "\(gb(status.remainingGb)) GB at last sync" }

        var parts = ["\(gb(status.remainingGb)) GB left"]
        if let headroom = status.dailyHeadroomGb(nowMs: nowMs) {
            parts.append("\(gb(headroom)) GB/day")
        }
        let days = status.adjustedDaysLeft(nowMs: nowMs)
        if days > 0 {
            let unit = days == 1 ? "day" : "days"
            parts.append(days <= status.cycleDays && status.cycleDays > 1
                ? "\(days) of \(status.cycleDays) days left" : "\(days) \(unit) left")
        }
        return parts.joined(separator: " · ")
    }

    enum Tone {
        case normal
        case low
        case critical
    }

    /// How pressing the remaining data is. Only numbers the phone measures can raise an alarm.
    static func dataTone(_ status: HostStatus, fresh: Bool, nowMs: Int64) -> Tone {
        guard status.hasLivePlanData, fresh || !status.hasRenewedSince(nowMs: nowMs) else {
            return .normal
        }
        let fraction = status.remainingGb / status.totalGb
        if status.remainingGb < SmartPick.criticalGb || fraction < 0.08 { return .critical }
        return fraction < 0.22 ? .low : .normal
    }

    /// One line on how the phone is reached without Bluetooth.
    static func link(_ link: WifiLink, nowMs: Int64) -> String {
        guard link.isSynced else { return "Not linked yet. Syncs when the phone is in Bluetooth range." }
        var known: [String] = []
        if !link.customHost.isEmpty { known.append(link.customHost) }
        if !link.lanIp.isEmpty { known.append("Wi-Fi \(link.lanIp)") }
        if !link.tailscaleIp.isEmpty { known.append("Tailscale \(link.tailscaleIp)") }
        let linked = "Linked " + ago(ms: nowMs - link.syncedAtMs)
        return known.isEmpty ? linked + " · no address known yet"
            : linked + " · " + known.joined(separator: " · ")
    }

    /// What a test of the link found, in a line: the verdict, then what to do about it. The same
    /// verdicts and wording as the Android app's WifiLinkTest.java. `probe` is nil when the test
    /// never went out, for want of a key (`synced` false) or of an address.
    static func linkTest(_ probe: WifiTransport.Probe?,
                         synced: Bool = true) -> (ok: Bool, text: String) {
        guard let probe else {
            return (false, synced
                ? "No address yet — sync while the phone and this Mac are on Wi-Fi or Tailscale"
                : "Not synced yet — sync over Bluetooth")
        }
        switch probe.outcome {
        case .answered:
            // Any answer the key opens proves the link, even one that turns the PING down.
            let via = NetAddress.isPrivateLanIp(probe.remoteIp) ? Route.lan : Route.tailscale
            return (true, "Reachable via \(via.badge ?? "") · \(latency(ms: probe.roundTripMs))")
        case .clockSkew:
            // Ahead or behind reads the same: nobody can tell which clock is the right one.
            return (false, "Clock skew — the clocks are \(span(ms: abs(probe.clockAheadMs))) apart. "
                + "Set the phone and this Mac to automatic time.")
        case .noAnswer:
            // Something took the connection and stayed silent, as a phone does that can't open
            // what it was sent.
            return (false, "Key mismatch — sync over Bluetooth")
        case .unreachable:
            return (false, "Unreachable — check Wi-Fi or Tailscale on the phone and this Mac")
        }
    }

    static func latency(ms: Int) -> String {
        ms < 1 ? "<1 ms" : ms < 10_000 ? "\(ms) ms" : "\(ms / 1_000) s"
    }

    /// A rough length of time: nobody sets a clock by it.
    static func span(ms: Int64) -> String {
        // Halves round up, as Java's Math.round does.
        func rounded(_ value: Double) -> Int64 { Int64((value + 0.5).rounded(.down)) }
        let minutes = rounded(Double(ms) / 60_000)
        if minutes < 1 { return "under a minute" }
        if minutes < 90 { return "\(minutes) min" }
        let hours = rounded(Double(minutes) / 60)
        if hours < 48 { return "\(hours) h" }
        return "\(rounded(Double(hours) / 24)) days"
    }

    /// Everything on one line, for tooltips and VoiceOver.
    static func summary(_ status: HostStatus, fresh: Bool, nowMs: Int64) -> String {
        [data(status, fresh: fresh, nowMs: nowMs), battery(status), fresh ? signal(status) : ""]
            .filter { !$0.isEmpty }.joined(separator: " · ")
    }

    /// Same facts as `summary` in words for VoiceOver.
    static func spokenSummary(_ status: HostStatus, fresh: Bool, nowMs: Int64) -> String {
        [data(status, fresh: fresh, nowMs: nowMs), battery(status),
         fresh ? spokenSignal(status) : ""]
            .filter { !$0.isEmpty }.joined(separator: ", ")
    }
}

/// The few characters next to the menu-bar icon, for those who turned them on.
enum BarReadout {
    /// How often the phones are asked while the readout shows, so it stays worth reading.
    static let refreshEvery: TimeInterval = 5 * 60
    /// Figures older than this are left out instead of shown as if they were current. Three
    /// checks fit in, so one that fails doesn't make the readout come and go.
    static let maxAgeMs: Int64 = 15 * 60_000
    private static let locale = Locale(identifier: "en_US_POSIX")

    /// "64G", or "4.2G" under 10 GB, where the tenths still matter.
    static func gb(_ value: Double) -> String {
        let safe = value.isFinite ? max(0, value) : 0
        return String(format: safe >= 9.95 ? "%.0fG" : "%.1fG", locale: locale, safe)
    }

    /// "81% · 64G": the phone's battery and the data it has left. Either part is left out when
    /// the phone doesn't measure it, and the result is empty when there is nothing current to
    /// show. With digits of equal width, it only changes width when a number gains or loses a
    /// digit.
    static func text(_ status: HostStatus?, nowMs: Int64) -> String {
        guard let status, status.updatedAtMs > 0 else { return "" }
        let age = nowMs - status.updatedAtMs
        guard age >= 0, age < maxAgeMs else { return "" }
        var parts: [String] = []
        if status.batteryPct >= 0 { parts.append("\(min(100, status.batteryPct))%") }
        // A number the phone only got from a manual sync isn't worth a place in the menu bar.
        if status.hasLivePlanData { parts.append(gb(status.remainingGb)) }
        return parts.joined(separator: " · ")
    }

    /// Everything next to the icon: the readout, then the time until the next turn-off. A space
    /// in front keeps it off the icon; empty when there is nothing to show.
    static func title(readout: String, countdown: String) -> String {
        let parts = [readout, countdown].filter { !$0.isEmpty }
        return parts.isEmpty ? "" : " " + parts.joined(separator: " · ")
    }
}

/// The Mac's clocks, which only a test replaces.
struct TimerClock {
    var wallMs: () -> Int64
    /// Since some moment before the Mac started, sleep included. Nobody can set it.
    var elapsedMs: () -> Int64
    /// Changes with every restart of the Mac; empty when unknown.
    var bootId: () -> String

    static let system = TimerClock(
        wallMs: Clock.nowMs,
        elapsedMs: { Int64(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) / 1_000_000) },
        bootId: {
            var buffer = [CChar](repeating: 0, count: 64)
            var size = buffer.count
            guard sysctlbyname("kern.bootsessionuuid", &buffer, &size, nil, 0) == 0 else { return "" }
            return String(cString: buffer)
        })
}

/// A local countdown that turns one phone's hotspot off, following HotspotSleepTimer.java.
enum OffTimer {
    static let presetMinutes = [30, 60]
    /// After a relaunch, a timer missed by this much or more is dropped instead of sent late.
    static let staleAfterMs: Int64 = 5 * 60_000

    static func remainingMs(fireAtMs: Int64, nowMs: Int64) -> Int64 { max(0, fireAtMs - nowMs) }

    /// Delay for a timer found after a relaunch: 0 when slightly overdue, nil when too late.
    /// `graceMs` extends the staleness cutoff when a timer was deliberately held to let radios
    /// settle after wake or launch.
    static func restoreDelayMs(fireAtMs: Int64, nowMs: Int64, graceMs: Int64 = 0) -> Int64? {
        let limit = staleAfterMs + max(0, graceMs)
        return nowMs - fireAtMs >= limit ? nil : remainingMs(fireAtMs: fireAtMs, nowMs: nowMs)
    }

    /// "24m" or "1h 5m", rounded to the nearest minute so a fresh 30-minute timer reads 30m.
    static func short(remainingMs: Int64) -> String {
        if remainingMs <= 0 { return "" }
        if remainingMs < 60_000 { return "<1m" }
        let total = (remainingMs + 30_000) / 60_000
        let hours = total / 60
        let minutes = total % 60
        if hours == 0 { return "\(minutes)m" }
        return minutes == 0 ? "\(hours)h" : "\(hours)h \(minutes)m"
    }

    /// Never empty for an armed timer (including overdue timers held briefly during wake settle).
    static func activeShort(remainingMs: Int64) -> String {
        remainingMs < 60_000 ? "<1m" : short(remainingMs: remainingMs)
    }

    /// `activeShort` in words for VoiceOver, which can't tell minutes from metres in "24m".
    static func spoken(remainingMs: Int64) -> String {
        if remainingMs < 60_000 { return "less than a minute" }
        let total = (remainingMs + 30_000) / 60_000
        let hours = total / 60
        let minutes = total % 60
        return [hours > 0 ? "\(hours) hour" + (hours == 1 ? "" : "s") : nil,
                minutes > 0 ? "\(minutes) minute" + (minutes == 1 ? "" : "s") : nil]
            .compactMap { $0 }.joined(separator: " ")
    }
}
