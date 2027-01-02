// SPDX-License-Identifier: GPL-3.0-only
import Foundation
import IOBluetooth
import Network

/// What a phone answered, and how the line got there.
struct Delivery {
    let reply: String
    let route: Route
}

typealias DeliveryResult = Result<Delivery, LinkError>

/// What happened when a due turn-off timer ran.
enum TurnOffOutcome {
    /// HOTSPOT_OFF was sent (or the phone refused or could not be reached).
    case sent(DeliveryResult)
    /// The phone reported its hotspot was turned on after this timer ended, so turn-off was skipped.
    case skippedTurnedOnSince(Delivery, HostStatus)
    /// The timer was cancelled, settled, or superseded before HOTSPOT_OFF went out.
    case cancelled
}

/// Sends one line to one phone and reports its answer, over Bluetooth when the phone is near and
/// over encrypted Wi-Fi or Tailscale when it isn't. Follows the Android app's
/// PeerRelayClient.java. Main thread only.
final class PhoneCourier {
    /// Bluetooth gets this long before Wi-Fi joins in.
    private let headStart: TimeInterval
    /// A Wi-Fi answer waits this long for Bluetooth, which alone shows that the phone is near.
    private let nearGrace: TimeInterval
    /// Bluetooth talks to one phone at a time, so its turn can come late. No answer waits longer.
    private let longestHold: TimeInterval
    private static let wifiConnectTimeout: TimeInterval = 3
    private static let wifiReadTimeout: TimeInterval = 20
    /// A test asks for one PING, which a phone answers at once or not at all.
    private static let linkTestReadTimeout: TimeInterval = 4
    private static let probeTimeout: TimeInterval = 3
    private static let probeAgainAfter: TimeInterval = 60
    private static let resyncAfterMs: Int64 = 12 * 60 * 60_000
    private static let syncRetryAfter: TimeInterval = 30 * 60
    private static let keyLostRetryAfter: TimeInterval = 60
    /// Turn-offs overdue by this much (e.g. after sleep or relaunch) verify STATUS first.
    static let overdueCheckThresholdMs: Int64 = 2_000

    typealias WifiRunner = (
        _ targets: [WifiTransport.Target], _ peer: WifiTransport.Peer, _ localName: String,
        _ payload: String, _ connectTimeout: TimeInterval, _ readTimeout: TimeInterval,
        _ completion: @escaping (WifiTransport.Reply?) -> Void
    ) -> () -> Void

    typealias WifiRequestRunner = (
        _ targets: [WifiTransport.Target], _ peer: WifiTransport.Peer, _ localName: String,
        _ payload: String, _ requestId: String?, _ connectTimeout: TimeInterval,
        _ readTimeout: TimeInterval, _ completion: @escaping (WifiTransport.Reply?) -> Void
    ) -> () -> Void

    typealias ProbeRunner = (
        _ targets: [WifiTransport.Target], _ peer: WifiTransport.Peer, _ localName: String,
        _ connectTimeout: TimeInterval, _ readTimeout: TimeInterval,
        _ completion: @escaping (WifiTransport.Probe) -> Void
    ) -> () -> Void

    private final class Exchange {
        let address: String
        let line: String
        let requestId: String?
        let startedUptime = ProcessInfo.processInfo.systemUptime
        var completion: ((DeliveryResult) -> Void)?
        var extraCompletions: [(DeliveryResult) -> Void] = []
        var ticket: BluetoothLink.Ticket?
        var cancelWifi: (() -> Void)?
        var bluetoothOpen = false
        var bluetoothStartedUptime: TimeInterval?
        var bluetoothError: LinkError?
        var wifiOpen = false
        var wifiStarted = false
        /// An answer that came over Wi-Fi while Bluetooth was still trying.
        var held: Delivery?
        var timers: [DispatchWorkItem] = []

        init(address: String, line: String, requestId: String?,
             completion: @escaping (DeliveryResult) -> Void) {
            self.address = address
            self.line = line
            self.requestId = requestId
            self.completion = completion
        }
    }

    /// A key or an address changed.
    var onLinksChanged: (() -> Void)?
    private(set) var bluetoothIsOn = false

    private let store: PhoneStore
    private let localName: String
    private let bluetooth: BluetoothLink
    private let isPairedCheck: (String) -> Bool
    private let wifiRunner: WifiRequestRunner
    private let probeRunner: ProbeRunner
    private let uptimeMs: () -> Int64
    private let browser = LanBrowser()
    private var exchanges: [Exchange] = []
    private var checkingTurnOff: Set<String> = []
    private struct LinkTest {
        let id: UUID
        let cancel: () -> Void
        let completion: (_ ok: Bool, _ text: String) -> Void
    }
    private var testExchanges: [String: LinkTest] = [:]
    private var syncTickets: [String: BluetoothLink.Ticket] = [:]
    private var syncCompletions: [String: [(Bool) -> Void]] = [:]
    private var lastSyncTry: [String: TimeInterval] = [:]
    private var unpaired = UnpairWatch()
    private var recheckWork: [String: DispatchWorkItem] = [:]
    private var sleepGeneration = 0
    private var addressGeneration: [String: Int] = [:]
    private var probed: [NWEndpoint: TimeInterval] = [:]
    private var isProbing = false
    private var probeExchange: WifiExchange?
    private var probeGeneration = 0

    init(store: PhoneStore, localName: String, bluetooth: BluetoothLink = BluetoothLink(),
         headStart: TimeInterval = 2, nearGrace: TimeInterval = 3.2,
         longestHold: TimeInterval = 10,
         isPairedCheck: ((String) -> Bool)? = nil,
         wifiRunner: WifiRunner? = nil,
         wifiRequestRunner: WifiRequestRunner? = nil,
         probeRunner: ProbeRunner? = nil,
         uptimeMs: @escaping () -> Int64 = { Int64(ProcessInfo.processInfo.systemUptime * 1000) }) {
        self.store = store
        self.localName = localName
        self.uptimeMs = uptimeMs
        self.bluetooth = bluetooth
        self.headStart = headStart
        self.nearGrace = nearGrace
        self.longestHold = longestHold
        self.isPairedCheck = isPairedCheck ?? {
            IOBluetoothDevice(addressString: $0)?.isPaired() == true
        }
        if let wifiRequestRunner {
            self.wifiRunner = wifiRequestRunner
        } else if let wifiRunner {
            self.wifiRunner = { targets, peer, localName, payload, _, connectTimeout, readTimeout,
                                completion in
                wifiRunner(targets, peer, localName, payload, connectTimeout, readTimeout,
                           completion)
            }
        } else {
            self.wifiRunner = { targets, peer, localName, payload, requestId, connectTimeout,
                                readTimeout, completion in
                let active = WifiExchange.start(
                    targets: targets, peer: peer, localName: localName, payload: payload,
                    connectTimeout: connectTimeout, readTimeout: readTimeout, requestId: requestId,
                    completion: completion)
                return { active.cancel() }
            }
        }
        self.probeRunner = probeRunner ?? { targets, peer, localName, connectTimeout, readTimeout,
                                            completion in
            let active = WifiExchange.probe(
                targets: targets, peer: peer, localName: localName,
                connectTimeout: connectTimeout, readTimeout: readTimeout, completion: completion)
            return { active.cancel() }
        }
        browser.onChange = { [weak self] in self?.probeNext() }
    }

    func bluetoothChanged(isOn: Bool) {
        bluetoothIsOn = isOn
        if !isOn {
            unpaired.reset()
            bluetooth.failAll(.bluetoothOff)
        }
    }

    /// Whether there is any way to try this phone right now.
    func canReach(_ address: String) -> Bool {
        bluetoothIsOn || store.link(for: address).isUsable
    }

    // MARK: One line to one phone

    /// Bluetooth first; if it hasn't answered after two seconds, Wi-Fi joins in and the first
    /// reply counts, except that a Wi-Fi reply waits a moment for Bluetooth. `completion` runs
    /// later, never from inside this call. Returns false, without calling back, when the same
    /// line is already on its way to this phone.
    @discardableResult
    func send(_ line: String, to address: String, priority: BluetoothLink.Priority,
              requestId: String? = nil,
              completion: @escaping (DeliveryResult) -> Void) -> Bool {
        guard !exchanges.contains(where: { $0.address == address && $0.line == line }) else {
            return false
        }
        // A hotspot that is wanted again must not be turned off by a timer that ended before.
        if line == HotspotCommand.on.rawValue { store.settleOffTimer(address) }
        let exchange = Exchange(address: address, line: line, requestId: requestId,
                                completion: completion)
        exchanges.append(exchange)

        if bluetoothIsOn, !isPaired(address, excluding: exchange) {
            finish(exchange, .failure(.notPaired))
            return true
        }
        exchange.bluetoothOpen = bluetoothIsOn
        exchange.wifiOpen = store.link(for: address).isUsable
        if exchange.bluetoothOpen {
            exchange.ticket = bluetooth.send(line, to: address, priority: priority, started: {
                [weak self, weak exchange] in
                guard let self, let exchange else { return }
                exchange.bluetoothStartedUptime = ProcessInfo.processInfo.systemUptime
                if exchange.held != nil { self.deliverHeldAnswerInTime(exchange) }
            }, completion: { [weak self, weak exchange] result in
                guard let self, let exchange else { return }
                self.bluetoothFinished(exchange, result)
            })
            after(headStart, exchange) { [weak self] in self?.startWifi(exchange) }
        } else if exchange.wifiOpen {
            startWifi(exchange)
        } else {
            finish(exchange, .failure(.bluetoothOff))
        }
        return true
    }

    /// Sends a due turn-off timer's HOTSPOT_OFF. When overdue (for example after Mac sleep cut
    /// short a turn-off or a timer ended during sleep), asks STATUS first so a hotspot turned on
    /// since from the phone or another device is left on. Reuses the timer's saved request id over
    /// Wi-Fi so a retry after a lost reply is deduplicated.
    @discardableResult
    func sendDueTurnOff(to address: String,
                        completion: @escaping (TurnOffOutcome) -> Void) -> Bool {
        guard !checkingTurnOff.contains(address),
              !exchanges.contains(where: {
                  $0.address == address && $0.line == HotspotCommand.off.rawValue
              }),
              let leftMs = store.offTimerLeftMs(address) else {
            return false
        }
        let overdueMs = max(0, -leftMs)
        let reqId = store.offTimerRequestId(address)
        if overdueMs < Self.overdueCheckThresholdMs {
            return send(HotspotCommand.off.rawValue, to: address, priority: .user,
                        requestId: reqId) { completion(.sent($0)) }
        }
        checkingTurnOff.insert(address)
        let sleepGen = sleepGeneration
        let addrGen = addressGeneration[address] ?? 0
        let onStatus: (DeliveryResult) -> Void = { [weak self] result in
            guard let self, self.sleepGeneration == sleepGen,
                  (self.addressGeneration[address] ?? 0) == addrGen else { return }
            self.checkingTurnOff.remove(address)
            // Dropped, woken from this Mac, or replaced with a new future timer in the meantime.
            guard let currentLeftMs = self.store.offTimerLeftMs(address),
                  currentLeftMs <= 0 else {
                completion(.cancelled)
                return
            }
            switch result {
            case .success(let delivery):
                if let status = HostStatus(response: delivery.reply) {
                    let dueAgeMs = max(0, -currentLeftMs)
                    if let onAge = status.hotspotOnAgeMs, onAge < dueAgeMs {
                        self.store.settleOffTimer(address)
                        completion(.skippedTurnedOnSince(delivery, status))
                        return
                    }
                } else if HotspotRefusal.describe(delivery.reply, phoneName: "") != nil {
                    self.store.settleOffTimer(address)
                    completion(.sent(.success(delivery)))
                    return
                }
                let started = self.send(HotspotCommand.off.rawValue, to: address, priority: .user,
                                        requestId: self.store.offTimerRequestId(address)) {
                    completion(.sent($0))
                }
                if !started { completion(.cancelled) }
            case .failure(let error):
                self.store.settleOffTimer(address)
                completion(.sent(.failure(error)))
            }
        }
        if let existing = exchanges.first(where: {
            $0.address == address && $0.line == HotspotCommand.status.rawValue
        }) {
            existing.extraCompletions.append(onStatus)
            if let ticket = existing.ticket { bluetooth.promote(ticket) }
            return true
        }
        let started = send(HotspotCommand.status.rawValue, to: address, priority: .user,
                           completion: onStatus)
        if !started { checkingTurnOff.remove(address) }
        return started
    }

    /// Promotes an already-queued STATUS check for a nearby phone so Smart Pick isn't starved
    /// behind an out-of-range background poll.
    func promoteStatus(for address: String) {
        guard let exchange = exchanges.first(where: {
            $0.address == address && $0.line == HotspotCommand.status.rawValue
        }), let ticket = exchange.ticket else { return }
        bluetooth.promote(ticket)
    }

    /// Unpairing a phone, say a lost one, also ends its access over Wi-Fi. Nothing goes to a
    /// phone that looks unpaired, but its key stays until a second look agrees.
    private func isPaired(_ address: String, excluding current: Exchange? = nil) -> Bool {
        if isPairedCheck(address) {
            unpaired.paired(address)
            recheckWork.removeValue(forKey: address)?.cancel()
            return true
        }
        guard !store.link(for: address).key.isEmpty else { return false }
        if unpaired.confirm(address, nowMs: uptimeMs()) {
            recheckWork.removeValue(forKey: address)?.cancel()
            failInFlight(for: address, excluding: current)
            store.removeLink(address)
            lookAround()
            onLinksChanged?()
        } else if recheckWork[address] == nil {
            let delay = Double(UnpairWatch.confirmMs) / 1000 + 1
            let work = DispatchWorkItem { [weak self] in
                guard let self else { return }
                self.recheckWork[address] = nil
                if self.bluetoothIsOn { _ = self.isPaired(address) }
            }
            recheckWork[address] = work
            DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
        }
        return false
    }

    private func bluetoothFinished(_ exchange: Exchange, _ result: LinkResult) {
        exchange.ticket = nil
        exchange.bluetoothOpen = false
        switch result {
        case .success(let reply):
            finish(exchange, .success(Delivery(reply: reply, route: .bluetooth)))
        case .failure(let error):
            exchange.bluetoothError = error
            if let held = exchange.held {
                finish(exchange, .success(held))
            } else if !exchange.wifiOpen {
                finish(exchange, .failure(error))
            } else {
                startWifi(exchange)
            }
        }
    }

    private func startWifi(_ exchange: Exchange) {
        guard exchange.completion != nil, exchange.wifiOpen, !exchange.wifiStarted else { return }
        exchange.wifiStarted = true
        let link = store.link(for: exchange.address)
        guard let peer = peer(exchange.address, link) else {
            exchange.wifiOpen = false
            if !exchange.bluetoothOpen {
                finish(exchange, .failure(exchange.bluetoothError ?? .unreachable))
            }
            return
        }
        exchange.cancelWifi = wifiRunner(
            link.hosts.map { .host($0, port: link.port) }, peer, localName, exchange.line,
            exchange.requestId, Self.wifiConnectTimeout, Self.wifiReadTimeout
        ) { [weak self, weak exchange] reply in
            guard let self, let exchange else { return }
            self.wifiFinished(exchange, reply)
        }
    }

    private func wifiFinished(_ exchange: Exchange, _ reply: WifiTransport.Reply?) {
        guard exchange.completion != nil else { return }
        exchange.cancelWifi = nil
        exchange.wifiOpen = false
        guard let reply else {
            if !exchange.bluetoothOpen {
                let error = (exchange.bluetoothError == .bluetoothOff ? nil : exchange.bluetoothError)
                    ?? .unreachable
                finish(exchange, .failure(error))
            }
            return
        }
        noteAddress(exchange.address, reply.remoteIp)
        let delivery = Delivery(reply: reply.payload,
                                route: NetAddress.isPrivateLanIp(reply.remoteIp) ? .lan : .tailscale)
        // Only hold proximity-sensitive STATUS replies while Bluetooth finishes; state-changing
        // commands (wake, turn-off, ring) settle immediately so Bluetooth never runs them twice.
        if exchange.bluetoothOpen, exchange.line == HotspotCommand.status.rawValue {
            exchange.held = delivery
            deliverHeldAnswerInTime(exchange)
        } else {
            finish(exchange, .success(delivery))
        }
    }

    /// Gives Bluetooth its moment to show that the phone is near, then settles for Wi-Fi.
    private func deliverHeldAnswerInTime(_ exchange: Exchange) {
        let now = ProcessInfo.processInfo.systemUptime
        let latest = exchange.startedUptime + longestHold
        // Until Bluetooth gets its turn there is no telling how long it will need.
        let graceEnd = exchange.bluetoothStartedUptime.map { $0 + nearGrace } ?? latest
        after(max(0, min(graceEnd, latest) - now), exchange) { [weak self] in
            if let held = exchange.held { self?.finish(exchange, .success(held)) }
        }
    }

    private func finish(_ exchange: Exchange, _ result: DeliveryResult) {
        guard let completion = exchange.completion else { return }
        let extras = exchange.extraCompletions
        exchange.completion = nil
        exchange.extraCompletions.removeAll()
        exchange.timers.forEach { $0.cancel() }
        exchange.timers.removeAll()
        if let ticket = exchange.ticket { bluetooth.cancel(ticket) }
        exchange.ticket = nil
        exchange.cancelWifi?()
        exchange.cancelWifi = nil
        exchanges.removeAll { $0 === exchange }
        let address = exchange.address
        let isTurnOff = exchange.line == HotspotCommand.off.rawValue
        // Now rather than below, where sleep may hide the answer: the phone has dealt with it.
        if isTurnOff, case .success = result { store.settleOffTimer(address) }
        let sleepGen = sleepGeneration
        let addrGen = addressGeneration[address] ?? 0
        DispatchQueue.main.async { [weak self] in
            guard let self, self.sleepGeneration == sleepGen,
                  (self.addressGeneration[address] ?? 0) == addrGen else { return }
            // The caller reports a failure, so it isn't tried again behind the user's back.
            if isTurnOff { self.store.settleOffTimer(address) }
            completion(result)
            extras.forEach { $0(result) }
            // After the caller, which may only now have added this phone to the menu.
            if case .success(let delivery) = result, delivery.route == .bluetooth {
                self.syncIfNeeded(address, afterReply: delivery.reply)
            }
        }
    }

    private func after(_ delay: TimeInterval, _ exchange: Exchange, _ work: @escaping () -> Void) {
        let item = DispatchWorkItem(block: work)
        exchange.timers.append(item)
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: item)
    }

    private func peer(_ address: String, _ link: WifiLink) -> WifiTransport.Peer? {
        guard link.isSynced, let key = WifiCrypto.decodeKey(link.key) else { return nil }
        return WifiTransport.Peer(mac: NetAddress.normalizeMac(address), selfMac: link.selfMac,
                                  key: key)
    }

    private func noteAddress(_ address: String, _ remoteIp: String) {
        let before = store.link(for: address)
        guard before.isSynced else { return }
        if store.updateLink(address, { $0.noteAddress(remoteIp) }) != before { onLinksChanged?() }
    }

    // MARK: Key and address exchange

    /// After any Bluetooth contact, so the Wi-Fi link sets itself up and stays current.
    private func syncIfNeeded(_ address: String, afterReply reply: String) {
        guard store.isPinned(address) else { return }
        store.reloadKeysIfUnavailable()
        // Never mint an ephemeral replacement key while the Keychain is locked.
        guard !store.areKeysUnavailable else { return }
        // After AutoHotspot was reinstalled on the phone, only the Mac still thinks they are synced.
        let keyLost = HostStatus(response: reply)?.needsKey ?? false
        let retryAfter = keyLost ? Self.keyLostRetryAfter : Self.syncRetryAfter
        let now = ProcessInfo.processInfo.systemUptime
        if let tried = lastSyncTry[address], now - tried < retryAfter { return }
        let link = store.link(for: address)
        if !keyLost, link.isSynced, abs(Clock.nowMs() - link.syncedAtMs) < Self.resyncAfterMs {
            return
        }
        sync(address)
    }

    /// Drops any in-flight exchanges and syncs for a phone removed from the menu.
    func cancelAll(for address: String) {
        addressGeneration[address, default: 0] &+= 1
        checkingTurnOff.remove(address)
        recheckWork.removeValue(forKey: address)?.cancel()
        lastSyncTry[address] = nil
        for exchange in exchanges where exchange.address == address {
            exchange.completion = nil
            exchange.extraCompletions.removeAll()
            exchange.timers.forEach { $0.cancel() }
            exchange.timers.removeAll()
            if let ticket = exchange.ticket { bluetooth.cancel(ticket) }
            exchange.ticket = nil
            exchange.cancelWifi?()
            exchange.cancelWifi = nil
        }
        exchanges.removeAll { $0.address == address }
        testExchanges.removeValue(forKey: address)?.cancel()
        if let ticket = syncTickets.removeValue(forKey: address) {
            bluetooth.cancel(ticket)
        }
        syncCompletions.removeValue(forKey: address)
    }

    /// Ends everything under way for a phone that turned out to be unpaired. It stays in the menu,
    /// so unlike `cancelAll` this tells every caller, or the menu would say "Checking…" forever.
    private func failInFlight(for address: String, excluding current: Exchange?) {
        for exchange in exchanges where exchange.address == address && exchange !== current {
            finish(exchange, .failure(.notPaired))
        }
        let test = testExchanges.removeValue(forKey: address)
        test?.cancel()
        if let ticket = syncTickets.removeValue(forKey: address) { bluetooth.cancel(ticket) }
        let syncs = syncCompletions.removeValue(forKey: address) ?? []
        guard test != nil || !syncs.isEmpty else { return }
        DispatchQueue.main.async {
            test?.completion(false, LinkError.notPaired.message)
            syncs.forEach { $0(false) }
        }
    }

    /// Cancels all in-flight exchanges, syncs, link tests, and discovery before the Mac sleeps so
    /// stale RFCOMM channels and TCP sockets never linger across sleep/wake.
    func willSleep() {
        sleepGeneration &+= 1
        checkingTurnOff.removeAll()
        recheckWork.values.forEach { $0.cancel() }
        recheckWork.removeAll()
        unpaired.reset()
        for exchange in exchanges {
            exchange.completion = nil
            exchange.extraCompletions.removeAll()
            exchange.timers.forEach { $0.cancel() }
            exchange.timers.removeAll()
            if let ticket = exchange.ticket { bluetooth.cancel(ticket) }
            exchange.ticket = nil
            exchange.cancelWifi?()
            exchange.cancelWifi = nil
        }
        exchanges.removeAll()
        for (address, ticket) in syncTickets {
            bluetooth.cancel(ticket)
            lastSyncTry[address] = nil
        }
        syncTickets.removeAll()
        syncCompletions.removeAll()
        testExchanges.values.forEach { $0.cancel() }
        testExchanges.removeAll()
        browser.stop()
        cancelDiscoveryProbes()
    }

    private func cancelDiscoveryProbes() {
        probeGeneration &+= 1
        probeExchange?.cancel()
        probeExchange = nil
        probed.removeAll()
        isProbing = false
    }

    /// Swaps keys and addresses over Bluetooth, and only over Bluetooth. `completion` gets false
    /// when the phone couldn't be reached, Keychain is locked, or the phone can't sync.
    func sync(_ address: String, priority: BluetoothLink.Priority = .background,
              completion: ((Bool) -> Void)? = nil) {
        store.ensureKeysLoaded()
        guard !store.areKeysUnavailable, bluetoothIsOn, isPaired(address) else {
            DispatchQueue.main.async { completion?(false) }
            return
        }
        if let completion { syncCompletions[address, default: []].append(completion) }
        if let existing = syncTickets[address] {
            if priority == .user { bluetooth.promote(existing) }
            return
        }
        lastSyncTry[address] = ProcessInfo.processInfo.systemUptime
        var line = ""
        store.updateLink(address) {
            line = WifiSync.begin(&$0, phoneAddress: address, localName: localName)
        }
        syncTickets[address] = bluetooth.send(line, to: address, priority: priority) {
            [weak self] result in
            guard let self else { return }
            self.syncTickets[address] = nil
            let callbacks = self.syncCompletions.removeValue(forKey: address) ?? []
            var synced = false
            switch result {
            case .success(let reply):
                // Removed from the menu while the answer was on its way: don't bring it back.
                if self.store.isPinned(address) {
                    self.store.updateLink(address) {
                        synced = WifiSync.finish(&$0, reply: reply, nowMs: Clock.nowMs())
                    }
                }
            case .failure:
                self.lastSyncTry[address] = nil
            }
            if synced {
                self.onLinksChanged?()
                self.lookAround(again: true)
            }
            callbacks.forEach { $0(synced) }
        }
    }

    // MARK: Testing the link

    /// Asks the phone one encrypted PING over Wi-Fi or Tailscale, never Bluetooth, and reports in
    /// a line what it found. `completion` runs later, never from inside this call.
    func testLink(_ address: String,
                  completion: @escaping (_ ok: Bool, _ text: String) -> Void) {
        testExchanges.removeValue(forKey: address)?.cancel()
        store.reloadKeysIfUnavailable()
        if bluetoothIsOn, !isPaired(address) {
            DispatchQueue.main.async { completion(false, LinkError.notPaired.message) }
            return
        }
        let link = store.link(for: address)
        guard link.isUsable, let peer = peer(address, link) else {
            let nothing = PhoneText.linkTest(nil, synced: link.isSynced)
            DispatchQueue.main.async { completion(nothing.ok, nothing.text) }
            return
        }
        let runId = UUID()
        let cancel = probeRunner(
            link.hosts.map { .host($0, port: link.port) }, peer, localName,
            Self.wifiConnectTimeout, Self.linkTestReadTimeout) { [weak self] probe in
            guard let self, self.testExchanges[address]?.id == runId else { return }
            self.testExchanges[address] = nil
            // Where it answered from is where the next request can go.
            if probe.outcome == .answered { self.noteAddress(address, probe.remoteIp) }
            let found = PhoneText.linkTest(probe)
            completion(found.ok, found.text)
        }
        testExchanges[address] = LinkTest(id: runId, cancel: cancel, completion: completion)
    }

    // MARK: Finding phones on this network

    /// Searches this network for phones, once there is a key to ask them with. `again` asks the
    /// ones already found once more, since there may be a new key they answer to. `restart`
    /// bounces the Bonjour browser after sleep/wake or network transitions.
    func lookAround(again: Bool = false, restart: Bool = false) {
        guard !store.syncedPhones.isEmpty else {
            browser.stop()
            cancelDiscoveryProbes()
            return
        }
        if restart {
            cancelDiscoveryProbes()
            browser.restart()
        } else {
            browser.start()
            if again { cancelDiscoveryProbes() }
        }
        probeNext()
    }

    /// Asks one advertised phone at a time which one it is. Only the right phone can read the
    /// question, and its answer proves who it is.
    private func probeNext() {
        guard !isProbing else { return }
        let now = ProcessInfo.processInfo.systemUptime
        probed = probed.filter { browser.services.contains($0.key) }
        guard let service = browser.services.first(where: {
            probed[$0].map { now - $0 > Self.probeAgainAfter } ?? true
        }) else { return }
        probed[service] = now
        isProbing = true
        identify(service, among: store.syncedPhones, generation: probeGeneration)
    }

    private func identify(_ service: NWEndpoint, among phones: [Phone], generation: Int) {
        guard generation == probeGeneration else { return }
        guard let phone = phones.first else {
            probeExchange = nil
            isProbing = false
            probeNext()
            return
        }
        guard let peer = peer(phone.address, store.link(for: phone.address)) else {
            identify(service, among: Array(phones.dropFirst()), generation: generation)
            return
        }
        probeExchange = WifiExchange.start(
            targets: [.service(service)], peer: peer, localName: localName,
            payload: HotspotCommand.ping.rawValue,
            connectTimeout: Self.probeTimeout, readTimeout: Self.probeTimeout) {
            [weak self] reply in
            guard let self, self.probeGeneration == generation else { return }
            self.probeExchange = nil
            guard let reply else {
                self.identify(service, among: Array(phones.dropFirst()), generation: generation)
                return
            }
            self.noteAddress(phone.address, reply.remoteIp)
            self.isProbing = false
            self.probeNext()
        }
    }
}
