// SPDX-License-Identifier: GPL-3.0-only
import Foundation

// The Mac's side against the Android app's own classes: HotspotProtocol, WifiCrypto and
// WifiPeerTransport, compiled as they are by test.sh and run on a desktop JVM by
// Tests/interop/InteropPhone.java. Skipped when there is no JDK or Android SDK to do that with.

/// The Java process, spoken to one line at a time.
private final class JavaPhone {
    private(set) var port = 0
    private let process = Process()
    private let input = Pipe()
    private let lines = NSCondition()
    private var pending: [String] = []
    private var ended = false

    init?(java: String, classpath: String, key: Data, macMac: String, phoneMac: String) {
        let output = Pipe()
        process.executableURL = URL(fileURLWithPath: java)
        process.arguments = ["-cp", classpath, "io.github.brunoalumn.autohotspot.InteropPhone",
                             WifiCrypto.encodeKey(key), macMac, phoneMac]
        process.standardInput = input
        process.standardOutput = output
        do {
            try process.run()
        } catch {
            return nil
        }
        let handle = output.fileHandleForReading
        Thread.detachNewThread { [lines, weak self] in
            var buffer = Data()
            while true {
                let chunk = handle.availableData
                lines.lock()
                if chunk.isEmpty {
                    self?.ended = true
                } else {
                    buffer.append(chunk)
                    while let newline = buffer.firstIndex(of: UInt8(ascii: "\n")) {
                        self?.pending.append(String(decoding: buffer[..<newline], as: UTF8.self))
                        buffer = Data(buffer[buffer.index(after: newline)...])
                    }
                }
                lines.broadcast()
                lines.unlock()
                if chunk.isEmpty { return }
            }
        }
        guard let first = Self.next(lines, { [weak self] in self?.take() }, timeout: 20),
              first.hasPrefix("PORT "), let number = Int(first.dropFirst(5)), number > 0 else {
            process.terminate()
            return nil
        }
        port = number
    }

    /// One command of InteropPhone's, and the line it answers with.
    func command(_ fields: String...) -> String? {
        input.fileHandleForWriting.write(Data((fields.joined(separator: "\t") + "\n").utf8))
        return Self.next(lines, { [weak self] in self?.take() }, timeout: 10)
    }

    func stop() {
        try? input.fileHandleForWriting.close()
        process.terminate()
    }

    private func take() -> String?? {
        if !pending.isEmpty { return .some(pending.removeFirst()) }
        return ended ? .some(nil) : nil
    }

    /// Waits for the next line. Nil when the process ended or said nothing in time.
    private static func next(_ lines: NSCondition, _ take: () -> String??,
                             timeout: TimeInterval) -> String? {
        let deadline = Date().addingTimeInterval(timeout)
        lines.lock()
        defer { lines.unlock() }
        while true {
            if let line = take() { return line }
            if !lines.wait(until: deadline) { return nil }
        }
    }
}

func interopTests() {
    suite("Against the Android app's own classes")

    let environment = ProcessInfo.processInfo.environment
    guard let java = environment["AUTOHOTSPOT_INTEROP_JAVA"], !java.isEmpty,
          let classpath = environment["AUTOHOTSPOT_INTEROP_CLASSPATH"], !classpath.isEmpty else {
        skip("everything here", because: "test.sh found no JDK, Android SDK or built Android app")
        return
    }
    let key = WifiCrypto.newKey()
    let peer = WifiTransport.Peer(mac: testPhoneMac, selfMac: testMacMac, key: key)
    guard let phone = JavaPhone(java: java, classpath: classpath, key: key,
                                macMac: testMacMac, phoneMac: testPhoneMac) else {
        test("the Android classes start") { expect(false, "InteropPhone gave no port") }
        return
    }
    defer { phone.stop() }
    let target = WifiTransport.Target.host("127.0.0.1", port: phone.port)

    /// Sends a frame of this Mac's making straight to the Android server.
    func send(id: String, ts: Int64, payload: String) throws -> WifiCrypto.Envelope? {
        let frame = try WifiCrypto.seal(key: key, envelope: .init(
            id: id, ts: ts, fromMac: testMacMac, fromName: "Mac", payload: payload))
        return WifiCrypto.open(key: key, frame: LineServer.send(frame, toPort: phone.port))
    }

    test("Android's server answers this Mac's encrypted PING") {
        let reply = try unwrap(ask([target], peer, "PING"))
        expectEqual(reply.payload, "PONG:Java Phone")
        expectEqual(reply.remoteIp, "127.0.0.1")
        expectEqual(phone.command("handled"), "Mac Tests|PING")
    }

    test("STATUS as Android writes it reads back whole, with net, sig and cyc") {
        let reply = try unwrap(ask([target], peer, "STATUS"))
        expect(reply.payload.hasPrefix("STATUS:{"), reply.payload)
        let status = try unwrap(HostStatus(response: reply.payload, nowMs: 1_000))
        expectEqual(status.hostName, "Java Phone")
        expect(status.planEnabled && status.usageAccessGranted)
        expectEqual(status.remainingGb, 42.35)
        expectEqual(status.totalGb, 150)
        expectEqual(status.daysLeft, 12)
        expectEqual(status.batteryPct, 81)
        expect(status.charging)
        expectEqual(status.cycleDays, 30)
        expectEqual(status.netType, "5G")
        expectEqual(status.signalBars, 4, "Android clamps 7 bars to 4 before sending")
        expect(!status.needsKey)
        expectNil(status.hotspotOnAgeMs)
        expectEqual(status.updatedAtMs, 1_000)
        expectEqual(PhoneText.data(status, fresh: true, nowMs: 1_000),
                    "42.4 GB left · 3.5 GB/day · 12 of 30 days left")
    }

    test("Android answers every command the Mac sends") {
        for (command, answer) in [(HotspotCommand.on, "OK:HOTSPOT_ON"), (.off, "OK:HOTSPOT_OFF"),
                                  (.ring, "OK:RING")] {
            let reply = try unwrap(ask([target], peer, command.rawValue))
            expectEqual(reply.payload, answer)
            expect(command.isSuccess(reply.payload))
        }
        expectEqual(ask([target], peer, "SELF_DESTRUCT")?.payload, "ERR:UNKNOWN_COMMAND")
        let afterWake = try unwrap(HostStatus(response: try unwrap(ask([target], peer, "STATUS")).payload,
                                              nowMs: 2_000))
        expect(afterWake.hotspotOnAgeMs != nil && afterWake.hotspotOnAgeMs! >= 0
               && afterWake.hotspotOnAgeMs! < 10_000,
               "Android STATUS reports onAge after HOTSPOT_ON: \(String(describing: afterWake.hotspotOnAgeMs))")
    }

    test("Android does a command once when its first answer was lost, and again on a second click") {
        let before = phone.command("handled") ?? ""
        let lock = NSLock()
        var questions = 0
        let path: (String) -> String? = { line in
            let answer = LineServer.send(line, toPort: phone.port)
            lock.lock()
            defer { lock.unlock() }
            questions += 1
            return questions % 2 == 1 ? nil : answer
        }
        let addresses = [LineServer(path), LineServer(path)]
        defer { addresses.forEach { $0.stop() } }
        let targets = addresses.map { WifiTransport.Target.host("127.0.0.1", port: $0.port) }
        expectEqual(ask(targets, peer, "RING")?.payload, "OK:RING")
        expectEqual(questions, 2)
        expectEqual(phone.command("handled"), before + "\tMac Tests|RING")
        expectEqual(ask(targets, peer, "RING")?.payload, "OK:RING")
        expectEqual(phone.command("handled"), before + "\tMac Tests|RING\tMac Tests|RING")
    }

    test("a retried HOTSPOT_OFF with the same request id is deduplicated by Android") {
        let before = phone.command("handled") ?? ""
        let reqId = WifiCrypto.newId()
        func sendOff() -> WifiTransport.Reply? {
            let done = DispatchSemaphore(value: 0)
            var got: WifiTransport.Reply?
            WifiExchange.start(targets: [target], peer: peer, localName: "Mac Tests",
                               payload: "HOTSPOT_OFF", connectTimeout: 2, readTimeout: 4,
                               requestId: reqId, callbackQueue: .global()) {
                got = $0
                done.signal()
            }
            _ = done.wait(timeout: .now() + 5)
            return got
        }
        expectEqual(sendOff()?.payload, "OK:HOTSPOT_OFF")
        expectEqual(sendOff()?.payload, "OK:HOTSPOT_OFF")
        expectEqual(phone.command("handled"), before + "\tMac Tests|HOTSPOT_OFF",
                    "same requestId across retries must execute HOTSPOT_OFF once")
    }

    test("long texts survive both ways") {
        let body = "ECHO:" + String(repeating: "ñ📱 \"quoted\" </tag> \\ ", count: 1_500)
        expectEqual(ask([target], peer, body)?.payload, body)
    }

    test("Android ignores a wrong key and a stranger's address") {
        let before = phone.command("handled")
        let wrongKey = WifiTransport.Peer(mac: testPhoneMac, selfMac: testMacMac,
                                          key: WifiCrypto.newKey())
        expectNil(ask([target], wrongKey, "HOTSPOT_ON"))
        let stranger = WifiTransport.Peer(mac: testPhoneMac, selfMac: "AA:BB:CC:DD:EE:09", key: key)
        expectNil(ask([target], stranger, "HOTSPOT_ON"))
        expectNil(LineServer.send("HOTSPOT_ON", toPort: phone.port))
        expectEqual(phone.command("handled"), before)
    }

    test("Android takes a request once, and not an old one") {
        let before = phone.command("handled")
        let frame = try WifiCrypto.seal(key: key, envelope: .init(
            id: "once-1", ts: Clock.nowMs(), fromMac: testMacMac.lowercased(), fromName: "Mac",
            payload: "RING"))
        let first = LineServer.send(frame, toPort: phone.port)
        expectEqual(WifiTransport.answer(in: first, toRequest: "once-1", from: peer)?.payload,
                    "OK:RING")
        expectNil(LineServer.send(frame, toPort: phone.port), "a replay")
        expectNil(try send(id: "old-1", ts: Clock.nowMs() - WifiCrypto.maxSkewMs - 5_000,
                           payload: "RING"))
        expectNil(try send(id: "re:bounced", ts: Clock.nowMs(), payload: "RING"))
        expectEqual(phone.command("handled"), (before ?? "") + "\tMac|RING")
    }

    test("a link test reaches Android") {
        let found = try unwrap(probe([target], peer))
        expectEqual(found.outcome, .answered)
        expectEqual(found.payload, "PONG:Java Phone")
        expectEqual(found.remoteIp, "127.0.0.1")
        expect(abs(found.clockAheadMs) < 2_000, "\(found.clockAheadMs)")
    }

    if phone.command("has", "ERR_CLOCK_SKEW") == "yes" {
        test("Android tells a test, and only a test, that the clocks are apart") {
            let late = Clock.nowMs() - 10 * 60_000
            let told = try unwrap(try send(id: "test:skew-1", ts: late, payload: "PING"))
            expectEqual(told.payload, WifiTransport.clockSkewReply)
            expectEqual(told.id, "re:test:skew-1")
            expectEqual(told.fromMac.uppercased(), testPhoneMac)
            // Replaying the exact stale test frame is dropped after the single skew notice.
            expectNil(try send(id: "test:skew-1", ts: late, payload: "PING"))
            expectNil(try send(id: "skew-2", ts: late, payload: "PING"))
        }
    } else {
        skip("Android tells a test that the clocks are apart",
             because: "these Android sources are from before the link test")
    }

    test("what Android seals, the Mac opens") {
        let ts = Clock.nowMs()
        for (name, payload) in [("Galaxy S24", "PONG:Galaxy S24"),
                                ("Téléphone \"de\" Ana 📱", "STATUS:{\"host\":\"a/b\",\"remGb\":1.5}"),
                                ("", "ECHO:</script> \\ back\\slash é")] {
            let frame = try unwrap(phone.command("seal", "re:abc", String(ts), testPhoneMac, name,
                                                 payload))
            expect(frame.hasPrefix("AHW1:"), frame)
            let opened = try unwrap(WifiCrypto.open(key: key, frame: frame), frame)
            expectEqual(opened, .init(id: "re:abc", ts: ts, fromMac: testPhoneMac, fromName: name,
                                      payload: payload))
            expectNil(WifiCrypto.open(key: WifiCrypto.newKey(), frame: frame))
        }
    }

    test("what the Mac seals, Android opens") {
        let ts = Clock.nowMs()
        for (name, payload) in [("Mac", "STATUS"), ("MacBook \"Pro\" de Ñandú 💻", "HOTSPOT_ON"),
                                ("Mac/Studio \\ </x>", "ECHO:{\"a\":[1,2.5,true,null]}")] {
            let frame = try WifiCrypto.seal(key: key, envelope: .init(
                id: "id-1", ts: ts, fromMac: testMacMac, fromName: name, payload: payload))
            expectEqual(phone.command("open", frame),
                        ["id-1", String(ts), testMacMac, name, payload].joined(separator: "\t"))
        }
        let other = try WifiCrypto.seal(key: WifiCrypto.newKey(), envelope: .init(
            id: "id-1", ts: ts, fromMac: testMacMac, fromName: "Mac", payload: "STATUS"))
        expectEqual(phone.command("open", other), "null")
    }

    test("WIFI_SYNC round-trips between Swift and Android's WifiPeerStore with agreeOnKey parity") {
        var link = WifiLink()
        let beginLine = WifiSync.begin(&link, phoneAddress: "11-22-33-44-55-66",
                                       localName: "Bruno's Mac")
        let resp = try unwrap(phone.command("sync", beginLine, ""))
        let parts = resp.split(separator: "\t", omittingEmptySubsequences: false).map(String.init)
        expectEqual(parts.count, 3)
        expectEqual(parts[0], "true", "Android must see clientOnly=true from Mac WIFI_SYNC")
        expectEqual(parts[1], link.key)
        expect(WifiSync.finish(&link, reply: parts[2], nowMs: Clock.nowMs()))
        expect(link.isSynced && link.isUsable)
        expectEqual(link.selfMac, testMacMac)
        expectEqual(link.hosts, ["192.168.1.30", "100.101.1.2"])

        // Tie-break parity on Java UTF-16 order (+ < / < 0 < A < a).
        let baseKey = WifiCrypto.encodeKey(WifiCrypto.newKey())
        let plusKey = "+" + baseKey.dropFirst()
        let slashKey = "/" + baseKey.dropFirst()
        let zKey = "z" + baseKey.dropFirst()
        for (macKey, phoneKey) in [(zKey, plusKey), (plusKey, slashKey), (slashKey, zKey)] {
            var tieLink = WifiLink()
            tieLink.key = macKey
            let line = WifiSync.begin(&tieLink, phoneAddress: "11-22-33-44-55-66", localName: "Mac")
            let tieResp = try unwrap(phone.command("sync", line, phoneKey))
            let tieParts = tieResp.split(separator: "\t", omittingEmptySubsequences: false)
                .map(String.init)
            let expected = WifiSync.agreeOnKey(mine: macKey, theirs: phoneKey)
            expectEqual(tieParts[1], expected, "Swift and Java agreeOnKey must pick identical key")
            expect(WifiSync.finish(&tieLink, reply: tieParts[2], nowMs: Clock.nowMs()))
            expectEqual(tieLink.key, expected)
        }
    }
}
