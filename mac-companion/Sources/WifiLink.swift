// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// Swift mirror of what a Mac needs from the Android app's WifiPeerStore.java. Keep them in step.
///
/// How to reach one phone without Bluetooth: the shared key, its Tailscale and home Wi-Fi
/// addresses, and an address typed in by hand.
struct WifiLink: Equatable {
    static let defaultPort = 47831

    /// What the phone calls itself.
    var name = ""
    /// Base64, or empty.
    var key = ""
    /// This Mac's Bluetooth address as the phone sees it, which the phone expects in every frame.
    var selfMac = ""
    var tailscaleIp = ""
    var lanIp = ""
    var customHost = ""
    var port = WifiLink.defaultPort
    /// When the Mac and the phone last confirmed the key, or 0 if they never did.
    var syncedAtMs: Int64 = 0

    var isSynced: Bool { syncedAtMs > 0 && WifiCrypto.decodeKey(key) != nil }

    /// Every address worth dialling, the one the user typed first.
    var hosts: [String] {
        var hosts: [String] = []
        for host in [customHost, lanIp, tailscaleIp] where !host.isEmpty && !hosts.contains(host) {
            hosts.append(host)
        }
        return hosts
    }

    /// Whether a request over the network can be tried at all.
    var isUsable: Bool { isSynced && !hosts.isEmpty }

    /// Remembers where an authenticated frame really came from; addresses change all the time.
    mutating func noteAddress(_ remoteIp: String) {
        if NetAddress.isTailscaleIp(remoteIp) {
            tailscaleIp = remoteIp
        } else if NetAddress.isPrivateLanIp(remoteIp) {
            lanIp = remoteIp
        }
    }
}

/// Says when a phone that looks unpaired really is. While Bluetooth restarts, every phone can
/// look unpaired for a moment, and one such look must not throw away a key. Follows UnpairWatch
/// in the Android app's PeerRelayClient.java.
struct UnpairWatch {
    /// How long a phone has to stay unpaired.
    static let confirmMs: Int64 = 15_000
    /// A first look older than this is too old to build on.
    static let windowMs: Int64 = 5 * 60_000

    private var since: [String: Int64] = [:]

    /// True on a later look that still finds the phone unpaired, never on the first. `nowMs`
    /// comes from a clock that never jumps.
    mutating func confirm(_ address: String, nowMs: Int64) -> Bool {
        guard let first = since[address], nowMs - first <= Self.windowMs, nowMs >= first else {
            since[address] = nowMs
            return false
        }
        if nowMs - first < Self.confirmMs { return false }
        since[address] = nil
        return true
    }

    mutating func paired(_ address: String) { since[address] = nil }

    /// Bluetooth went off, which says nothing about the pairings.
    mutating func reset() { since.removeAll() }
}

enum NetAddress {
    /// "AA:BB:CC:DD:EE:FF", the form Android uses. macOS writes "aa-bb-cc-dd-ee-ff".
    static func normalizeMac(_ mac: String) -> String {
        mac.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
            .replacingOccurrences(of: "-", with: ":")
    }

    /// 100.64.0.0/10, the range Tailscale hands out.
    static func isTailscaleIp(_ ip: String) -> Bool {
        guard let b = ipv4(ip) else { return false }
        return b[0] == 100 && (64...127).contains(b[1])
    }

    static func isPrivateLanIp(_ ip: String) -> Bool {
        guard let b = ipv4(ip) else { return false }
        return b[0] == 10 || (b[0] == 172 && (16...31).contains(b[1])) || (b[0] == 192 && b[1] == 168)
    }

    /// An error to show under the field, or nil. Empty is fine: it means automatic.
    static func hostError(_ host: String) -> String? {
        if host.isEmpty { return nil }
        let ok: Bool
        if host.count > 253 {
            ok = false
        } else if matches(host, "[0-9.]+") {
            ok = ipv4(host) != nil
        } else {
            ok = matches(host, "[A-Za-z0-9](?:[A-Za-z0-9_-]{0,62})(?:\\.[A-Za-z0-9_-]{1,63})*\\.?")
                || isIPv6(host)
        }
        return ok ? nil : "Enter a name like phone.tailnet.ts.net or an IP address"
    }

    private static func isIPv6(_ host: String) -> Bool {
        var addr = in6_addr()
        return host.withCString { inet_pton(AF_INET6, $0, &addr) == 1 }
    }

    private static func ipv4(_ ip: String) -> [Int]? {
        guard matches(ip, "[0-9]{1,3}(?:\\.[0-9]{1,3}){3}") else { return nil }
        let parts = ip.split(separator: ".").compactMap { Int($0) }
        return parts.count == 4 && parts.allSatisfy { $0 <= 255 } ? parts : nil
    }

    /// True when the whole string matches (including rejecting trailing newlines).
    private static func matches(_ text: String, _ pattern: String) -> Bool {
        text.range(of: "\\A(?:\(pattern))\\z", options: .regularExpression) != nil
    }
}

/// The key and address exchange, sent over Bluetooth and only over Bluetooth:
/// `WIFI_SYNC:{json}` from one side, answered in the same format by the other.
enum WifiSync {
    static let prefix = "WIFI_SYNC:"
    private static let maxName = 60

    /// One side's half of the exchange.
    struct Message: Equatable {
        let key: String
        /// The writer's own address, or empty if it hasn't learned it yet.
        let mac: String
        /// The address the writer reaches the reader at, which is how the reader learns its own.
        let peerMac: String
        let name: String
        let tailscaleIp: String
        let lanIp: String
        let port: Int
        /// True for client-only companions (like this Mac) that neither listen on TCP nor handle
        /// relayed calls, SMS, or OTPs.
        let clientOnly: Bool

        init(key: String, mac: String, peerMac: String, name: String, tailscaleIp: String = "",
             lanIp: String = "", port: Int = WifiLink.defaultPort, clientOnly: Bool = false) {
            self.key = key
            self.mac = NetAddress.normalizeMac(mac)
            self.peerMac = NetAddress.normalizeMac(peerMac)
            self.name = WifiSync.clean(name, max: WifiSync.maxName)
            self.tailscaleIp = NetAddress.isTailscaleIp(tailscaleIp) ? tailscaleIp : ""
            self.lanIp = NetAddress.isPrivateLanIp(lanIp) ? lanIp : ""
            self.port = (1...65535).contains(port) ? port : WifiLink.defaultPort
            self.clientOnly = clientOnly
        }
    }

    static func format(_ message: Message) -> String {
        var object: [String: Any] = ["key": message.key, "mac": message.mac,
                                     "peerMac": message.peerMac, "name": message.name,
                                     "tailscaleIp": message.tailscaleIp, "lanIp": message.lanIp,
                                     "port": message.port]
        if message.clientOnly { object["clientOnly"] = true }
        guard let json = try? JSONSerialization.data(withJSONObject: object, options: .sortedKeys),
              let text = String(data: json, encoding: .utf8) else { return "" }
        return prefix + text
    }

    /// Nil unless it is a sync message with a valid key. Odd addresses are dropped, not fatal.
    static func parse(_ line: String) -> Message? {
        let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix(prefix),
              let json = JSONFields(String(trimmed.dropFirst(prefix.count))),
              let key = json.string("key"), WifiCrypto.decodeKey(key) != nil else { return nil }
        return Message(key: key.trimmingCharacters(in: .whitespacesAndNewlines),
                       mac: json.string("mac") ?? "", peerMac: json.string("peerMac") ?? "",
                       name: json.string("name") ?? "",
                       tailscaleIp: json.string("tailscaleIp") ?? "",
                       lanIp: json.string("lanIp") ?? "",
                       port: json.int("port") ?? WifiLink.defaultPort,
                       clientOnly: json.bool("clientOnly") ?? false)
    }

    /// Both sides may start at the same moment, each with a key of its own. Picking the smaller
    /// one makes them agree whichever message lands first. Compared as Java compares strings.
    static func agreeOnKey(mine: String, theirs: String) -> String {
        if WifiCrypto.decodeKey(mine) == nil { return theirs }
        return theirs.utf16.lexicographicallyPrecedes(mine.utf16) ? theirs : mine
    }

    /// What the Mac sends, making a key first if the two never shared one. The Mac listens on no
    /// port and handles no call/SMS/OTP relays, so it marks itself client-only.
    static func begin(_ link: inout WifiLink, phoneAddress: String, localName: String) -> String {
        if WifiCrypto.decodeKey(link.key) == nil {
            link.key = WifiCrypto.encodeKey(WifiCrypto.newKey())
        }
        return format(Message(key: link.key, mac: link.selfMac, peerMac: phoneAddress,
                              name: localName, clientOnly: true))
    }

    /// False when the answer isn't valid, such as from a version that can't sync.
    static func finish(_ link: inout WifiLink, reply: String, nowMs: Int64) -> Bool {
        guard let message = parse(reply) else { return false }
        link.key = agreeOnKey(mine: link.key, theirs: message.key)
        if !message.peerMac.isEmpty { link.selfMac = message.peerMac }
        if !message.name.isEmpty { link.name = message.name }
        // An empty address means "not connected right now", so the last one is still the best.
        if !message.tailscaleIp.isEmpty { link.tailscaleIp = message.tailscaleIp }
        if !message.lanIp.isEmpty { link.lanIp = message.lanIp }
        link.port = message.port
        link.syncedAtMs = nowMs
        return true
    }

    /// One visible line: the name ends up in a notification on the phone.
    static func clean(_ raw: String, max: Int) -> String {
        var text = ""
        var gap = false
        for scalar in raw.unicodeScalars {
            let category = scalar.properties.generalCategory
            if category == .control || category == .format || scalar.value == 0x2028
                || scalar.value == 0x2029 {
                gap = true
                continue
            }
            if gap { text.append(" ") }
            gap = false
            text.unicodeScalars.append(scalar)
        }
        if gap { text.append(" ") }
        text = text.trimmingCharacters(in: .whitespaces)
        guard text.utf16.count > max else { return text }
        // Cut between characters, never through an emoji.
        var clipped = ""
        for character in text {
            if clipped.utf16.count + character.utf16.count > max - 1 { break }
            clipped.append(character)
        }
        return clipped + "…"
    }
}
