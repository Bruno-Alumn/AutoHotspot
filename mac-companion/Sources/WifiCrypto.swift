// SPDX-License-Identifier: GPL-3.0-only
import CryptoKit
import Foundation

/// Swift mirror of the Android app's WifiCrypto.java. Keep the two in step.
///
/// Seals what travels over Wi-Fi or Tailscale with AES-256-GCM, using a key the Mac and the phone
/// agreed on over their Bluetooth pairing. One frame is one line:
/// `AHW1:base64(iv12 | ciphertext | tag16)`.
enum WifiCrypto {
    static let framePrefix = "AHW1:"
    static let keyBytes = 32
    /// How far apart the two clocks may be, and so how long a frame can be replayed.
    static let maxSkewMs: Int64 = 120_000

    private static let ivBytes = 12
    private static let tagBytes = 16

    struct Envelope: Equatable {
        var id: String
        var ts: Int64
        var fromMac: String
        var fromName: String
        var payload: String
        /// The same in every frame that asks one thing, while each frame has its own `id`. Empty
        /// in answers, and from versions that don't send it; those ignore it, too.
        var requestId = ""
    }

    enum SealError: Error {
        case badKey
        case notEncodable
    }

    static func newId() -> String { UUID().uuidString.lowercased() }

    static func newKey() -> Data {
        SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
    }

    static func encodeKey(_ key: Data) -> String { key.base64EncodedString() }

    /// Nil unless it is exactly 256 bits of base64.
    static func decodeKey(_ encoded: String?) -> Data? {
        guard let encoded, let key = decodeBase64(encoded), key.count == keyBytes else { return nil }
        return key
    }

    /// One line without the trailing newline. `nonce` is only ever passed by tests.
    static func seal(key: Data, envelope: Envelope,
                     nonce: AES.GCM.Nonce = AES.GCM.Nonce()) throws -> String {
        guard key.count == keyBytes else { throw SealError.badKey }
        let sealed = try AES.GCM.seal(try encode(envelope), using: SymmetricKey(data: key),
                                      nonce: nonce)
        // A 12-byte nonce always has a combined form: nonce, ciphertext, tag.
        guard let frame = sealed.combined else { throw SealError.notEncodable }
        return framePrefix + frame.base64EncodedString()
    }

    /// Nil when the frame is malformed, was changed on the way or belongs to another key.
    static func open(key: Data?, frame: String?) -> Envelope? {
        guard let key, key.count == keyBytes, let frame, frame.hasPrefix(framePrefix),
              let raw = decodeBase64(String(frame.dropFirst(framePrefix.count))),
              raw.count > ivBytes + tagBytes,
              let box = try? AES.GCM.SealedBox(combined: raw),
              let plain = try? AES.GCM.open(box, using: SymmetricKey(data: key)),
              let text = String(data: plain, encoding: .utf8),
              let json = JSONFields(text),
              let id = json.exactString("id"), let ts = json.double("ts"),
              ts.isFinite, abs(ts) < 9e15,
              let payload = json.exactString("payload") else { return nil }
        return Envelope(id: id, ts: Int64(ts), fromMac: json.string("fromMac") ?? "",
                        fromName: json.string("fromName") ?? "", payload: payload,
                        requestId: json.string("req") ?? "")
    }

    static func isFresh(ts: Int64, nowMs: Int64) -> Bool {
        let minTs = nowMs < Int64.min + maxSkewMs ? Int64.min : nowMs - maxSkewMs
        let maxTs = nowMs > Int64.max - maxSkewMs ? Int64.max : nowMs + maxSkewMs
        return ts >= minTs && ts <= maxTs
    }

    /// The same keys in the same order as Android writes them.
    private static func encode(_ envelope: Envelope) throws -> Data {
        var fields: [(String, Any)] = [("id", envelope.id), ("ts", NSNumber(value: envelope.ts)),
                                       ("fromMac", envelope.fromMac),
                                       ("fromName", envelope.fromName),
                                       ("payload", envelope.payload)]
        if !envelope.requestId.isEmpty { fields.append(("req", envelope.requestId)) }
        var json = Data("{".utf8)
        for (index, field) in fields.enumerated() {
            guard let value = try? JSONSerialization.data(withJSONObject: field.1,
                                                          options: .fragmentsAllowed) else {
                throw SealError.notEncodable
            }
            json.append(Data("\(index == 0 ? "" : ",")\"\(field.0)\":".utf8))
            json.append(value)
        }
        json.append(Data("}".utf8))
        return json
    }

    /// Like java.util.Base64's decoder: spaces around it and missing padding are fine.
    private static func decodeBase64(_ text: String) -> Data? {
        var trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty { return nil }
        let remainder = trimmed.count % 4
        if !trimmed.hasSuffix("="), remainder == 2 || remainder == 3 {
            trimmed.append(String(repeating: "=", count: 4 - remainder))
        }
        return Data(base64Encoded: trimmed)
    }

    /// Lets every id through once, and nothing outside the allowed clock difference. A phone
    /// uses one to drop a recorded request that is sent again; the Mac only sends requests, and
    /// tells a recorded reply from a real one by the request id the reply carries.
    final class ReplayGuard {
        private static let maxIds = 4096
        private var order: [String] = []
        /// Id to the time its frame stops being fresh, after which age alone rejects it.
        private var seen: [String: Int64] = [:]
        private let save: (String) -> Void
        private let lock = NSLock()

        /// `save` runs before a frame is let through, with what to pass as `saved` next time.
        init(saved: String = "", save: @escaping (String) -> Void = { _ in }) {
            self.save = save
            for line in saved.split(separator: "\n") {
                guard let space = line.firstIndex(of: " "), space > line.startIndex,
                      let until = Int64(line[..<space]) else { continue }
                let id = String(line[line.index(after: space)...])
                guard !id.isEmpty, !id.contains("\r") else { continue }
                if seen[id] == nil {
                    if order.count >= Self.maxIds { seen[order.removeFirst()] = nil }
                    order.append(id)
                }
                seen[id] = until
            }
        }

        func accept(id: String?, ts: Int64, nowMs: Int64) -> Bool {
            lock.lock()
            defer { lock.unlock() }
            guard let id, !id.isEmpty, !id.contains("\n"), !id.contains("\r"),
                  WifiCrypto.isFresh(ts: ts, nowMs: nowMs) else { return false }
            order.removeAll { key in
                guard let until = seen[key], until < nowMs else { return false }
                seen[key] = nil
                return true
            }
            if seen[id] != nil { return false }
            if order.count >= Self.maxIds { seen[order.removeFirst()] = nil }
            let until = ts > Int64.max - WifiCrypto.maxSkewMs
                ? Int64.max : ts + WifiCrypto.maxSkewMs
            seen[id] = until
            order.append(id)
            save(order.map { "\(seen[$0] ?? 0) \($0)\n" }.joined())
            return true
        }
    }
}
