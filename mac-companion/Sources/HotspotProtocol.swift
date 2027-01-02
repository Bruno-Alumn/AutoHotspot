// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// Swift mirror of the Android app's HotspotProtocol.java and PhoneRinger.java. Keep them in step.
enum HotspotCommand: String {
    case on = "HOTSPOT_ON"
    case off = "HOTSPOT_OFF"
    case ping = "PING"
    case status = "STATUS"
    case ring = "RING"

    func isSuccess(_ response: String) -> Bool {
        let reply = response.trimmingCharacters(in: .whitespacesAndNewlines)
        switch self {
        case .on, .off, .ring: return reply == "OK:" + rawValue
        case .ping: return reply.hasPrefix("PONG:")
        case .status: return reply.hasPrefix(HostStatus.prefix)
        }
    }
}

enum HotspotService {
    static let uuid = UUID(uuidString: "e9d4f2a0-7b1c-4a3e-9f5d-2c8b1e4a6d90")!
}

/// What a phone says when it got the command and refused it.
enum HotspotRefusal {
    static let errorPrefix = "ERR:"
    private static let lowBattery = errorPrefix + "LOW_BATTERY:"
    private static let lowData = errorPrefix + "LOW_DATA:"
    private static let hostDisabled = errorPrefix + "HOST_DISABLED"

    /// Readable text for an "ERR:…" reply the user can act on, or nil for anything else.
    static func describe(_ response: String, phoneName: String) -> String? {
        let reply = response.trimmingCharacters(in: .whitespacesAndNewlines)
        if reply.hasPrefix(lowBattery) {
            return "\(phoneName) kept its hotspot off: battery is at \(reply.dropFirst(lowBattery.count))."
        }
        if reply.hasPrefix(lowData) {
            let amount = reply.dropFirst(lowData.count).replacingOccurrences(of: "GB", with: " GB")
            return "\(phoneName) kept its hotspot off: only \(amount) left."
        }
        if reply == hostDisabled {
            return "Remote wake is off on \(phoneName). Turn it on in AutoHotspot there."
        }
        return nil
    }
}

struct HostStatus: Equatable {
    static let prefix = "STATUS:"
    /// Assumed when a phone running v1.5 or older doesn't send the optional "cyc" key.
    static let defaultCycleDays = 28
    static let unknownBars = -1
    static let maxBars = 4
    static let dayMs: Int64 = 24 * 60 * 60 * 1000

    let hostName: String
    let planEnabled: Bool
    let usageAccessGranted: Bool
    let remainingGb: Double
    let totalGb: Double
    let daysLeft: Int
    /// 0...100, or -1 when the phone couldn't read it.
    let batteryPct: Int
    let charging: Bool
    let cycleDays: Int
    /// "5G", "LTE", "3G", "2G", or empty when unknown.
    let netType: String
    /// 0...4, or -1 when unknown.
    let signalBars: Int
    /// The phone holds no Wi-Fi key for this Mac, so the two have to sync again.
    let needsKey: Bool
    /// Milliseconds since the phone's hotspot was last turned on, or nil when unknown.
    let hotspotOnAgeMs: Int64?
    let updatedAtMs: Int64

    init(hostName: String = "", planEnabled: Bool, usageAccessGranted: Bool, remainingGb: Double,
         totalGb: Double, daysLeft: Int, batteryPct: Int, charging: Bool,
         cycleDays: Int = HostStatus.defaultCycleDays, netType: String = "",
         signalBars: Int = HostStatus.unknownBars, needsKey: Bool = false,
         hotspotOnAgeMs: Int64? = nil, updatedAtMs: Int64) {
        self.hostName = hostName
        self.planEnabled = planEnabled
        self.usageAccessGranted = usageAccessGranted
        self.remainingGb = remainingGb.isFinite ? max(0, remainingGb) : 0
        self.totalGb = totalGb.isFinite ? max(0, totalGb) : 0
        self.daysLeft = max(0, daysLeft)
        self.batteryPct = batteryPct
        self.charging = charging
        self.cycleDays = cycleDays > 0 ? cycleDays : Self.defaultCycleDays
        self.netType = netType.trimmingCharacters(in: .whitespacesAndNewlines)
        self.signalBars = Self.clampBars(signalBars)
        self.needsKey = needsKey
        self.hotspotOnAgeMs = hotspotOnAgeMs.flatMap { $0 >= 0 ? $0 : nil }
        self.updatedAtMs = updatedAtMs
    }

    /// Nil unless `response` is a STATUS reply with a JSON object. Missing keys get the same
    /// defaults as on Android, so replies from older phones still parse.
    init?(response: String, nowMs: Int64 = Clock.nowMs()) {
        let line = response.trimmingCharacters(in: .whitespacesAndNewlines)
        guard line.hasPrefix(Self.prefix),
              let json = JSONFields(String(line.dropFirst(Self.prefix.count))) else { return nil }
        self.init(hostName: json.string("host") ?? "",
                  planEnabled: json.bool("plan") ?? false,
                  usageAccessGranted: json.bool("usage") ?? false,
                  remainingGb: json.double("remGb") ?? 0,
                  totalGb: json.double("totGb") ?? 0,
                  daysLeft: json.int("days") ?? 0,
                  batteryPct: json.int("bat") ?? -1,
                  charging: json.bool("chg") ?? false,
                  cycleDays: json.int("cyc") ?? Self.defaultCycleDays,
                  netType: json.string("net") ?? "",
                  signalBars: json.int("sig") ?? Self.unknownBars,
                  needsKey: json.bool("nokey") ?? false,
                  hotspotOnAgeMs: json.int64("onAge"),
                  updatedAtMs: nowMs)
    }

    static func clampBars(_ raw: Int) -> Int {
        raw < 0 ? unknownBars : min(maxBars, raw)
    }

    var updatedAt: Date { Date(timeIntervalSince1970: Double(updatedAtMs) / 1000) }

    /// A plan is set up, whether or not the phone can measure what was used.
    var hasPlan: Bool { planEnabled && totalGb > 0 }

    var hasLivePlanData: Bool { hasPlan && usageAccessGranted }

    /// Days until the plan renews, counted down from when the phone last answered.
    func adjustedDaysLeft(nowMs: Int64) -> Int {
        let ageDays = max(0, nowMs - updatedAtMs) / Self.dayMs
        return Int(max(0, Int64(daysLeft) - ageDays))
    }

    /// daysLeft is rounded up on the phone, so reaching zero means the renewal really passed.
    func hasRenewedSince(nowMs: Int64) -> Bool {
        daysLeft > 0 && updatedAtMs > 0 && adjustedDaysLeft(nowMs: nowMs) == 0
    }

    /// GB this phone can spend per day until its plan renews, or nil when it isn't measured.
    func dailyHeadroomGb(nowMs: Int64) -> Double? {
        guard hasLivePlanData else { return nil }
        return remainingGb / Double(max(1, adjustedDaysLeft(nowMs: nowMs)))
    }
}

enum Clock {
    static func nowMs() -> Int64 { Int64((Date().timeIntervalSince1970 * 1000).rounded()) }
}

/// Reads a JSON object the way org.json's opt…() methods do: a missing key or a value of the
/// wrong kind is nil, booleans are never numbers, and numbers may arrive as strings.
struct JSONFields {
    private let object: [String: Any]

    init?(_ text: String) {
        guard let parsed = try? JSONSerialization.jsonObject(with: Data(text.utf8)),
              let object = parsed as? [String: Any] else { return nil }
        self.object = object
    }

    func string(_ key: String) -> String? {
        switch object[key] {
        case let text as String: return text
        case let number as NSNumber:
            return CFGetTypeID(number) == CFBooleanGetTypeID()
                ? (number.boolValue ? "true" : "false") : number.stringValue
        default: return nil
        }
    }

    func exactString(_ key: String) -> String? {
        object[key] as? String
    }

    func bool(_ key: String) -> Bool? {
        switch object[key] {
        case let number as NSNumber:
            return CFGetTypeID(number) == CFBooleanGetTypeID() ? number.boolValue : nil
        case let text as String:
            switch text.lowercased() {
            case "true": return true
            case "false": return false
            default: return nil
            }
        default: return nil
        }
    }

    func double(_ key: String) -> Double? {
        switch object[key] {
        case let number as NSNumber:
            guard CFGetTypeID(number) != CFBooleanGetTypeID(), number.doubleValue.isFinite else {
                return nil
            }
            return number.doubleValue
        case let text as String:
            guard let value = Double(text), value.isFinite else { return nil }
            return value
        default: return nil
        }
    }

    /// Fractions are cut off, as a Java cast does.
    func int(_ key: String) -> Int? {
        guard let value = double(key), value.isFinite, abs(value) < 9e15 else { return nil }
        return Int(value)
    }

    func int64(_ key: String) -> Int64? {
        guard let value = double(key), value.isFinite, abs(value) < 9e15 else { return nil }
        return Int64(value)
    }
}
