// SPDX-License-Identifier: GPL-3.0-only
import Foundation
import IOBluetooth

enum LinkError: Error {
    case notPaired
    case unreachable
    case serviceMissing
    case timedOut
    case badReply

    var message: String {
        switch self {
        case .notPaired: return "Not paired. Pair it in Bluetooth settings first."
        case .unreachable: return "Couldn't connect. It may be out of range or have Bluetooth off."
        case .serviceMissing: return "AutoHotspot isn't listening. Turn on Allow remote wake there."
        case .timedOut: return "No answer. Move closer and try again."
        case .badReply: return "Unexpected reply. Update AutoHotspot on the phone."
        }
    }
}

typealias LinkResult = Result<String, LinkError>

/// One command to one phone: SDP query, RFCOMM open, write a line, read a line, close.
/// IOBluetooth is not thread safe, so everything here runs on the main thread.
private final class LinkSession: NSObject, IOBluetoothRFCOMMChannelDelegate {
    private static let timeout: TimeInterval = 20
    private static let maxReplyBytes = 8192
    /// IOBluetooth keeps unretained pointers to its targets and can call back late, so finished
    /// sessions stay alive for a while.
    private static let lingerTime: TimeInterval = 90
    private static var lingering = Set<LinkSession>()

    private let address: String
    private let command: HotspotCommand
    private var completion: ((LinkSession, LinkResult) -> Void)?
    private var device: IOBluetoothDevice?
    private var channel: IOBluetoothRFCOMMChannel?
    private var timer: Timer?
    private var received = Data()
    private let outgoing: NSMutableData
    private(set) var isOpeningChannel = false

    init(address: String, command: HotspotCommand,
         completion: @escaping (LinkSession, LinkResult) -> Void) {
        self.address = address
        self.command = command
        self.completion = completion
        outgoing = NSMutableData(data: command.wireData)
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

        // The timeout can fire while the call above is waiting.
        guard completion != nil else {
            opened?.setDelegate(nil)
            opened?.close()
            return
        }
        guard status == kIOReturnSuccess, let opened else {
            opened?.close()
            finish(.failure(.unreachable))
            return
        }
        channel = opened
        if opened.writeAsync(outgoing.mutableBytes, length: UInt16(outgoing.length),
                             refcon: nil) != kIOReturnSuccess {
            finish(.failure(.unreachable))
        }
    }

    func rfcommChannelData(_ rfcommChannel: IOBluetoothRFCOMMChannel!,
                           data dataPointer: UnsafeMutableRawPointer!, length dataLength: Int) {
        guard completion != nil, let dataPointer else { return }
        received.append(dataPointer.assumingMemoryBound(to: UInt8.self), count: dataLength)
        if let newline = received.firstIndex(of: UInt8(ascii: "\n")) {
            finishWithReply(received[..<newline])
        } else if received.count > Self.maxReplyBytes {
            finish(.failure(.badReply))
        }
    }

    func rfcommChannelWriteComplete(_ rfcommChannel: IOBluetoothRFCOMMChannel!,
                                    refcon: UnsafeMutableRawPointer!, status error: IOReturn) {
        if error != kIOReturnSuccess { finish(.failure(.unreachable)) }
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
        finish(command.isSuccess(reply) ? .success(reply) : .failure(.badReply))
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
        Self.lingering.insert(self)
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.lingerTime) {
            Self.lingering.remove(self)
        }
        if let channel {
            self.channel = nil
            channel.setDelegate(nil)
            DispatchQueue.main.async { channel.close() }
        }
    }
}

/// Runs one session at a time. Wake and turn-off go ahead of status checks.
final class BluetoothLink {
    private struct Job {
        let address: String
        let command: HotspotCommand
        let completion: (LinkResult) -> Void
    }

    private var queue: [Job] = []
    private var active: (job: Job, session: LinkSession)?

    /// Returns false when the same command is already waiting or running for this phone.
    @discardableResult
    func send(_ command: HotspotCommand, to address: String,
              completion: @escaping (LinkResult) -> Void) -> Bool {
        let pending = queue + (active.map { [$0.job] } ?? [])
        guard !pending.contains(where: { $0.address == address && $0.command == command }) else {
            return false
        }
        let job = Job(address: address, command: command, completion: completion)
        if command == .status {
            queue.append(job)
        } else {
            let index = queue.firstIndex { $0.command == .status } ?? queue.endIndex
            queue.insert(job, at: index)
            // Don't make a tap wait on a status check of another phone that may be out of range.
            if let current = active, current.job.command == .status,
               current.job.address != address, !current.session.isOpeningChannel {
                current.session.cancel()
                active = nil
                queue.append(current.job)
            }
        }
        startNext()
        return true
    }

    func cancelAll() {
        active?.session.cancel()
        active = nil
        queue.removeAll()
    }

    private func startNext() {
        guard active == nil, !queue.isEmpty else { return }
        let job = queue.removeFirst()
        let session = LinkSession(address: job.address, command: job.command) { [weak self] session, result in
            // Ignore a result already in flight when the session was replaced or cancelled.
            guard let self, self.active?.session === session else { return }
            self.active = nil
            job.completion(result)
            self.startNext()
        }
        active = (job, session)
        session.start()
    }
}
