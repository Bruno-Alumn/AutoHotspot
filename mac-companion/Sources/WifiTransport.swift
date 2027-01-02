// SPDX-License-Identifier: GPL-3.0-only
import Foundation
import Network

/// Swift mirror of the asking half of the Android app's WifiPeerTransport.java. Keep them in step.
///
/// One encrypted request and its reply over TCP, on the home Wi-Fi or through Tailscale. The Mac
/// only asks; it listens on no port.
enum WifiTransport {
    /// Longer than any reply once encrypted, short enough that strangers can't fill memory.
    static let maxLineBytes = 128 * 1024
    static let replyIdPrefix = "re:"
    /// Marks a test of the link. Phones from before the test existed read it as any other id.
    static let testIdPrefix = "test:"
    /// Only ever the answer to a test: the phone's clock and this Mac's are too far apart.
    static let clockSkewReply = "ERR:CLOCK_SKEW"

    /// The phone, the key shared with it, and the address it knows this Mac by.
    struct Peer {
        /// The phone's Bluetooth address, "AA:BB:CC:DD:EE:FF".
        let mac: String
        /// This Mac's Bluetooth address as the phone sees it.
        let selfMac: String
        let key: Data
    }

    struct Reply: Equatable {
        let payload: String
        let remoteIp: String
    }

    /// What a test of the link to one phone found.
    struct Probe: Equatable {
        enum Outcome {
            /// The phone answered with the shared key.
            case answered
            /// It holds the key, but the two clocks are too far apart for it to accept anything.
            case clockSkew
            /// Something took the connection, but nothing came back that the key opens.
            case noAnswer
            /// No address took a connection.
            case unreachable
        }

        let outcome: Outcome
        /// Empty unless the phone answered.
        var payload = ""
        /// Where it answered from, or what took the connection. Empty when nothing did.
        var remoteIp = ""
        /// From sending the question to having read the answer.
        var roundTripMs = 0
        /// How far the phone's clock is ahead of this Mac's, when it answered.
        var clockAheadMs: Int64 = 0
    }

    enum Target {
        /// A name or an IP address.
        case host(String, port: Int)
        /// Something Bonjour found. Dialled over IPv4, the only kind of address a link remembers.
        case service(NWEndpoint)
    }

    /// What a frame says, or nil unless the phone sealed it as the answer to this very request.
    /// Both sides hold the same key, so without the checks a request could be bounced back as
    /// its own reply, or an answer recorded earlier passed off as a new one.
    static func answer(in frame: String?, toRequest id: String,
                       from peer: Peer) -> WifiCrypto.Envelope? {
        guard let reply = WifiCrypto.open(key: peer.key, frame: frame),
              reply.id == replyIdPrefix + id,
              reply.fromMac.lowercased() == peer.mac.lowercased() else { return nil }
        return reply
    }
}

/// Dials all targets at once, since only one of them may be reachable from here, then asks over
/// the first connection that opens. The next one is only used when that gives no valid answer.
final class WifiExchange {
    private let queue = DispatchQueue(label: "io.github.brunoalumn.autohotspot.wifi")
    private let targets: [WifiTransport.Target]
    private let peer: WifiTransport.Peer
    private let localName: String
    private let payload: String
    private let connectTimeout: TimeInterval
    private let readTimeout: TimeInterval
    private let perHostReadCap: TimeInterval
    private let isTest: Bool
    private let callbackQueue: DispatchQueue
    private var completion: ((WifiTransport.Probe) -> Void)?

    /// Above Android's SmsRelayManager.SENT_WAIT_MS (6 s) while leaving room for 2-host failover.
    static let defaultPerHostReadCap: TimeInterval = 7.5

    /// The phone hangs up on a connection that says nothing for 5 s, which is less than one address
    /// may take to answer. So one that waited this long is opened anew.
    private static let maxIdle: TimeInterval = 4

    private struct Opened {
        let connection: NWConnection
        let target: WifiTransport.Target
        let at: DispatchTime
    }

    private var dialing: [NWConnection] = []
    private var opened: [Opened] = []
    private var asking: NWConnection?
    private var dialTimer: DispatchWorkItem?
    private var readTimer: DispatchWorkItem?
    private var readDeadline: DispatchTime?
    /// Keeps the exchange alive until `finish` even when callers discard the return value.
    private var activeSelf: WifiExchange?
    /// The id of the frame that is waiting for its answer.
    private var frameId = ""
    /// Lets the phone tell a question asked again at its next address from a new one.
    private let requestId: String
    private var sentAt = DispatchTime.now()
    private var received = Data()
    /// The first address that took a connection, whatever it answered.
    private var connectedIp: String?
    private var finished = false
    private let cancelLock = NSLock()
    private var cancelled = false

    private var isCancelled: Bool {
        cancelLock.lock()
        defer { cancelLock.unlock() }
        return cancelled
    }

    /// `completion` gets nil when no target answered with this phone's key, or when the phone
    /// only said that its clock is too far off. It runs exactly once on `callbackQueue`, unless
    /// the exchange is cancelled first.
    @discardableResult
    static func start(targets: [WifiTransport.Target], peer: WifiTransport.Peer, localName: String,
                      payload: String, connectTimeout: TimeInterval, readTimeout: TimeInterval,
                      perHostReadCap: TimeInterval = defaultPerHostReadCap,
                      requestId: String? = nil,
                      callbackQueue: DispatchQueue = .main,
                      completion: @escaping (WifiTransport.Reply?) -> Void) -> WifiExchange {
        let exchange = WifiExchange(
            targets: targets, peer: peer, localName: localName, payload: payload, isTest: false,
            connectTimeout: connectTimeout, readTimeout: readTimeout,
            perHostReadCap: perHostReadCap, requestId: requestId, callbackQueue: callbackQueue
        ) { probe in
            completion(probe.outcome == .answered
                ? WifiTransport.Reply(payload: probe.payload, remoteIp: probe.remoteIp) : nil)
        }
        exchange.queue.async { exchange.dial() }
        return exchange
    }

    /// Tests the link with one encrypted PING, over these targets and nothing else, and says how
    /// long the answer took or how far it got.
    @discardableResult
    static func probe(targets: [WifiTransport.Target], peer: WifiTransport.Peer,
                      localName: String, connectTimeout: TimeInterval, readTimeout: TimeInterval,
                      perHostReadCap: TimeInterval? = nil,
                      callbackQueue: DispatchQueue = .main,
                      completion: @escaping (WifiTransport.Probe) -> Void) -> WifiExchange {
        let cap = perHostReadCap ?? min(defaultPerHostReadCap, max(1.0, readTimeout / 2))
        let exchange = WifiExchange(
            targets: targets, peer: peer, localName: localName,
            payload: HotspotCommand.ping.rawValue, isTest: true, connectTimeout: connectTimeout,
            readTimeout: readTimeout, perHostReadCap: cap, requestId: nil,
            callbackQueue: callbackQueue, completion: completion)
        exchange.queue.async { exchange.dial() }
        return exchange
    }

    private init(targets: [WifiTransport.Target], peer: WifiTransport.Peer, localName: String,
                 payload: String, isTest: Bool, connectTimeout: TimeInterval,
                 readTimeout: TimeInterval, perHostReadCap: TimeInterval,
                 requestId: String?, callbackQueue: DispatchQueue,
                 completion: @escaping (WifiTransport.Probe) -> Void) {
        self.targets = targets
        self.peer = peer
        self.localName = localName
        self.payload = payload
        self.isTest = isTest
        self.connectTimeout = connectTimeout
        self.readTimeout = readTimeout
        self.perHostReadCap = max(0.05, perHostReadCap)
        self.requestId = (requestId?.isEmpty == false ? requestId : nil) ?? WifiCrypto.newId()
        self.callbackQueue = callbackQueue
        self.completion = completion
    }

    /// Drops the exchange without reporting a result.
    func cancel() {
        cancelLock.lock()
        cancelled = true
        cancelLock.unlock()
        queue.async {
            self.completion = nil
            self.finish(nil)
        }
    }

    // MARK: Dialling

    private func dial() {
        activeSelf = self
        for target in targets {
            dial(target)
        }
        if dialing.isEmpty {
            finish(nil)
            return
        }
        // Looking up a host name isn't covered by the connect timeout.
        let timer = DispatchWorkItem { [weak self] in
            guard let self, !self.finished else { return }
            self.dialing.forEach(Self.drop)
            self.dialing.removeAll()
            self.finishIfNothingIsLeft()
        }
        dialTimer = timer
        queue.asyncAfter(deadline: .now() + connectTimeout + 0.25, execute: timer)
    }

    @discardableResult
    private func dial(_ target: WifiTransport.Target) -> NWConnection? {
        guard let connection = Self.connection(to: target, timeout: connectTimeout) else {
            return nil
        }
        dialing.append(connection)
        connection.stateUpdateHandler = { [weak self, weak connection] state in
            guard let connection else { return }
            self?.stateChanged(connection, target, state)
        }
        connection.start(queue: queue)
        return connection
    }

    /// Opens a new connection in place of one the phone has hung up on by now.
    private func redial(_ idle: Opened, before deadline: DispatchTime) {
        Self.drop(idle.connection)
        guard let connection = dial(idle.target) else {
            askNext()
            return
        }
        queue.asyncAfter(deadline: min(.now() + connectTimeout, deadline)) {
            [weak self, weak connection] in
            guard let self, let connection, !self.finished,
                  let index = self.dialing.firstIndex(where: { $0 === connection }) else { return }
            self.dialing.remove(at: index)
            Self.drop(connection)
            self.askNext()
        }
    }

    private func stateChanged(_ connection: NWConnection, _ target: WifiTransport.Target,
                              _ state: NWConnection.State) {
        guard !finished else { return }
        if let index = dialing.firstIndex(where: { $0 === connection }) {
            switch state {
            case .ready:
                dialing.remove(at: index)
                opened.append(Opened(connection: connection, target: target, at: .now()))
                askNext()
            case .waiting, .failed, .cancelled:
                // "Waiting" means refused or no route. This is one attempt, not a standing link.
                dialing.remove(at: index)
                Self.drop(connection)
                askNext()
            default:
                break
            }
        } else if let index = opened.firstIndex(where: { $0.connection === connection }) {
            switch state {
            case .waiting, .failed, .cancelled:
                opened.remove(at: index)
                Self.drop(connection)
                finishIfNothingIsLeft()
            default:
                break
            }
        } else if asking === connection {
            switch state {
            case .waiting, .failed, .cancelled:
                gaveNoAnswer(connection)
            default:
                break
            }
        }
    }

    private func finishIfNothingIsLeft() {
        if asking == nil && opened.isEmpty && dialing.isEmpty { finish(nil) }
    }

    // MARK: Asking

    private func askNext() {
        guard !finished, asking == nil else { return }
        guard !opened.isEmpty else {
            finishIfNothingIsLeft()
            return
        }
        let next = opened.removeFirst()
        let connection = next.connection
        if connectedIp == nil { connectedIp = Self.remoteIp(of: connection) }
        let now = DispatchTime.now()
        let deadline = readDeadline ?? (now + readTimeout)
        if readDeadline == nil { readDeadline = deadline }
        guard now < deadline else {
            Self.drop(connection)
            finish(nil)
            return
        }
        guard now < next.at + Self.maxIdle else {
            redial(next, before: deadline)
            return
        }
        let remaining = Double(deadline.uptimeNanoseconds - now.uptimeNanoseconds) / 1_000_000_000
        let id = (isTest ? WifiTransport.testIdPrefix : "") + WifiCrypto.newId()
        let envelope = WifiCrypto.Envelope(id: id, ts: Clock.nowMs(), fromMac: peer.selfMac,
                                           fromName: localName, payload: payload,
                                           requestId: isTest ? "" : requestId)
        guard let frame = try? WifiCrypto.seal(key: peer.key, envelope: envelope) else {
            Self.drop(connection)
            finish(nil)
            return
        }
        asking = connection
        frameId = id
        sentAt = now
        received = Data()
        connection.send(content: Data((frame + "\n").utf8),
                        completion: .contentProcessed { [weak self] error in
            if error != nil { self?.gaveNoAnswer(connection) }
        })
        receive(on: connection)
        readTimer?.cancel()
        let timer = DispatchWorkItem { [weak self, weak connection] in
            guard let self, let connection else { return }
            self.readCapReached(connection, deadline)
        }
        readTimer = timer
        queue.asyncAfter(deadline: .now() + min(remaining, perHostReadCap), execute: timer)
    }

    /// Moves on if there is another address to turn to. Decided here and not when the question
    /// went out, since the other addresses may have failed in the meantime.
    private func readCapReached(_ connection: NWConnection, _ deadline: DispatchTime) {
        guard !finished, asking === connection else { return }
        guard opened.isEmpty, dialing.isEmpty, DispatchTime.now() < deadline else {
            gaveNoAnswer(connection)
            return
        }
        let timer = DispatchWorkItem { [weak self, weak connection] in
            guard let self, let connection else { return }
            self.gaveNoAnswer(connection)
        }
        readTimer = timer
        queue.asyncAfter(deadline: deadline, execute: timer)
    }

    private func receive(on connection: NWConnection) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) {
            [weak self] data, _, isComplete, error in
            guard let self, !self.finished, self.asking === connection else { return }
            if let data { self.received.append(data) }
            if let newline = self.received.firstIndex(of: UInt8(ascii: "\n")) {
                let line = self.received[..<newline]
                line.count > WifiTransport.maxLineBytes ? self.gaveNoAnswer(connection)
                    : self.answered(connection, line: line)
            } else if self.received.count > WifiTransport.maxLineBytes {
                self.gaveNoAnswer(connection)
            } else if isComplete || error != nil {
                // A phone hangs up without a word on anything none of its keys open.
                self.received.isEmpty ? self.gaveNoAnswer(connection)
                    : self.answered(connection, line: self.received)
            } else {
                self.receive(on: connection)
            }
        }
    }

    private func answered(_ connection: NWConnection, line: Data) {
        let frame = String(decoding: line, as: UTF8.self)
        guard let reply = WifiTransport.answer(in: frame, toRequest: frameId, from: peer) else {
            // Something else answers at that address.
            gaveNoAnswer(connection)
            return
        }
        let nowNs = DispatchTime.now().uptimeNanoseconds
        let took = nowNs >= sentAt.uptimeNanoseconds ? nowNs - sentAt.uptimeNanoseconds : 0
        finish(WifiTransport.Probe(
            outcome: reply.payload == WifiTransport.clockSkewReply ? .clockSkew : .answered,
            payload: reply.payload, remoteIp: Self.remoteIp(of: connection),
            roundTripMs: Int(took / 1_000_000), clockAheadMs: reply.ts - Clock.nowMs()))
    }

    private func gaveNoAnswer(_ connection: NWConnection) {
        guard !finished, asking === connection else { return }
        readTimer?.cancel()
        readTimer = nil
        asking = nil
        Self.drop(connection)
        askNext()
    }

    /// Nil for no answer: nothing connected, or nothing that did answered with the key.
    private func finish(_ answer: WifiTransport.Probe?) {
        guard !finished else { return }
        finished = true
        dialTimer?.cancel()
        dialTimer = nil
        readTimer?.cancel()
        readTimer = nil
        (dialing + opened.map(\.connection) + [asking].compactMap { $0 }).forEach(Self.drop)
        dialing.removeAll()
        opened.removeAll()
        asking = nil
        activeSelf = nil
        guard let completion else { return }
        self.completion = nil
        let probe = answer ?? WifiTransport.Probe(
            outcome: connectedIp == nil ? .unreachable : .noAnswer, remoteIp: connectedIp ?? "")
        callbackQueue.async {
            guard !self.isCancelled else { return }
            completion(probe)
        }
    }

    // MARK: Connections

    private static func connection(to target: WifiTransport.Target,
                                   timeout: TimeInterval) -> NWConnection? {
        let tcp = NWProtocolTCP.Options()
        tcp.connectionTimeout = max(1, Int(timeout.rounded(.up)))
        tcp.noDelay = true
        let parameters = NWParameters(tls: nil, tcp: tcp)
        switch target {
        case .host(let host, let port):
            guard !host.isEmpty, (1...65535).contains(port),
                  let port = NWEndpoint.Port(rawValue: UInt16(port)) else { return nil }
            return NWConnection(host: NWEndpoint.Host(host), port: port, using: parameters)
        case .service(let endpoint):
            if let ip = parameters.defaultProtocolStack.internetProtocol
                as? NWProtocolIP.Options {
                ip.version = .v4
            }
            return NWConnection(to: endpoint, using: parameters)
        }
    }

    private static func drop(_ connection: NWConnection) {
        connection.stateUpdateHandler = nil
        connection.cancel()
    }

    /// Without the interface name that comes with IPv6 link-local addresses.
    private static func remoteIp(of connection: NWConnection) -> String {
        guard case .hostPort(let host, _)? = connection.currentPath?.remoteEndpoint else {
            return ""
        }
        switch host {
        case .ipv4(let address):
            return address.rawValue.map { String($0) }.joined(separator: ".")
        case .ipv6(let address):
            if let v4 = address.asIPv4 {
                return v4.rawValue.map { String($0) }.joined(separator: ".")
            }
            return String("\(address)".prefix { $0 != "%" })
        case .name(let name, _):
            return name
        @unknown default:
            return ""
        }
    }
}

/// Finds phones on this network again after the router gives them new addresses. Phones
/// advertise `_autohotspot._tcp` without naming themselves; whoever holds the right key can ask
/// which phone it is.
final class LanBrowser {
    static let serviceType = "_autohotspot._tcp"

    /// Called on the main thread whenever the phones advertising on this network change.
    var onChange: (() -> Void)?
    private(set) var services: [NWEndpoint] = []
    private var browser: NWBrowser?

    deinit {
        stop()
    }

    /// Safe to call again: restarts a search that failed, and is a no-op while one is running.
    func start() {
        guard browser == nil else { return }
        let browser = NWBrowser(for: .bonjour(type: Self.serviceType, domain: nil),
                                using: NWParameters())
        browser.browseResultsChangedHandler = { [weak self, weak browser] results, _ in
            guard let self, self.browser === browser else { return }
            self.services = results.map(\.endpoint)
            self.onChange?()
        }
        browser.stateUpdateHandler = { [weak self, weak browser] state in
            switch state {
            case .failed, .cancelled:
                guard let self, self.browser === browser else { return }
                browser?.browseResultsChangedHandler = nil
                browser?.stateUpdateHandler = nil
                browser?.cancel()
                self.browser = nil
                self.services = []
            default:
                break
            }
        }
        browser.start(queue: .main)
        self.browser = browser
    }

    func restart() {
        stop()
        start()
    }

    func stop() {
        browser?.browseResultsChangedHandler = nil
        browser?.stateUpdateHandler = nil
        browser?.cancel()
        browser = nil
        services = []
    }
}

/// Pure change filter for network interface transitions so identical path updates are ignored.
struct PathChangeFilter {
    private var lastSatisfied: Bool?
    private var lastInterfaces: [String] = []

    /// True only when transitioning onto a new satisfied set of interfaces after the initial reading.
    mutating func accept(satisfied: Bool, interfaces: [String]) -> Bool {
        let sorted = Array(Set(interfaces)).sorted()
        guard let prevSatisfied = lastSatisfied else {
            lastSatisfied = satisfied
            lastInterfaces = sorted
            return false
        }
        let changed = prevSatisfied != satisfied || lastInterfaces != sorted
        lastSatisfied = satisfied
        lastInterfaces = sorted
        return changed && satisfied
    }

    mutating func reset() {
        lastSatisfied = nil
        lastInterfaces = []
    }
}

/// Watches awake Wi-Fi/Tailscale interface changes via NWPathMonitor and emits a debounced callback.
final class NetworkWatch {
    var onChange: (() -> Void)?
    private var monitor: NWPathMonitor?
    private var filter = PathChangeFilter()
    private var pending: DispatchWorkItem?
    private static let debounce: TimeInterval = 1.5

    deinit {
        stop()
    }

    func start() {
        guard monitor == nil else { return }
        filter.reset()
        let m = NWPathMonitor()
        m.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let names = path.availableInterfaces.map(\.name)
            guard self.filter.accept(satisfied: path.status == .satisfied,
                                     interfaces: names) else { return }
            self.pending?.cancel()
            let work = DispatchWorkItem { [weak self] in
                guard let self else { return }
                self.pending = nil
                self.onChange?()
            }
            self.pending = work
            DispatchQueue.main.asyncAfter(deadline: .now() + Self.debounce, execute: work)
        }
        m.start(queue: .main)
        monitor = m
    }

    func stop() {
        pending?.cancel()
        pending = nil
        monitor?.pathUpdateHandler = nil
        monitor?.cancel()
        monitor = nil
        filter.reset()
    }
}
