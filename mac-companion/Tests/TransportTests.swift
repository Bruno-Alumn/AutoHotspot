// SPDX-License-Identifier: GPL-3.0-only
import Foundation

// Real frames over real sockets on this machine's loopback address, following the Android app's
// WifiPeerTransportTest.java. The phone's side is played by a few lines of Swift here; when a
// JDK is around, InteropTests.swift runs the same client against the Android classes themselves.

let testPhoneMac = "AA:BB:CC:DD:EE:02"
let testMacMac = "AA:BB:CC:DD:EE:01"
private let key = WifiCrypto.newKey()
private let peer = WifiTransport.Peer(mac: testPhoneMac, selfMac: testMacMac, key: key)

/// Accepts connections on 127.0.0.1, reads one line from each and writes back what `answer`
/// returns, or hangs up without a word when that is nil.
final class LineServer {
    let port: Int
    private let stopping = NSLock()
    private var stopped = false
    private let closed = DispatchSemaphore(value: 0)

    init(_ answer: @escaping (String) -> String?) {
        let (listener, port) = LineServer.bound()
        listen(listener, 16)
        self.port = port
        Thread.detachNewThread { [self] in
            while true {
                let client = accept(listener, nil, nil)
                if isStopped || (client < 0 && errno != EINTR && errno != ECONNABORTED) {
                    if client >= 0 { close(client) }
                    close(listener)
                    closed.signal()
                    return
                }
                if client < 0 { continue }
                Thread.detachNewThread {
                    LineServer.prepare(client, timeout: 5)
                    if let line = LineServer.readLine(client), let reply = answer(line) {
                        LineServer.write(client, reply + "\n")
                    }
                    close(client)
                }
            }
        }
    }

    /// Returns once nothing listens on the port any more.
    func stop() {
        stopping.lock()
        let already = stopped
        stopped = true
        stopping.unlock()
        if already { return }
        // Only the accepting thread closes the socket: closed from here, its number could pass
        // to the next server while that thread is still about to accept on it. A connection
        // wakes the thread up.
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        var address = LineServer.loopback(port: port)
        _ = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        close(fd)
        _ = closed.wait(timeout: .now() + 2)
    }

    private var isStopped: Bool {
        stopping.lock()
        defer { stopping.unlock() }
        return stopped
    }

    /// A socket on a free port of this machine, not listening yet.
    private static func bound() -> (socket: Int32, port: Int) {
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        var address = loopback(port: 0)
        var length = socklen_t(MemoryLayout<sockaddr_in>.size)
        withUnsafeMutablePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                _ = bind(fd, $0, length)
                _ = getsockname(fd, $0, &length)
            }
        }
        return (fd, Int(UInt16(bigEndian: address.sin_port)))
    }

    /// A port nothing listens on.
    static func closedPort() -> Int {
        let (fd, port) = bound()
        close(fd)
        return port
    }

    /// Sends one line and returns the line that comes back, or nil when the other side hung up
    /// without a word.
    static func send(_ line: String, toPort port: Int, timeout: Int = 3) -> String? {
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        defer { close(fd) }
        prepare(fd, timeout: timeout)
        var address = loopback(port: port)
        let connected = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard connected == 0 else { return nil }
        write(fd, line + "\n")
        return readLine(fd)
    }

    private static func loopback(port: Int) -> sockaddr_in {
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = UInt16(port).bigEndian
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        return address
    }

    private static func prepare(_ fd: Int32, timeout: Int) {
        var time = timeval(tv_sec: timeout, tv_usec: 0)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &time, socklen_t(MemoryLayout<timeval>.size))
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &yes, socklen_t(MemoryLayout<Int32>.size))
    }

    private static func readLine(_ fd: Int32) -> String? {
        var line = Data()
        var chunk = [UInt8](repeating: 0, count: 64 * 1024)
        while true {
            let count = recv(fd, &chunk, chunk.count, 0)
            if count <= 0 { break }
            line.append(contentsOf: chunk[..<count])
            if let newline = line.firstIndex(of: UInt8(ascii: "\n")) {
                return String(decoding: line[..<newline], as: UTF8.self)
            }
        }
        return line.isEmpty ? nil : String(decoding: line, as: UTF8.self)
    }

    private static func write(_ fd: Int32, _ text: String) {
        var bytes = Array(text.utf8)[...]
        while !bytes.isEmpty {
            let sent = bytes.withUnsafeBytes { Darwin.send(fd, $0.baseAddress, $0.count, 0) }
            if sent <= 0 { return }
            bytes = bytes.dropFirst(sent)
        }
    }
}

/// What a phone does with a frame: WifiPeerTransport.Server.answer, for one key.
final class PretendPhone {
    private(set) var handled: [String] = []
    /// What the phone's clock is ahead of this Mac's by.
    var clockAheadMs: Int64 = 0
    private let key: Data
    private let guardian = WifiCrypto.ReplayGuard()
    private let lock = NSLock()
    private(set) lazy var server = LineServer { [unowned self] in self.answer($0) }

    init(key: Data) {
        self.key = key
    }

    var port: Int { server.port }
    var target: WifiTransport.Target { .host("127.0.0.1", port: port) }

    func answer(_ frame: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        guard let request = WifiCrypto.open(key: key, frame: frame) else { return nil }
        // Both sides hold the same key, so a frame could be bounced back at its sender.
        if request.fromMac.lowercased() != testMacMac.lowercased()
            || request.id.hasPrefix(WifiTransport.replyIdPrefix) { return nil }
        let now = Clock.nowMs() + clockAheadMs
        let reply: String
        if guardian.accept(id: testMacMac + "|" + request.id, ts: request.ts, nowMs: now) {
            handled.append("\(request.fromName)|\(request.payload)")
            reply = request.payload.hasPrefix("ECHO:") ? request.payload
                : request.payload == "PING" ? "PONG:S24" : "OK:" + request.payload
        } else if request.id.hasPrefix(WifiTransport.testIdPrefix),
                  !WifiCrypto.isFresh(ts: request.ts, nowMs: now) {
            reply = WifiTransport.clockSkewReply
        } else {
            return nil
        }
        return try? WifiCrypto.seal(key: key, envelope: .init(
            id: WifiTransport.replyIdPrefix + request.id, ts: now, fromMac: testPhoneMac,
            fromName: "S24", payload: reply))
    }
}

/// Runs an exchange and waits for it. `finished` is false when it never called back.
func ask(_ targets: [WifiTransport.Target], _ peer: WifiTransport.Peer, _ payload: String,
         connect: TimeInterval = 1, read: TimeInterval = 2) -> WifiTransport.Reply? {
    let done = DispatchSemaphore(value: 0)
    var result: WifiTransport.Reply?
    WifiExchange.start(targets: targets, peer: peer, localName: "Mac Tests", payload: payload,
                       connectTimeout: connect, readTimeout: read, callbackQueue: .global()) {
        result = $0
        done.signal()
    }
    expect(done.wait(timeout: .now() + connect + read + 5) == .success, "the exchange never ended")
    return result
}

func probe(_ targets: [WifiTransport.Target], _ peer: WifiTransport.Peer) -> WifiTransport.Probe? {
    let done = DispatchSemaphore(value: 0)
    var result: WifiTransport.Probe?
    WifiExchange.probe(targets: targets, peer: peer, localName: "Mac Tests", connectTimeout: 1,
                       readTimeout: 2, callbackQueue: .global()) {
        result = $0
        done.signal()
    }
    expect(done.wait(timeout: .now() + 8) == .success, "the test of the link never ended")
    return result
}

func transportTests() {
    suite("Wi-Fi transport (loopback)")

    test("asks and answers encrypted") {
        let phone = PretendPhone(key: key)
        defer { phone.server.stop() }
        let reply = try unwrap(ask([phone.target], peer, "PING"))
        expectEqual(reply.payload, "PONG:S24")
        expectEqual(reply.remoteIp, "127.0.0.1")
        expectEqual(phone.handled, ["Mac Tests|PING"])
    }

    test("what goes over the wire is one AHW1 line that only the key opens") {
        var seen: [String] = []
        let server = LineServer {
            seen.append($0)
            return nil
        }
        defer { server.stop() }
        expectNil(ask([.host("127.0.0.1", port: server.port)], peer, "HOTSPOT_ON"))
        let frame = try unwrap(seen.first)
        expect(frame.hasPrefix("AHW1:") && !frame.contains("HOTSPOT_ON"))
        let sent = try unwrap(WifiCrypto.open(key: key, frame: frame))
        expectEqual(sent.payload, "HOTSPOT_ON")
        expectEqual(sent.fromMac, testMacMac)
        expectEqual(sent.fromName, "Mac Tests")
        expect(!sent.id.isEmpty && !sent.id.hasPrefix("re:") && !sent.id.hasPrefix("test:"))
        expect(WifiCrypto.isFresh(ts: sent.ts, nowMs: Clock.nowMs()))
        expectNil(WifiCrypto.open(key: WifiCrypto.newKey(), frame: frame))
    }

    test("carries long texts") {
        let phone = PretendPhone(key: key)
        defer { phone.server.stop() }
        let body = "ECHO:" + String(repeating: "ñ📱", count: 5_000)
        expectEqual(ask([phone.target], peer, body)?.payload, body)
    }

    test("uses whichever address answers") {
        let phone = PretendPhone(key: key)
        defer { phone.server.stop() }
        let nowhere = WifiTransport.Target.host("127.0.0.1", port: LineServer.closedPort())
        let noSuchHost = WifiTransport.Target.host("no-such-host.invalid", port: phone.port)
        expectEqual(ask([nowhere, noSuchHost, phone.target], peer, "PING")?.payload, "PONG:S24")
        expectNil(ask([nowhere], peer, "PING"))
        expectNil(ask([noSuchHost], peer, "PING"))
        expectNil(ask([], peer, "PING"))
        expectNil(ask([.host("", port: phone.port), .host("127.0.0.1", port: 0)], peer, "PING"))
    }

    test("moves on to the next address when the first to open isn't the phone") {
        let phone = PretendPhone(key: key)
        let stranger = LineServer { _ in "HTTP/1.1 400 Bad Request" }
        let mute = LineServer { _ in nil }
        defer { [phone.server, stranger, mute].forEach { $0.stop() } }
        let reply = ask([.host("127.0.0.1", port: stranger.port),
                         .host("127.0.0.1", port: mute.port), phone.target], peer, "PING")
        expectEqual(reply?.payload, "PONG:S24")
        expectEqual(phone.handled, ["Mac Tests|PING"], "asked once, over one connection")
    }

    test("a phone ignores strangers") {
        let phone = PretendPhone(key: key)
        defer { phone.server.stop() }
        let wrongKey = WifiTransport.Peer(mac: testPhoneMac, selfMac: testMacMac,
                                          key: WifiCrypto.newKey())
        expectNil(ask([phone.target], wrongKey, "HOTSPOT_ON"))
        let wrongSender = WifiTransport.Peer(mac: testPhoneMac, selfMac: "AA:BB:CC:DD:EE:09",
                                             key: key)
        expectNil(ask([phone.target], wrongSender, "HOTSPOT_ON"))
        expectNil(LineServer.send("HOTSPOT_ON", toPort: phone.port))
        expectNil(LineServer.send("AHW1:AAAA", toPort: phone.port))
        expect(phone.handled.isEmpty)
    }

    test("a phone ignores a replayed request") {
        let phone = PretendPhone(key: key)
        defer { phone.server.stop() }
        let frame = try WifiCrypto.seal(key: key, envelope: .init(
            id: "1", ts: Clock.nowMs(), fromMac: testMacMac, fromName: "Mac", payload: "RING"))
        let first = LineServer.send(frame, toPort: phone.port)
        expectEqual(WifiTransport.answer(in: first, toRequest: "1", from: peer)?.payload, "OK:RING")
        expectNil(LineServer.send(frame, toPort: phone.port))
        expectEqual(phone.handled, ["Mac|RING"])
    }

    test("a phone ignores an old request") {
        let phone = PretendPhone(key: key)
        defer { phone.server.stop() }
        let old = try WifiCrypto.seal(key: key, envelope: .init(
            id: "1", ts: Clock.nowMs() - WifiCrypto.maxSkewMs - 5_000, fromMac: testMacMac,
            fromName: "Mac", payload: "RING"))
        expectNil(LineServer.send(old, toPort: phone.port))
        expect(phone.handled.isEmpty)
    }

    test("does not take another answer for its own") {
        func attempt(_ forge: @escaping (WifiCrypto.Envelope) -> WifiCrypto.Envelope) -> WifiTransport.Reply? {
            let fake = LineServer { frame in
                guard let request = WifiCrypto.open(key: key, frame: frame) else { return nil }
                return try? WifiCrypto.seal(key: key, envelope: forge(request))
            }
            defer { fake.stop() }
            return ask([.host("127.0.0.1", port: fake.port)], peer, "RING")
        }
        func answer(_ id: String, from: String) -> WifiCrypto.Envelope {
            .init(id: id, ts: Clock.nowMs(), fromMac: from, fromName: "S24", payload: "OK:RING")
        }
        // The real thing, to show the forgeries below fail for the reason given.
        expectEqual(attempt { answer("re:" + $0.id, from: testPhoneMac) }?.payload, "OK:RING")
        // An answer recorded earlier, played back.
        expectNil(attempt { _ in answer("re:earlier", from: testPhoneMac) })
        // The request itself, bounced back.
        expectNil(attempt { $0 })
        // The right id, but sealed as if the Mac had written it.
        expectNil(attempt { answer("re:" + $0.id, from: testMacMac) })
        expectNil(attempt { answer($0.id, from: testPhoneMac) })
    }

    test("gives up on a line that is too long or never ends") {
        let endless = LineServer { _ in String(repeating: "A", count: WifiTransport.maxLineBytes + 1) }
        let slow = LineServer { _ in
            Thread.sleep(forTimeInterval: 3)
            return nil
        }
        defer { [endless, slow].forEach { $0.stop() } }
        expectNil(ask([.host("127.0.0.1", port: endless.port)], peer, "PING"))
        let started = Date()
        expectNil(ask([.host("127.0.0.1", port: slow.port)], peer, "PING", read: 1))
        let took = Date().timeIntervalSince(started)
        expect(took > 0.8 && took < 2.5, "stopped waiting after \(took) s")
    }

    test("a cancelled exchange never calls back") {
        let slow = LineServer { _ in
            Thread.sleep(forTimeInterval: 1)
            return nil
        }
        defer { slow.stop() }
        var calledBack = false
        let exchange = WifiExchange.start(
            targets: [.host("127.0.0.1", port: slow.port)], peer: peer, localName: "Mac",
            payload: "PING", connectTimeout: 1, readTimeout: 1, callbackQueue: .global()) { _ in
            calledBack = true
        }
        Thread.sleep(forTimeInterval: 0.2)
        exchange.cancel()
        Thread.sleep(forTimeInterval: 1.6)
        expect(!calledBack)
    }

    test("a link test says how long the answer took and where it came from") {
        let phone = PretendPhone(key: key)
        defer { phone.server.stop() }
        let found = try unwrap(probe([phone.target], peer))
        expectEqual(found.outcome, .answered)
        expectEqual(found.payload, "PONG:S24")
        expectEqual(found.remoteIp, "127.0.0.1")
        expect(found.roundTripMs >= 0 && found.roundTripMs < 2_000)
        expect(abs(found.clockAheadMs) < 2_000)
        expectEqual(phone.handled, ["Mac Tests|PING"])
    }

    test("a link test tells a wrong clock from a wrong key or address") {
        let phone = PretendPhone(key: key)
        phone.clockAheadMs = 10 * 60_000
        let mute = LineServer { _ in nil }
        defer { [phone.server, mute].forEach { $0.stop() } }

        // Ten minutes apart: the phone accepts nothing, and only a test is told why.
        expectNil(ask([phone.target], peer, "PING"))
        let skewed = try unwrap(probe([phone.target], peer))
        expectEqual(skewed.outcome, .clockSkew)
        expect(abs(skewed.clockAheadMs - 600_000) < 5_000, "\(skewed.clockAheadMs)")
        expect(phone.handled.isEmpty, "nothing is done for a test that fails")

        let wrongKey = WifiTransport.Peer(mac: testPhoneMac, selfMac: testMacMac,
                                          key: WifiCrypto.newKey())
        let silent = try unwrap(probe([.host("127.0.0.1", port: mute.port)], wrongKey))
        expectEqual(silent.outcome, .noAnswer)
        expectEqual(silent.remoteIp, "127.0.0.1")

        let nowhere = try unwrap(probe([.host("127.0.0.1", port: LineServer.closedPort())], peer))
        expectEqual(nowhere.outcome, .unreachable)
        expectEqual(nowhere.remoteIp, "")
    }

    test("releases exchanges promptly when finished or cancelled instead of waiting for readTimeout") {
        let phone = PretendPhone(key: key)
        let slow = LineServer { _ in
            Thread.sleep(forTimeInterval: 2)
            return nil
        }
        defer { [phone.server, slow].forEach { $0.stop() } }

        weak var weakDone: WifiExchange?
        let finished = DispatchSemaphore(value: 0)
        do {
            let ex = WifiExchange.start(
                targets: [phone.target], peer: peer, localName: "Mac", payload: "PING",
                connectTimeout: 5, readTimeout: 20, callbackQueue: .global()) { _ in
                finished.signal()
            }
            weakDone = ex
        }
        expect(finished.wait(timeout: .now() + 3) == .success)
        for _ in 0..<20 where weakDone != nil { Thread.sleep(forTimeInterval: 0.05) }
        expectNil(weakDone, "finished exchange must not stay retained for readTimeout")

        weak var weakCancelled: WifiExchange?
        do {
            let ex = WifiExchange.start(
                targets: [.host("127.0.0.1", port: slow.port)], peer: peer, localName: "Mac",
                payload: "PING", connectTimeout: 5, readTimeout: 20, callbackQueue: .global()) { _ in }
            weakCancelled = ex
            Thread.sleep(forTimeInterval: 0.1)
            ex.cancel()
        }
        for _ in 0..<20 where weakCancelled != nil { Thread.sleep(forTimeInterval: 0.05) }
        expectNil(weakCancelled, "cancelled exchange must not stay retained for readTimeout")
    }

    test("cancel suppresses an already-queued callback on callbackQueue") {
        let phone = PretendPhone(key: key)
        defer { phone.server.stop() }
        let cbQueue = DispatchQueue(label: "test.cancel.race")
        let gate = DispatchSemaphore(value: 0)
        let blocked = DispatchSemaphore(value: 0)
        cbQueue.async {
            blocked.signal()
            _ = gate.wait(timeout: .now() + 5)
        }
        expect(blocked.wait(timeout: .now() + 2) == .success)

        var called = false
        let ex = WifiExchange.start(
            targets: [phone.target], peer: peer, localName: "Mac", payload: "PING",
            connectTimeout: 2, readTimeout: 2, callbackQueue: cbQueue) { _ in
            called = true
        }
        // Wait until the pretend phone has processed and answered the request (so finish() has
        // already enqueued onto cbQueue while cbQueue is blocked).
        for _ in 0..<40 where phone.handled.isEmpty { Thread.sleep(forTimeInterval: 0.02) }
        expectEqual(phone.handled.count, 1)
        Thread.sleep(forTimeInterval: 0.05)
        ex.cancel()
        gate.signal()

        let drained = DispatchSemaphore(value: 0)
        cbQueue.async { drained.signal() }
        expect(drained.wait(timeout: .now() + 2) == .success)
        expect(!called, "cancelled exchange must not deliver a stale queued callback")
    }

    test("blackholed first host fails over within perHostReadCap and total read stays bounded") {
        let phone = PretendPhone(key: key)
        let blackhole1 = LineServer { _ in
            Thread.sleep(forTimeInterval: 4)
            return nil
        }
        let blackhole2 = LineServer { _ in
            Thread.sleep(forTimeInterval: 4)
            return nil
        }
        defer { [phone.server, blackhole1, blackhole2].forEach { $0.stop() } }

        let done = DispatchSemaphore(value: 0)
        var got: WifiTransport.Reply?
        let t0 = Date()
        WifiExchange.start(
            targets: [.host("127.0.0.1", port: blackhole1.port), phone.target],
            peer: peer, localName: "Mac", payload: "PING",
            connectTimeout: 2, readTimeout: 10, perHostReadCap: 0.35,
            callbackQueue: .global()
        ) {
            got = $0
            done.signal()
        }
        expect(done.wait(timeout: .now() + 3) == .success)
        let elapsed = Date().timeIntervalSince(t0)
        expectEqual(got?.payload, "PONG:S24")
        expect(elapsed < 2.0, "blackhole failover should finish well below 10s, took \(elapsed)s")

        // Two silent hosts must stay bounded by readTimeout (0.6s), never 2 x readTimeout.
        let done2 = DispatchSemaphore(value: 0)
        var got2: WifiTransport.Reply?
        let t1 = Date()
        WifiExchange.start(
            targets: [.host("127.0.0.1", port: blackhole1.port),
                      .host("127.0.0.1", port: blackhole2.port)],
            peer: peer, localName: "Mac", payload: "PING",
            connectTimeout: 1, readTimeout: 0.6, perHostReadCap: 0.35,
            callbackQueue: .global()
        ) {
            got2 = $0
            done2.signal()
        }
        expect(done2.wait(timeout: .now() + 3) == .success)
        let elapsed2 = Date().timeIntervalSince(t1)
        expectNil(got2)
        expect(elapsed2 < 1.3, "two blackholes must obey shared readDeadline, took \(elapsed2)s")
    }

    test("the only address that connected isn't cut short by one that failed meanwhile") {
        let phone = PretendPhone(key: key)
        let slow = LineServer { line in
            Thread.sleep(forTimeInterval: 1.8)
            return phone.answer(line)
        }
        defer { [phone.server, slow].forEach { $0.stop() } }
        let done = DispatchSemaphore(value: 0)
        var got: WifiTransport.Reply?
        // 192.0.2.1 is reserved for documentation: it is still being dialed when the question
        // goes out, and has timed out by the time the cap is reached.
        WifiExchange.start(
            targets: [.host("127.0.0.1", port: slow.port), .host("192.0.2.1", port: slow.port)],
            peer: peer, localName: "Mac", payload: "PING",
            connectTimeout: 0.3, readTimeout: 4, perHostReadCap: 1.2,
            callbackQueue: .global()
        ) {
            got = $0
            done.signal()
        }
        expect(done.wait(timeout: .now() + 6) == .success)
        expectEqual(got?.payload, "PONG:S24")
    }

    test("the next address still works after the phone hung up on its idle connection") {
        // Two addresses of one phone, where the path the question took first goes dead. Like the
        // phone, LineServer hangs up on a connection that stays silent for 5 s.
        let phone = PretendPhone(key: key)
        let lock = NSLock()
        var questions = 0
        let answer: (String) -> String? = { line in
            lock.lock()
            questions += 1
            let isFirst = questions == 1
            lock.unlock()
            if isFirst {
                Thread.sleep(forTimeInterval: 12)
                return nil
            }
            return phone.answer(line)
        }
        let addresses = [LineServer(answer), LineServer(answer)]
        defer { ([phone.server] + addresses).forEach { $0.stop() } }
        let done = DispatchSemaphore(value: 0)
        var got: WifiTransport.Reply?
        WifiExchange.start(
            targets: addresses.map { .host("127.0.0.1", port: $0.port) },
            peer: peer, localName: "Mac", payload: "PING",
            connectTimeout: 1, readTimeout: 12, perHostReadCap: 5.7, callbackQueue: .global()
        ) {
            got = $0
            done.signal()
        }
        expect(done.wait(timeout: .now() + 15) == .success)
        expectEqual(got?.payload, "PONG:S24")
        expectEqual(phone.handled, ["Mac|PING"])
    }

    test("asking the next address is the same request, and a second click is another") {
        let lock = NSLock()
        var frames: [WifiCrypto.Envelope] = []
        let phone = PretendPhone(key: key)
        // The first answer of every exchange gets lost on the way back.
        let answer: (String) -> String? = { line in
            lock.lock()
            defer { lock.unlock() }
            if let frame = WifiCrypto.open(key: key, frame: line) { frames.append(frame) }
            return frames.count % 2 == 1 ? nil : phone.answer(line)
        }
        let addresses = [LineServer(answer), LineServer(answer)]
        defer { ([phone.server] + addresses).forEach { $0.stop() } }
        let targets = addresses.map { WifiTransport.Target.host("127.0.0.1", port: $0.port) }
        for _ in 1...2 { expectEqual(ask(targets, peer, "RING")?.payload, "OK:RING") }
        expectEqual(frames.count, 4)
        guard frames.count == 4 else { return }
        expectEqual(Set(frames.map(\.id)).count, 4, "a phone drops a frame id it has seen")
        expect(!frames[0].requestId.isEmpty)
        expectEqual(frames[1].requestId, frames[0].requestId)
        expectEqual(frames[3].requestId, frames[2].requestId)
        expect(frames[2].requestId != frames[0].requestId)
    }

    test("PathChangeFilter triggers only on transitions to a new satisfied interface set") {
        var filter = PathChangeFilter()
        expect(!filter.accept(satisfied: true, interfaces: ["en0"]), "initial snapshot ignored")
        expect(!filter.accept(satisfied: true, interfaces: ["en0"]), "identical snapshot ignored")
        expect(!filter.accept(satisfied: false, interfaces: []), "unsatisfied transition ignored")
        expect(filter.accept(satisfied: true, interfaces: ["en0"]), "re-satisfied triggers")
        expect(filter.accept(satisfied: true, interfaces: ["utun3", "en0"]), "new VPN triggers")
        expect(!filter.accept(satisfied: true, interfaces: ["en0", "utun3"]), "order-insensitive")
    }
}
