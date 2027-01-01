// SPDX-License-Identifier: GPL-3.0-only
import Foundation
import IOBluetooth

enum LinkError: Error {
    case notPaired
    case bluetoothOff
    case unreachable
    case serviceMissing
    case timedOut
    case badReply

    var message: String {
        switch self {
        case .notPaired: return "Not paired. Pair it in Bluetooth settings first."
        case .bluetoothOff: return "Bluetooth is off, and this phone isn't linked over Wi-Fi yet."
        case .unreachable: return "Couldn't connect. It may be out of range or have Bluetooth off."
        case .serviceMissing: return "AutoHotspot isn't listening. Turn on Allow remote wake there."
        case .timedOut: return "No answer. Move closer and try again."
        case .badReply: return "Unexpected reply. Update AutoHotspot on the phone."
        }
    }
}

/// The line the phone answered with, whatever it says.
typealias LinkResult = Result<String, LinkError>

/// One line to one phone: SDP query, RFCOMM open, write a line, read a line, close.
/// IOBluetooth is not thread safe, so everything here runs on the main thread.
private final class LinkSession: NSObject, IOBluetoothRFCOMMChannelDelegate {
    private static let timeout: TimeInterval = 20
    private static let maxReplyBytes = 8192
    /// IOBluetooth keeps unretained pointers to its targets and can call back late, so finished
    /// sessions stay alive for a while.
    private static let lingerTime: TimeInterval = 90
    private static var lingering = Set<LinkSession>()

    private let address: String
    private var completion: ((LinkSession, LinkResult) -> Void)?
    private var device: IOBluetoothDevice?
    private var channel: IOBluetoothRFCOMMChannel?
    private var timer: Timer?
    private var received = Data()
    private let outgoing: NSMutableData
    private var written = 0
    private(set) var isOpeningChannel = false
    private var abortedWhileOpening = false

    init(address: String, line: String, completion: @escaping (LinkSession, LinkResult) -> Void) {
        self.address = address
        self.completion = completion
        outgoing = NSMutableData(data: Data((line + "\n").utf8))
    }

    func start() {
        guard let device = IOBluetoothDevice(addressString: address), device.isPaired() else {
            finish(.failure(.notPaired))
            return
        }
        self.device = device
        // .common keeps the timeout running while the menu is open.
        let timer = Timer(timeInterval: Self.timeout, repeats: false) { [weak self] _ in
            self?.finish(.failure(.timedOut))
        }
        RunLoop.main.add(timer, forMode: .common)
        self.timer = timer
        // Always query: Android picks a new RFCOMM channel each time its listener restarts.
        if device.performSDPQuery(self) != kIOReturnSuccess {
            finish(.failure(.unreachable))
        }
    }

    /// Drops the session without reporting a result.
    func cancel() {
        completion = nil
        tearDown()
    }

    /// Prevents a session cancelled mid-open from sending its command once the channel opens,
    /// while still finishing so the queue advances after `openRFCOMMChannelSync` unwinds.
    func abortWhileOpening() {
        abortedWhileOpening = true
    }

    @objc func sdpQueryComplete(_ device: IOBluetoothDevice!, status: IOReturn) {
        guard completion != nil, channel == nil, !isOpeningChannel else { return }
        guard status == kIOReturnSuccess else {
            finish(.failure(.unreachable))
            return
        }
        // Leave IOBluetooth's callback before the blocking open below.
        DispatchQueue.main.async { self.openChannel() }
    }

    private func openChannel() {
        guard completion != nil, channel == nil, !isOpeningChannel, let device else { return }
        let uuid = withUnsafeBytes(of: HotspotService.uuid.uuid) {
            IOBluetoothSDPUUID(bytes: $0.baseAddress!, length: $0.count)
        }
        var channelID: BluetoothRFCOMMChannelID = 0
        guard let record = device.getServiceRecord(for: uuid),
              record.getRFCOMMChannelID(&channelID) == kIOReturnSuccess else {
            finish(.failure(.serviceMissing))
            return
        }

        isOpeningChannel = true
        var opened: IOBluetoothRFCOMMChannel?
        let status = device.openRFCOMMChannelSync(&opened, withChannelID: channelID, delegate: self)
        isOpeningChannel = false

        // The timeout or a cancel can arrive while the call above pumps the run loop.
        guard completion != nil, !abortedWhileOpening else {
            opened?.setDelegate(nil)
            opened?.close()
            if abortedWhileOpening { finish(.failure(.unreachable)) }
            return
        }
        guard status == kIOReturnSuccess, let opened else {
            opened?.close()
            finish(.failure(.unreachable))
            return
        }
        channel = opened
        writeNext()
    }

    /// A key exchange is longer than the smallest packet a phone may accept, so the line goes
    /// out in pieces, each sent once the one before it is through.
    private func writeNext() {
        guard let channel, written < outgoing.length else { return }
        let size = min(outgoing.length - written, max(1, Int(channel.getMTU())))
        if channel.writeAsync(outgoing.mutableBytes + written, length: UInt16(size),
                              refcon: nil) != kIOReturnSuccess {
            finish(.failure(.unreachable))
        } else {
            written += size
        }
    }

    func rfcommChannelData(_ rfcommChannel: IOBluetoothRFCOMMChannel!,
                           data dataPointer: UnsafeMutableRawPointer!, length dataLength: Int) {
        guard completion != nil, let dataPointer, dataLength > 0 else { return }
        received.append(dataPointer.assumingMemoryBound(to: UInt8.self), count: dataLength)
        if let newline = received.firstIndex(of: UInt8(ascii: "\n")) {
            let line = received[..<newline]
            if line.count > Self.maxReplyBytes {
                finish(.failure(.badReply))
            } else {
                finishWithReply(line)
            }
        } else if received.count > Self.maxReplyBytes {
            finish(.failure(.badReply))
        }
    }

    func rfcommChannelWriteComplete(_ rfcommChannel: IOBluetoothRFCOMMChannel!,
                                    refcon: UnsafeMutableRawPointer!, status error: IOReturn) {
        guard completion != nil else { return }
        if error != kIOReturnSuccess {
            finish(.failure(.unreachable))
        } else {
            writeNext()
        }
    }

    func rfcommChannelClosed(_ rfcommChannel: IOBluetoothRFCOMMChannel!) {
        // While opening, openRFCOMMChannelSync reports the failure itself.
        guard !isOpeningChannel else { return }
        if received.isEmpty {
            finish(.failure(.unreachable))
        } else {
            finishWithReply(received)
        }
    }

    private func finishWithReply(_ bytes: Data) {
        let reply = String(decoding: bytes, as: UTF8.self)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        finish(reply.isEmpty ? .failure(.badReply) : .success(reply))
    }

    private func finish(_ result: LinkResult) {
        guard let completion else { return }
        self.completion = nil
        tearDown()
        // Asynchronous so callers never run inside an IOBluetooth callback.
        DispatchQueue.main.async { completion(self, result) }
    }

    private func tearDown() {
        timer?.invalidate()
        timer = nil
        if Self.lingering.insert(self).inserted {
            DispatchQueue.main.asyncAfter(deadline: .now() + Self.lingerTime) {
                Self.lingering.remove(self)
            }
        }
        if let channel {
            self.channel = nil
            channel.setDelegate(nil)
            DispatchQueue.main.async { channel.close() }
        }
    }
}

/// Runs one session at a time. What the user asked for goes ahead of background checks.
final class BluetoothLink {
    enum Priority {
        /// A tap: wake, turn off, ring.
        case user
        /// Status checks and key exchanges.
        case background
    }

    /// Lets the sender take back a line that is waiting or on its way.
    final class Ticket {
        fileprivate let address: String
        fileprivate let line: String
        fileprivate let priority: Priority
        fileprivate var started: (() -> Void)?
        fileprivate var completion: ((LinkResult) -> Void)?

        fileprivate init(address: String, line: String, priority: Priority,
                         started: (() -> Void)?, completion: @escaping (LinkResult) -> Void) {
            self.address = address
            self.line = line
            self.priority = priority
            self.started = started
            self.completion = completion
        }
    }

    private var queue: [Ticket] = []
    private var active: (ticket: Ticket, session: LinkSession)?

    /// `started` runs when the line's turn comes, which can be a while after it was queued.
    @discardableResult
    func send(_ line: String, to address: String, priority: Priority,
              started: (() -> Void)? = nil,
              completion: @escaping (LinkResult) -> Void) -> Ticket {
        let ticket = Ticket(address: address, line: line, priority: priority, started: started,
                            completion: completion)
        if priority == .background {
            queue.append(ticket)
        } else {
            let index = queue.firstIndex { $0.priority == .background } ?? queue.endIndex
            queue.insert(ticket, at: index)
            // Don't make a tap wait on a check of another phone that may be out of range.
            if let current = active, current.ticket.priority == .background,
               current.ticket.address != address, !current.session.isOpeningChannel {
                current.session.cancel()
                active = nil
                queue.append(current.ticket)
            }
        }
        startNext()
        return ticket
    }

    /// Takes a line back without reporting a result.
    func cancel(_ ticket: Ticket) {
        ticket.completion = nil
        ticket.started = nil
        queue.removeAll { $0 === ticket }
        // A session that is opening its channel can't be stopped mid-call, but it must not send
        // its command once the channel opens; it will close and advance the queue upon return.
        if let current = active, current.ticket === ticket {
            if current.session.isOpeningChannel {
                current.session.abortWhileOpening()
            } else {
                current.session.cancel()
                active = nil
                startNext()
            }
        }
    }

    /// Bluetooth went away: everything waiting or under way fails.
    func failAll(_ error: LinkError) {
        let tickets = (active.map { [$0.ticket] } ?? []) + queue
        active?.session.cancel()
        active = nil
        queue.removeAll()
        for ticket in tickets {
            let completion = ticket.completion
            ticket.completion = nil
            DispatchQueue.main.async { completion?(.failure(error)) }
        }
    }

    private func startNext() {
        guard active == nil, !queue.isEmpty else { return }
        let ticket = queue.removeFirst()
        let session = LinkSession(address: ticket.address, line: ticket.line) {
            [weak self] session, result in
            // Ignore a result already in flight when the session was replaced or cancelled.
            guard let self, self.active?.session === session else { return }
            self.active = nil
            let completion = ticket.completion
            ticket.completion = nil
            completion?(result)
            self.startNext()
        }
        active = (ticket, session)
        ticket.started?()
        // The line may have been taken back from inside the callback.
        if active?.session === session { session.start() }
    }
}
