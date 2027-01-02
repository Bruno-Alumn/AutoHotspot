// SPDX-License-Identifier: GPL-3.0-only
import CryptoKit
import Foundation

// The same cases as the Android app's WifiCryptoTest.java, plus a frame made by Java's own
// AES/GCM/NoPadding to pin the layout down from the other side.

private let now: Int64 = 1_790_000_000_000
private let key = WifiCrypto.newKey()

private func envelope() -> WifiCrypto.Envelope {
    WifiCrypto.Envelope(id: "id-1", ts: now, fromMac: "AA:BB:CC:DD:EE:01",
                        fromName: "Móvil \"Ñ\" 📱", payload: "SMS_IN:{\"body\":\"línea 1\\nlínea 2\"}")
}

private func raw(_ frame: String) -> Data {
    Data(base64Encoded: String(frame.dropFirst(5))) ?? Data()
}

private func frame(_ raw: Data) -> String { "AHW1:" + raw.base64EncodedString() }

func cryptoTests() {
    suite("WifiCrypto (AES-256-GCM, AHW1 frames)")

    test("round-trips everything in the envelope") {
        let sealed = try WifiCrypto.seal(key: key, envelope: envelope())
        expect(sealed.hasPrefix("AHW1:"))
        expect(!sealed.contains("\n"))
        expectEqual(WifiCrypto.open(key: key, frame: sealed), envelope())
    }

    test("a frame is IV, then ciphertext, then tag") {
        let sealed = try WifiCrypto.seal(key: key, envelope: .init(
            id: "i", ts: 1, fromMac: "m", fromName: "n", payload: "p"))
        let plain = "{\"id\":\"i\",\"ts\":1,\"fromMac\":\"m\",\"fromName\":\"n\",\"payload\":\"p\"}"
        expectEqual(raw(sealed).count, 12 + plain.utf8.count + 16)
    }

    test("matches a frame sealed by Java's AES/GCM/NoPadding, byte for byte") {
        // Made by Tests/interop/InteropPhone.java ("vector") with the key 00…1f, the IV 64…6f
        // and the plaintext Android's JSONObject writes for this envelope.
        let javaFrame = "AHW1:ZGVmZ2hpamtsbW5vMzm3AlvTdPVfFnLZ+ElIiTHgPDu8VcNCl+GceMuTlXi4yyayI3/WZZ7R"
            + "Qh28A/CNWWHbpBoOBRK/tJbm3qOJqG7+tGOYKlZgqVXPDnDpEbpGu45oheV9WUxAFOhZYy8o4h7zGkl3mi3n"
            + "u4qQ8S/Fv796ku2rd40wpzQvTguFdQ=="
        let fixedKey = Data((0..<32).map { UInt8($0) })
        let sent = WifiCrypto.Envelope(id: "kat-1", ts: now, fromMac: "AA:BB:CC:DD:EE:01",
                                       fromName: "Mac \"Ñ\" 📱", payload: "STATUS")
        expectEqual(WifiCrypto.open(key: fixedKey, frame: javaFrame), sent)
        let nonce = try AES.GCM.Nonce(data: Data((100..<112).map { UInt8($0) }))
        expectEqual(try WifiCrypto.seal(key: fixedKey, envelope: sent, nonce: nonce), javaFrame)
    }

    test("the same message never looks the same") {
        let first = try WifiCrypto.seal(key: key, envelope: envelope())
        let second = try WifiCrypto.seal(key: key, envelope: envelope())
        expect(first != second)
        expect(raw(first).prefix(12) != raw(second).prefix(12), "the IV must be fresh")
    }

    test("nothing readable is sent") {
        let bytes = raw(try WifiCrypto.seal(key: key, envelope: envelope()))
        let text = String(decoding: bytes, as: UTF8.self) + String(bytes.map { Character(UnicodeScalar($0)) })
        expect(!text.contains("SMS_IN"))
        expect(!text.contains("AA:BB"))
    }

    test("rejects a change to any byte") {
        var bytes = raw(try WifiCrypto.seal(key: key, envelope: envelope()))
        for index in bytes.indices {
            bytes[index] ^= 1
            expectNil(WifiCrypto.open(key: key, frame: frame(bytes)), "byte \(index)")
            bytes[index] ^= 1
        }
        expectEqual(WifiCrypto.open(key: key, frame: frame(bytes))?.id, "id-1")
    }

    test("rejects a frame that was cut short or added to") {
        let bytes = raw(try WifiCrypto.seal(key: key, envelope: envelope()))
        expectNil(WifiCrypto.open(key: key, frame: frame(bytes.dropLast())))
        expectNil(WifiCrypto.open(key: key, frame: frame(bytes.dropFirst())))
        expectNil(WifiCrypto.open(key: key, frame: frame(bytes + Data([0]))))
    }

    test("rejects another key") {
        let sealed = try WifiCrypto.seal(key: key, envelope: envelope())
        expectNil(WifiCrypto.open(key: WifiCrypto.newKey(), frame: sealed))
        expectNil(WifiCrypto.open(key: nil, frame: sealed))
        expectNil(WifiCrypto.open(key: key.prefix(16), frame: sealed))
    }

    test("rejects malformed frames") {
        let good = try WifiCrypto.seal(key: key, envelope: envelope())
        let frames: [String?] = [nil, "", "AHW1:", "AHW1:!!!", "AHW1:AAAA", "PING",
                                 String(good.dropFirst(5)), "AHW2:" + good.dropFirst(5),
                                 String(good.dropLast(8)), "ahw1:" + good.dropFirst(5)]
        for candidate in frames {
            expectNil(WifiCrypto.open(key: key, frame: candidate), candidate ?? "nil")
        }
    }

    test("rejects an authentic frame that isn't an envelope") {
        func sealed(_ plain: String) throws -> String {
            let box = try AES.GCM.seal(Data(plain.utf8), using: SymmetricKey(data: key))
            return frame(try unwrap(box.combined))
        }
        expectNil(WifiCrypto.open(key: key, frame: try sealed("not json")))
        expectNil(WifiCrypto.open(key: key, frame: try sealed("[1,2]")))
        expectNil(WifiCrypto.open(key: key, frame: try sealed("{\"ts\":1,\"payload\":\"p\"}")))
        expectNil(WifiCrypto.open(key: key, frame: try sealed("{\"id\":\"i\",\"payload\":\"p\"}")))
        expectNil(WifiCrypto.open(key: key, frame: try sealed("{\"id\":\"i\",\"ts\":1}")))
        expectNil(WifiCrypto.open(key: key, frame: try sealed("{\"id\":123,\"ts\":1,\"payload\":\"p\"}")))
        expectNil(WifiCrypto.open(key: key, frame: try sealed("{\"id\":\"i\",\"ts\":1,\"payload\":true}")))
        // The sender's address and name are optional, as on Android.
        expectEqual(WifiCrypto.open(key: key, frame: try sealed("{\"id\":\"i\",\"ts\":1,\"payload\":\"p\"}")),
                    .init(id: "i", ts: 1, fromMac: "", fromName: "", payload: "p"))
    }

    test("opens frames whether or not the base64 is padded or has spaces around it") {
        // Cover all three raw-byte length classes mod 3: 0, 1 (needs ==), and 2 (needs =).
        for suffix in ["", "a", "ab"] {
            var env = envelope()
            env.payload += suffix
            let sealed = try WifiCrypto.seal(key: key, envelope: env)
            expectEqual(WifiCrypto.open(key: key, frame: sealed + " \r"), env, "padded '\(suffix)'")
            let unpadded = sealed.replacingOccurrences(of: "=", with: "")
            expectEqual(WifiCrypto.open(key: key, frame: unpadded), env, "unpadded '\(suffix)'")
            if sealed.hasSuffix("==") {
                // Single '=' where '==' is required must be rejected as malformed padding.
                expectNil(WifiCrypto.open(key: key, frame: String(sealed.dropLast())))
            }
        }
    }

    test("keys are exactly 256 bits") {
        expectEqual(key.count, 32)
        expectEqual(WifiCrypto.decodeKey(WifiCrypto.encodeKey(key)), key)
        expectEqual(WifiCrypto.decodeKey(" " + WifiCrypto.encodeKey(key) + "\n"), key)
        expectNil(WifiCrypto.decodeKey(WifiCrypto.encodeKey(Data(count: 16))))
        expectNil(WifiCrypto.decodeKey(WifiCrypto.encodeKey(Data(count: 33))))
        expectNil(WifiCrypto.decodeKey("not base64!"))
        expectNil(WifiCrypto.decodeKey(""))
        expectNil(WifiCrypto.decodeKey(nil))
        expect(WifiCrypto.newKey() != WifiCrypto.newKey())
        expect((try? WifiCrypto.seal(key: Data(count: 16), envelope: envelope())) == nil)
    }

    test("ids are unique and never look like a reply") {
        let ids = Set((0..<200).map { _ in WifiCrypto.newId() })
        expectEqual(ids.count, 200)
        expect(!ids.contains { $0.hasPrefix("re:") || $0.isEmpty })
    }

    // Replay: what a phone does with a request it has seen, and the Mac with a recorded reply.

    test("accepts two minutes of clock difference either way") {
        let guardian = WifiCrypto.ReplayGuard()
        expect(guardian.accept(id: "a", ts: now - 120_000, nowMs: now))
        expect(guardian.accept(id: "b", ts: now + 120_000, nowMs: now))
        expect(!guardian.accept(id: "c", ts: now - 120_001, nowMs: now))
        expect(!guardian.accept(id: "d", ts: now + 120_001, nowMs: now))
        expect(!guardian.accept(id: "", ts: now, nowMs: now))
        expect(!guardian.accept(id: nil, ts: now, nowMs: now))
        expect(!guardian.accept(id: "bad\nid", ts: now, nowMs: now))
        expect(!guardian.accept(id: "bad\rid", ts: now, nowMs: now))
        expect(WifiCrypto.isFresh(ts: now, nowMs: now))
        expect(!WifiCrypto.isFresh(ts: now - 120_001, nowMs: now))
    }

    test("a frame never gets through twice") {
        let guardian = WifiCrypto.ReplayGuard()
        // Stamped by a fast clock, so it stays fresh for four minutes here.
        let ts = now + 120_000
        expect(guardian.accept(id: "a", ts: ts, nowMs: now))
        for later in stride(from: Int64(0), through: 300_000, by: 1_000) {
            expect(!guardian.accept(id: "a", ts: ts, nowMs: now + later), "after \(later)")
        }
        expect(guardian.accept(id: "b", ts: now, nowMs: now))
    }

    test("a restart does not forget frames") {
        var saved = ""
        expect(WifiCrypto.ReplayGuard(saved: "") { saved = $0 }.accept(id: "a", ts: now, nowMs: now))
        expectEqual(saved, "\(now + 120_000) a\n")
        let restarted = WifiCrypto.ReplayGuard(saved: saved)
        expect(!restarted.accept(id: "a", ts: now, nowMs: now + 1_000))
        expect(restarted.accept(id: "b", ts: now, nowMs: now + 1_000))
        expect(WifiCrypto.ReplayGuard(saved: "junk\nx y\n").accept(id: "a", ts: now, nowMs: now))
    }

    test("the guard forgets the oldest id once it holds 4096") {
        let guardian = WifiCrypto.ReplayGuard()
        for index in 0..<4096 { expect(guardian.accept(id: "id-\(index)", ts: now, nowMs: now)) }
        expect(!guardian.accept(id: "id-0", ts: now, nowMs: now))
        expect(guardian.accept(id: "one-more", ts: now, nowMs: now))
        expect(guardian.accept(id: "id-0", ts: now, nowMs: now), "pushed out, so it is new again")
        expect(!guardian.accept(id: "id-4095", ts: now, nowMs: now))
    }

    test("handles extreme timestamps and caps bloated persisted replay state") {
        expect(WifiCrypto.isFresh(ts: Int64.max, nowMs: Int64.max))
        expect(!WifiCrypto.isFresh(ts: 0, nowMs: Int64.max))
        expect(WifiCrypto.isFresh(ts: Int64.min, nowMs: Int64.min))
        expect(!WifiCrypto.isFresh(ts: 0, nowMs: Int64.min))

        let bloated = (0..<4200).map { "\(now + 120_000) id-\($0)" }.joined(separator: "\n")
            + "\n\(now + 120_000) \n\(now + 120_000) bad\rid\n"
        let guardian = WifiCrypto.ReplayGuard(saved: bloated)
        expect(!guardian.accept(id: "id-4199", ts: now, nowMs: now), "newest persisted ids stay blocked")
        expect(guardian.accept(id: "id-0", ts: now, nowMs: now), "entries beyond 4096 were trimmed on load")

        let maxGuard = WifiCrypto.ReplayGuard()
        expect(maxGuard.accept(id: "edge-max", ts: Int64.max, nowMs: Int64.max))
        expect(!maxGuard.accept(id: "edge-max", ts: Int64.max, nowMs: Int64.max),
               "saturated expiry must stay blocked without overflow")
    }

    test("a reply only counts for the request it answers") {
        let phone = "AA:BB:CC:DD:EE:02"
        let mac = "AA:BB:CC:DD:EE:01"
        let peer = WifiTransport.Peer(mac: phone, selfMac: mac, key: key)
        func reply(id: String, from: String, ts: Int64 = now, with sealKey: Data = key) throws -> String {
            try WifiCrypto.seal(key: sealKey, envelope: .init(id: id, ts: ts, fromMac: from,
                                                              fromName: "S24", payload: "OK:RING"))
        }
        expectEqual(WifiTransport.answer(in: try reply(id: "re:42", from: phone), toRequest: "42",
                                         from: peer)?.payload, "OK:RING")
        // Android compares addresses without regard to case.
        expectEqual(WifiTransport.answer(in: try reply(id: "re:42", from: phone.lowercased()),
                                         toRequest: "42", from: peer)?.payload, "OK:RING")
        // A reply recorded earlier and played back at a later request.
        expectNil(WifiTransport.answer(in: try reply(id: "re:41", from: phone), toRequest: "42",
                                       from: peer))
        // The Mac's own request bounced back: same key, but not a reply and not from the phone.
        expectNil(WifiTransport.answer(in: try reply(id: "42", from: mac), toRequest: "42", from: peer))
        expectNil(WifiTransport.answer(in: try reply(id: "re:42", from: mac), toRequest: "42",
                                       from: peer))
        expectNil(WifiTransport.answer(in: try reply(id: "re:42", from: ""), toRequest: "42",
                                       from: peer))
        // Sealed with a key the Mac doesn't share with this phone.
        expectNil(WifiTransport.answer(in: try reply(id: "re:42", from: phone,
                                                     with: WifiCrypto.newKey()),
                                       toRequest: "42", from: peer))
        expectNil(WifiTransport.answer(in: "OK:RING", toRequest: "42", from: peer))
        expectNil(WifiTransport.answer(in: nil, toRequest: "42", from: peer))
    }
}
