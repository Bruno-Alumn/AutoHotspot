// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// Swift mirror of the Android app's HotspotProtocol.java. Keep the two in step.
enum HotspotCommand: String {
    case on = "HOTSPOT_ON"
    case off = "HOTSPOT_OFF"
    case ping = "PING"
    case status = "STATUS"

    var wireData: Data { Data((rawValue + "\n").utf8) }

    func isSuccess(_ response: String) -> Bool {
        switch self {
        case .on, .off: return response == "OK:" + rawValue
        case .ping: return response.hasPrefix("PONG:")
        case .status: return response.hasPrefix(HostStatus.prefix)
        }
    }
}

enum HotspotService {
    static let uuid = UUID(uuidString: "e9d4f2a0-7b1c-4a3e-9f5d-2c8b1e4a6d90")!
}

struct HostStatus {
    static let prefix = "STATUS:"
    static let defaultCycleDays = 28

    let hostName: String
    let planEnabled: Bool
    let usageAccessGranted: Bool
    let remainingGb: Double
    let totalGb: Double
    let daysLeft: Int
    let batteryPct: Int
    let charging: Bool
    let cycleDays: Int
    let updatedAt: Date

    init?(response: String, now: Date = Date()) {
        guard response.hasPrefix(Self.prefix),
              let object = try? JSONSerialization.jsonObject(
                with: Data(response.dropFirst(Self.prefix.count).utf8)),
              let json = object as? [String: Any] else { return nil }

        func number(_ key: String) -> NSNumber? { json[key] as? NSNumber }

        hostName = json["host"] as? String ?? ""
        planEnabled = number("plan")?.boolValue ?? false
        usageAccessGranted = number("usage")?.boolValue ?? false
        remainingGb = max(0, number("remGb")?.doubleValue ?? 0)
        totalGb = max(0, number("totGb")?.doubleValue ?? 0)
        daysLeft = max(0, number("days")?.intValue ?? 0)
        batteryPct = number("bat")?.intValue ?? -1
        charging = number("chg")?.boolValue ?? false
        let cycle = number("cyc")?.intValue ?? Self.defaultCycleDays
        cycleDays = cycle > 0 ? cycle : Self.defaultCycleDays
        updatedAt = now
    }

    var hasLivePlanData: Bool { planEnabled && usageAccessGranted && totalGb > 0 }

    /// For example "42.3 GB left · 12 days left · 81% battery, charging".
    var summary: String {
        var parts: [String] = []
        if hasLivePlanData {
            let format = remainingGb >= 100 ? "%.0f GB left" : "%.1f GB left"
            parts.append(String(format: format, locale: Locale(identifier: "en_US"), remainingGb))
            parts.append(daysLeft == 1 ? "1 day left" : "\(daysLeft) days left")
        } else if planEnabled && !usageAccessGranted {
            parts.append("Allow usage access on the phone to see data")
        } else {
            parts.append("No data plan set on the phone")
        }
        if batteryPct >= 0 {
            parts.append("\(batteryPct)% battery" + (charging ? ", charging" : ""))
        }
        return parts.joined(separator: " · ")
    }
}
