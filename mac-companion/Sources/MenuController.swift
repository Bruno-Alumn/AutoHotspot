// SPDX-License-Identifier: GPL-3.0-only
import AppKit
import CoreBluetooth
import IOBluetooth

/// Owns the menu-bar icon and its menu.
final class MenuController: NSObject, NSMenuDelegate, CBCentralManagerDelegate {
    private struct PhoneState {
        var status: HostStatus?
        /// How the phone last answered, or `.none` when the last try didn't get through.
        var route = Route.none
        var note: String?
        var noteIsError = false
        var lastCheckUptime: TimeInterval?
        var lastAnsweredUptime: TimeInterval?
        var isChecking = false
        var isStale = false
    }

    private struct PhoneItems {
        let header: NSMenuItem
        let wake: NSMenuItem
        let off: NSMenuItem
        let timer: NSMenuItem
        let presets: [NSMenuItem]
        let cancelTimer: NSMenuItem
        let ring: NSMenuItem
        let linkInfo: NSMenuItem
        let testLink: NSMenuItem
        let sync: NSMenuItem
    }

    /// One run of Connect Best Phone, from the click until a phone is chosen.
    private struct PickRun {
        let id = UUID()
        let startedUptime: TimeInterval
        /// Phones that have answered or failed, and whether they are near enough to join.
        var answered: [String: Bool] = [:]
        /// Phones worth waiting for: near last time, or never asked.
        var nearbyBefore: Set<String> = []
    }

    private static let recheckAfter: TimeInterval = 60
    private static let flashTime: TimeInterval = 4
    private static let settleAfterWake: TimeInterval = 5
    /// An answer this recent is as good as asking again.
    private static let pickReuse: TimeInterval = 10
    private static let idleSymbol = "personalhotspot"
    private static let readoutKey = "showBestPhoneInMenuBar"

    let menu = NSMenu()
    private let pinMenu = NSMenu()
    private let store: PhoneStore
    private let courier: PhoneCourier
    private let updater: UpdateChecker
    private let defaults: UserDefaults
    private var statusItem: NSStatusItem?
    /// Used only for the permission prompt and on/off state; IOBluetooth does the talking.
    private var central: CBCentralManager?
    private var bluetoothState: CBManagerState = .unknown
    private var states: [String: PhoneState] = [:]
    private var items: [String: PhoneItems] = [:]
    private var shownPhones: [Phone]?
    private var pick: PickRun?
    private var offTimers: [String: Timer] = [:]
    private var countdown: Timer?
    private var readoutTimer: Timer?
    /// What is written next to the icon, kept so that it is only set when it changes.
    private var shownTitle = ""
    private var flashCount = 0
    private var iconIsAtRest = true
    private var isFlashing = false
    private var lastBusyDescription = "AutoHotspot"
    private var busyKeys: Set<String> = []
    private var wakeWork: DispatchWorkItem?
    private let networkWatch = NetworkWatch()
    private let messageItem = NSMenuItem(title: "", action: nil, keyEquivalent: "")
    private let bestItem = NSMenuItem(title: "Connect Best Phone", action: #selector(connectBest),
                                      keyEquivalent: "b")
    private let topSeparator = NSMenuItem.separator()
    private let refreshItem = NSMenuItem(title: "Refresh All", action: #selector(refreshAll),
                                         keyEquivalent: "r")
    private let readoutItem = NSMenuItem(title: "Show Best Phone in Menu Bar",
                                         action: #selector(toggleReadout), keyEquivalent: "")
    private let loginItem = NSMenuItem(title: "Launch at Login",
                                       action: #selector(toggleLoginItem), keyEquivalent: "")
    private let updateItem = NSMenuItem(title: "", action: #selector(openUpdate),
                                        keyEquivalent: "")
    private let checkUpdatesItem = NSMenuItem(title: "Check for Updates…",
                                              action: #selector(checkForUpdates),
                                              keyEquivalent: "")
    private let autoUpdateItem = NSMenuItem(title: "Check for Updates Automatically",
                                            action: #selector(toggleAutoUpdate),
                                            keyEquivalent: "")

    init(store: PhoneStore = PhoneStore(secrets: KeychainSecretStore()),
         updater: UpdateChecker = UpdateChecker(),
         defaults: UserDefaults = .standard) {
        self.store = store
        self.updater = updater
        self.defaults = defaults
        courier = PhoneCourier(store: store, localName: Host.current().localizedName ?? "Mac")
        super.init()
        menu.delegate = self
        menu.autoenablesItems = false
        pinMenu.delegate = self
        pinMenu.autoenablesItems = false
        messageItem.isEnabled = false
        bestItem.target = self
        bestItem.image = MenuStyle.menuImage("wand.and.stars")
        refreshItem.target = self
        refreshItem.image = MenuStyle.menuImage("arrow.clockwise")
        for item in [readoutItem, loginItem, updateItem, checkUpdatesItem, autoUpdateItem] {
            item.target = self
        }
        readoutItem.toolTip = "Shows the battery and the data left of the phone Connect Best "
            + "Phone would choose, such as 81% · 64G. Your phones are asked every five minutes "
            + "while this is on."
        updateItem.image = MenuStyle.menuImage("arrow.down.circle.fill")
        autoUpdateItem.toolTip = "Asks GitHub once a day whether a newer version is out. "
            + "While this is off, the app contacts nothing but your phones."
        courier.onLinksChanged = { [weak self] in self?.render() }
        updater.onChange = { [weak self] in self?.render() }
        render()
    }

    deinit {
        NSWorkspace.shared.notificationCenter.removeObserver(self)
        networkWatch.stop()
        wakeWork?.cancel()
        offTimers.values.forEach { $0.invalidate() }
        countdown?.invalidate()
        readoutTimer?.invalidate()
    }

    func start() {
        guard statusItem == nil else { return }
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        item.autosaveName = "autohotspot_menubar"
        item.menu = menu
        item.button?.imagePosition = .imageLeading
        statusItem = item
        setIcon(Self.idleSymbol, "AutoHotspot")
        // Hold slightly overdue timers until CoreBluetooth has reported its initial radio state.
        restoreOffTimers(minDelay: Self.settleAfterWake)
        armReadoutTimer()
        updater.start()
        networkWatch.onChange = { [weak self] in
            guard let self else { return }
            self.courier.lookAround(again: true, restart: true)
            self.refreshForReadout()
            self.render()
        }
        networkWatch.start()
        NSWorkspace.shared.notificationCenter.addObserver(
            self, selector: #selector(willSleep), name: NSWorkspace.willSleepNotification,
            object: nil)
        NSWorkspace.shared.notificationCenter.addObserver(
            self, selector: #selector(didWake), name: NSWorkspace.didWakeNotification, object: nil)
        central = CBCentralManager(delegate: self, queue: .main,
                                   options: [CBCentralManagerOptionShowPowerAlertKey: false])
    }

    // MARK: Bluetooth state

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        bluetoothState = central.state
        courier.bluetoothChanged(isOn: bluetoothState == .poweredOn)
        // Wait for a settled Bluetooth state before polling so Wi-Fi-only polls don't block BT at launch.
        if bluetoothState == .unknown || bluetoothState == .resetting {
            render()
            return
        }
        refreshAll()
    }

    private var bluetoothProblem: String? {
        switch bluetoothState {
        case .poweredOn: return nil
        case .poweredOff: return "Bluetooth is off. Turn it on to reach your phones."
        case .unauthorized:
            return "Allow AutoHotspot in System Settings > Privacy & Security > Bluetooth."
        case .unsupported: return "This Mac doesn't support Bluetooth."
        default: return "Waiting for Bluetooth…"
        }
    }

    @objc private func openBluetoothSettings() {
        let target: String
        if bluetoothState == .unauthorized {
            target = "x-apple.systempreferences:com.apple.preference.security?Privacy_Bluetooth"
        } else if #available(macOS 13.0, *) {
            target = "x-apple.systempreferences:com.apple.BluetoothSettings"
        } else {
            target = "x-apple.systempreferences:com.apple.preferences.Bluetooth"
        }
        if let url = URL(string: target) { NSWorkspace.shared.open(url) }
    }

    private func pairedDevices() -> [IOBluetoothDevice] {
        guard bluetoothState == .poweredOn else { return [] }
        return IOBluetoothDevice.pairedDevices() as? [IOBluetoothDevice] ?? []
    }

    private func phone(from device: IOBluetoothDevice) -> Phone? {
        guard let address = device.addressString else { return nil }
        let trimmed = (device.name ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return Phone(address: address, name: trimmed.isEmpty ? address : trimmed)
    }

    private func phone(for item: NSMenuItem) -> Phone? {
        guard let address = item.representedObject as? String else { return nil }
        return store.pinned.first { $0.address == address }
    }

    // MARK: Status checks

    /// Checks pinned phones (nearby first) and looks for AutoHotspot on other paired phones.
    @objc private func refreshAll() {
        store.reloadKeysIfUnavailable()
        let pinned = store.pinned
        let ordered = pinned.sorted { a, b in
            let aNear = states[a.address].map { !$0.isStale && $0.route == .bluetooth } ?? false
            let bNear = states[b.address].map { !$0.isStale && $0.route == .bluetooth } ?? false
            return aNear && !bNear
        }
        ordered.forEach(checkStatus)
        for device in pairedDevices()
        where device.deviceClassMajor == BluetoothDeviceClassMajor(kBluetoothDeviceClassMajorPhone) {
            guard let phone = phone(from: device), !store.isHidden(phone.address),
                  !pinned.contains(where: { $0.address == phone.address }) else { continue }
            checkStatus(phone)
        }
        courier.lookAround(again: true, restart: true)
        render()
    }

    private func checkStatus(_ phone: Phone) {
        let started = courier.send(HotspotCommand.status.rawValue, to: phone.address,
                                   priority: .background) { [weak self] result in
            self?.statusFinished(phone, result)
        }
        guard started else { return }
        if store.isPinned(phone.address) {
            states[phone.address, default: PhoneState()].isChecking = true
            states[phone.address]?.lastCheckUptime = ProcessInfo.processInfo.systemUptime
        }
    }

    private func statusFinished(_ phone: Phone, _ result: DeliveryResult) {
        guard !store.isHidden(phone.address) else { return }
        var state = states[phone.address] ?? PhoneState()
        state.isChecking = false
        state.lastAnsweredUptime = ProcessInfo.processInfo.systemUptime
        state.isStale = true
        state.route = .none
        switch result {
        case .success(let delivery):
            if let status = HostStatus(response: delivery.reply) {
                state.status = status
                state.route = delivery.route
                state.isStale = false
                state.note = nil
                state.noteIsError = false
                if !store.isPinned(phone.address) { store.pin(phone) }
            } else {
                state.note = HotspotRefusal.describe(delivery.reply, phoneName: phone.name)
                    ?? LinkError.badReply.message
                state.noteIsError = true
            }
        case .failure(let error):
            // The line at the top of the menu already says that Bluetooth is off.
            state.note = error == .bluetoothOff ? nil : error.message
            state.noteIsError = true
        }
        if store.isPinned(phone.address) {
            states[phone.address] = state
        } else {
            states[phone.address] = nil
        }
        if pick != nil {
            // Reached over Wi-Fi means out of Bluetooth range, so its hotspot is likely out of
            // range too: it ranks with the phones that didn't answer.
            pick?.answered[phone.address] = !state.isStale && state.route == .bluetooth
            choosePickIfReady()
        }
        render()
    }

    // MARK: Commands

    @objc private func wake(_ sender: NSMenuItem) {
        if let phone = phone(for: sender) { send(.on, to: phone) }
    }

    @objc private func turnOff(_ sender: NSMenuItem) {
        if let phone = phone(for: sender) { send(.off, to: phone) }
    }

    @objc private func ring(_ sender: NSMenuItem) {
        if let phone = phone(for: sender) { send(.ring, to: phone) }
    }

    @discardableResult
    private func send(_ command: HotspotCommand, to phone: Phone,
                      because reason: String? = nil) -> Bool {
        let address = phone.address
        let busyKey = "cmd:\(address):\(command.rawValue)"
        let started = courier.send(command.rawValue, to: address, priority: .user) {
            [weak self] result in
            self?.busyKeys.remove(busyKey)
            self?.commandFinished(command, phone, result, reason)
        }
        guard started else { return false }
        let prefix = reason.map { $0 + ": " } ?? ""
        switch command {
        case .on: setNote(prefix + "Sending wake…", for: address)
        case .off: setNote(prefix + "Sending turn-off…", for: address)
        default: setNote("Ringing…", for: address)
        }
        beginBusy(busyKey, "Contacting \(phone.name)")
        render()
        return true
    }

    private func commandFinished(_ command: HotspotCommand, _ phone: Phone,
                                 _ result: DeliveryResult, _ reason: String?) {
        let address = phone.address
        guard store.isPinned(address) else {
            clearBusyIfIdle()
            return
        }
        var problem: String?
        switch result {
        case .success(let delivery) where command.isSuccess(delivery.reply):
            states[address, default: PhoneState()].route = delivery.route
            let prefix = reason.map { $0 + ": " } ?? ""
            switch command {
            case .on:
                // OK only means the phone got the request, not that the hotspot has switched.
                setNote(prefix + (delivery.route == .tailscale
                    ? "Wake sent, but it may be too far away to join."
                    : "Wake sent. Join its Wi-Fi once it appears."), for: address)
            case .off:
                setNote(prefix + "Turn-off sent.", for: address)
                cancelOffTimer(for: address)
            default:
                setNote("\(phone.name) is ringing.", for: address)
            }
            flash("checkmark.circle.fill", "Sent to \(phone.name)")
        case .success(let delivery):
            states[address, default: PhoneState()].route = delivery.route
            problem = HotspotRefusal.describe(delivery.reply, phoneName: phone.name)
                ?? LinkError.badReply.message
        case .failure(let error):
            states[address, default: PhoneState()].route = .none
            problem = error.message
        }
        if let problem {
            setNote(problem, for: address, isError: true)
            flash("exclamationmark.triangle.fill", problem)
        }
        render()
    }

    private func setNote(_ note: String?, for address: String, isError: Bool = false) {
        states[address, default: PhoneState()].note = note
        states[address]?.noteIsError = isError
    }

    @objc private func togglePin(_ sender: NSMenuItem) {
        guard let address = sender.representedObject as? String else { return }
        if store.isPinned(address) {
            cancelOffTimer(for: address)
            courier.cancelAll(for: address)
            busyKeys = busyKeys.filter { !$0.contains(":\(address)") }
            states[address] = nil
            store.unpin(address)
            courier.lookAround()
            choosePickIfReady()
            clearBusyIfIdle()
        } else {
            let phone = Phone(address: address, name: sender.title)
            store.pin(phone)
            checkStatus(phone)
        }
        render()
    }

    // MARK: Connect Best Phone

    /// Asks every phone at once, ranks the answers and wakes only the winner.
    @objc private func connectBest() {
        let phones = store.pinned
        guard pick == nil, !phones.isEmpty else { return }
        let uptime = ProcessInfo.processInfo.systemUptime
        var run = PickRun(startedUptime: uptime)
        var toAsk: [Phone] = []
        for phone in phones {
            let state = states[phone.address] ?? PhoneState()
            let isNear = !state.isStale && state.route == .bluetooth
            if let answered = state.lastAnsweredUptime, !state.isChecking,
               uptime - answered >= 0, uptime - answered < Self.pickReuse {
                run.answered[phone.address] = isNear
                continue
            }
            if state.lastAnsweredUptime == nil || isNear { run.nearbyBefore.insert(phone.address) }
            toAsk.append(phone)
        }
        let runId = run.id
        pick = run
        beginBusy("pick", "Finding the best phone")
        // Bluetooth asks one phone at a time, so the ones that were near go first and preempt
        // any stale background poll of an out-of-range phone.
        let nearFirst = toAsk.filter { run.nearbyBefore.contains($0.address) }
            + toAsk.filter { !run.nearbyBefore.contains($0.address) }
        for phone in nearFirst {
            checkStatus(phone)
            if run.nearbyBefore.contains(phone.address) {
                courier.promoteStatus(for: phone.address)
            }
        }
        for delay in [SmartPick.gatherWindow, SmartPick.gatherLimit] {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay + 0.05) { [weak self] in
                guard let self, self.pick?.id == runId else { return }
                self.choosePickIfReady()
            }
        }
        choosePickIfReady()
        render()
    }

    private func choosePickIfReady() {
        guard let run = pick else { return }
        let phones = store.pinned
        let waiting = phones.filter { run.answered[$0.address] == nil }
        guard SmartPick.gatherIsDone(
            elapsed: max(0, ProcessInfo.processInfo.systemUptime - run.startedUptime),
            allAnswered: waiting.isEmpty,
            waitingOnNearby: waiting.contains { run.nearbyBefore.contains($0.address) }) else {
            return
        }
        pick = nil
        busyKeys.remove("pick")
        let candidates = phones.map {
            SmartPick.Candidate(address: $0.address, name: $0.name,
                                status: states[$0.address]?.status,
                                live: run.answered[$0.address] == true)
        }
        guard let best = SmartPick.pickBest(candidates, nowMs: Clock.nowMs()),
              let phone = phones.first(where: { $0.address == best.candidate.address }) else {
            flash("exclamationmark.triangle.fill", "No phones to connect")
            render()
            return
        }
        if !send(.on, to: phone, because: "Best phone") {
            clearBusyIfIdle()
        }
        render()
    }

    /// For how long after its answer over Bluetooth a phone counts as near. While the readout
    /// shows, the phones are asked again before this runs out, so the best phone doesn't change
    /// between two checks just because its answer has aged.
    private var liveWindow: TimeInterval {
        showsReadout ? BarReadout.refreshEvery + 60 : 2 * 60
    }

    /// What Connect Best Phone would choose from what is known right now.
    private func likelyBest(_ phones: [Phone], now: Date) -> SmartPick.Pick? {
        let candidates = phones.map { phone -> SmartPick.Candidate in
            let state = states[phone.address] ?? PhoneState()
            let updatedAt = state.status?.updatedAt ?? .distantPast
            let age = now.timeIntervalSince(updatedAt)
            let isRecent = age >= 0 && age < liveWindow
            return SmartPick.Candidate(
                address: phone.address, name: phone.name, status: state.status,
                live: isRecent && !state.isStale && state.route == .bluetooth)
        }
        return SmartPick.pickBest(candidates, nowMs: Clock.nowMs())
    }

    // MARK: Turn-off timers

    @objc private func startOffTimer(_ sender: NSMenuItem) {
        guard let phone = phone(for: sender) else { return }
        let delayMs = Int64(sender.tag) * 60_000
        store.startOffTimer(afterMs: delayMs, for: phone.address)
        armOffTimer(for: phone.address, delayMs: delayMs)
        render()
    }

    @objc private func stopOffTimer(_ sender: NSMenuItem) {
        guard let address = sender.representedObject as? String else { return }
        cancelOffTimer(for: address)
        render()
    }

    /// Picks saved timers up again after a relaunch or a sleep, unless they are long overdue.
    private func restoreOffTimers(minDelay: TimeInterval = 0) {
        for address in store.offTimers.keys {
            if store.isPinned(address), let delayMs = store.resumeOffTimer(address) {
                armOffTimer(for: address, delayMs: delayMs, minDelay: minDelay)
            } else {
                cancelOffTimer(for: address)
            }
        }
        render()
    }

    @objc private func willSleep() {
        networkWatch.stop()
        wakeWork?.cancel()
        wakeWork = nil
        updater.cancel()
        courier.willSleep()
        for address in states.keys {
            states[address]?.isChecking = false
            let hadActiveOp = busyKeys.contains {
                $0 == "test:\(address)" || $0 == "sync:\(address)"
                    || $0.hasPrefix("cmd:\(address):")
            }
            if hadActiveOp {
                states[address]?.note = nil
                states[address]?.noteIsError = false
            }
        }
        pick = nil
        isFlashing = false
        flashCount &+= 1
        busyKeys = busyKeys.filter {
            $0 != "pick" && $0 != "update" && !$0.hasPrefix("test:")
                && !$0.hasPrefix("sync:") && !$0.hasPrefix("cmd:")
        }
        clearBusyIfIdle()
        render()
    }

    /// A timer's clock stands still while the Mac sleeps, so every timer would come late by as
    /// long as that was. They are set again from the saved times, once Bluetooth and the network
    /// have had a moment to come back.
    @objc private func didWake() {
        wakeWork?.cancel()
        store.reloadKeysIfUnavailable()
        // Drop timers that went stale during sleep immediately, and hold slightly overdue ones
        // until Bluetooth and Wi-Fi have had a moment to come back.
        restoreOffTimers(minDelay: Self.settleAfterWake)
        let work = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.wakeWork = nil
            self.networkWatch.start()
            self.courier.lookAround(again: true, restart: true)
            self.refreshForReadout()
            self.updater.checkIfDue()
        }
        wakeWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.settleAfterWake, execute: work)
    }

    private func armOffTimer(for address: String, delayMs: Int64, minDelay: TimeInterval = 0) {
        offTimers[address]?.invalidate()
        let timer = Timer(timeInterval: max(minDelay, Double(delayMs) / 1000), repeats: false) {
            [weak self] _ in self?.offTimerFired(address)
        }
        RunLoop.main.add(timer, forMode: .common)
        offTimers[address] = timer
        if countdown == nil {
            let tick = Timer(timeInterval: 20, repeats: true) { [weak self] _ in self?.render() }
            RunLoop.main.add(tick, forMode: .common)
            countdown = tick
        }
    }

    private func cancelOffTimer(for address: String) {
        store.setOffTimer(nil, for: address)
        disarmOffTimer(for: address)
    }

    private func disarmOffTimer(for address: String) {
        offTimers.removeValue(forKey: address)?.invalidate()
        if offTimers.isEmpty {
            countdown?.invalidate()
            countdown = nil
        }
    }

    private func offTimerFired(_ address: String) {
        let settleGraceMs = Int64(Self.settleAfterWake * 1000) + 5_000
        disarmOffTimer(for: address)
        // The courier settles the saved timer once the phone has answered or can't be reached.
        if store.offTimerIsDue(address, graceMs: settleGraceMs),
           let phone = store.pinned.first(where: { $0.address == address }) {
            let busyKey = "cmd:\(address):timer_off"
            let started = courier.sendDueTurnOff(to: address) { [weak self] outcome in
                guard let self else { return }
                self.busyKeys.remove(busyKey)
                switch outcome {
                case .sent(let result):
                    self.commandFinished(.off, phone, result, "Timer")
                case .skippedTurnedOnSince(let delivery, let status):
                    guard self.store.isPinned(address) else {
                        self.clearBusyIfIdle()
                        return
                    }
                    var state = self.states[address] ?? PhoneState()
                    state.status = status
                    state.route = delivery.route
                    state.isStale = false
                    state.lastAnsweredUptime = ProcessInfo.processInfo.systemUptime
                    state.note = "Timer skipped — hotspot was turned on since."
                    state.noteIsError = false
                    self.states[address] = state
                    self.clearBusyIfIdle()
                    self.render()
                case .cancelled:
                    if self.states[address]?.note == "Timer: Sending turn-off…" {
                        self.setNote(nil, for: address)
                    }
                    self.clearBusyIfIdle()
                    self.render()
                }
            }
            if started {
                setNote("Timer: Sending turn-off…", for: address)
                beginBusy(busyKey, "Contacting \(phone.name)")
            }
        }
        render()
    }

    private func offTimerRemainingMs(_ address: String) -> Int64? {
        guard offTimers[address] != nil else { return nil }
        return store.offTimerLeftMs(address).map { max(0, $0) }
    }

    // MARK: Wi-Fi and Tailscale

    /// Lets the user add an address the phone answers at away from home.
    @objc private func editAddress(_ sender: NSMenuItem) {
        guard let phone = phone(for: sender) else { return }
        var typed = store.link(for: phone.address).customHost
        var problem: String?
        while true {
            let alert = NSAlert()
            alert.messageText = "Address for \(phone.name)"
            alert.informativeText = ([
                "Enter the phone's Tailscale name or IP address to reach it away from home. "
                    + "Leave the field empty to use only the addresses found automatically.",
                problem,
            ] as [String?]).compactMap { $0 }.joined(separator: "\n\n")
            let field = NSTextField(string: typed)
            field.placeholderString = "phone.tailnet.ts.net or 100.x.y.z"
            field.setAccessibilityLabel("Host name or IP address")
            field.usesSingleLineMode = true
            field.cell?.wraps = false
            field.cell?.isScrollable = true
            field.frame = NSRect(x: 0, y: 0, width: 300, height: 24)
            alert.accessoryView = field
            alert.addButton(withTitle: "Save")
            alert.addButton(withTitle: "Cancel")
            alert.layout()
            alert.window.initialFirstResponder = field
            NSApp.activate(ignoringOtherApps: true)
            guard alert.runModal() == .alertFirstButtonReturn else { return }
            typed = field.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
            problem = NetAddress.hostError(typed)
            if problem == nil { break }
        }
        guard store.isPinned(phone.address) else { return }
        store.updateLink(phone.address) { $0.customHost = typed }
        checkStatus(phone)
        render()
    }

    @objc private func syncNow(_ sender: NSMenuItem) {
        guard let phone = phone(for: sender) else { return }
        let busyKey = "sync:\(phone.address)"
        setNote("Syncing over Bluetooth…", for: phone.address)
        beginBusy(busyKey, "Syncing with \(phone.name)")
        courier.sync(phone.address, priority: .user) { [weak self] synced in
            guard let self else { return }
            self.busyKeys.remove(busyKey)
            guard self.store.isPinned(phone.address) else {
                self.clearBusyIfIdle()
                return
            }
            self.report(synced
                ? "Linked. It can now be reached over Wi-Fi or Tailscale."
                : "Couldn't sync. Keep it near, with AutoHotspot 1.9 or later.",
                isError: !synced, for: phone)
        }
        render()
    }

    /// One encrypted PING over Wi-Fi or Tailscale, to see whether and how fast the phone answers.
    @objc private func testLink(_ sender: NSMenuItem) {
        guard let phone = phone(for: sender) else { return }
        let busyKey = "test:\(phone.address)"
        setNote("Testing the link…", for: phone.address)
        beginBusy(busyKey, "Testing the link to \(phone.name)")
        courier.testLink(phone.address) { [weak self] ok, text in
            guard let self else { return }
            self.busyKeys.remove(busyKey)
            guard self.store.isPinned(phone.address) else {
                self.clearBusyIfIdle()
                return
            }
            self.report(text, isError: !ok, for: phone)
        }
        render()
    }

    private func report(_ text: String, isError: Bool, for phone: Phone) {
        setNote(text, for: phone.address, isError: isError)
        flash(isError ? "exclamationmark.triangle.fill" : "checkmark.circle.fill", text)
        render()
    }

    // MARK: Readout in the menu bar

    /// Off unless the user asked for it: the icon alone takes the least room.
    private var showsReadout: Bool {
        get { defaults.bool(forKey: Self.readoutKey) }
        set { defaults.set(newValue, forKey: Self.readoutKey) }
    }

    @objc private func toggleReadout() {
        showsReadout.toggle()
        armReadoutTimer()
        refreshForReadout()
        render()
    }

    /// The menu only asks the phones when it opens, which is too seldom for figures that are on
    /// show all the time.
    private func armReadoutTimer() {
        readoutTimer?.invalidate()
        readoutTimer = nil
        guard showsReadout else { return }
        let tick = Timer(timeInterval: BarReadout.refreshEvery, repeats: true) { [weak self] _ in
            self?.refreshForReadout()
        }
        tick.tolerance = 30
        RunLoop.main.add(tick, forMode: .common)
        readoutTimer = tick
    }

    /// Asks the phones in the menu, and no others, unless they were asked a moment ago.
    private func refreshForReadout() {
        guard showsReadout else { return }
        if store.reloadKeysIfUnavailable() { courier.lookAround(again: true) }
        let uptime = ProcessInfo.processInfo.systemUptime
        for phone in store.pinned {
            let needsCheck = states[phone.address]?.lastCheckUptime
                .map { uptime - $0 > Self.recheckAfter } ?? true
            if needsCheck { checkStatus(phone) }
        }
        // Also drops figures that have grown too old to show.
        render()
    }

    // MARK: Launch at login

    @objc private func toggleLoginItem() {
        let enable = !LoginItem.isEnabled
        do {
            try LoginItem.setEnabled(enable)
        } catch where !LoginItem.needsApproval {
            let alert = NSAlert()
            alert.alertStyle = .warning
            alert.messageText = enable ? "Couldn't turn on Launch at Login"
                : "Couldn't turn off Launch at Login"
            alert.informativeText = error.localizedDescription
            show(alert)
        } catch {
            // macOS says more below: the user has to allow it first.
        }
        if enable, LoginItem.needsApproval {
            let alert = NSAlert()
            alert.messageText = "Allow AutoHotspot to open at login"
            alert.informativeText = "macOS has turned this off for AutoHotspot. Turn it back on "
                + "under System Settings > General > Login Items."
            alert.addButton(withTitle: "Open Login Items")
            alert.addButton(withTitle: "Not Now")
            if show(alert) == .alertFirstButtonReturn { LoginItem.openSettings() }
        }
        render()
    }

    // MARK: Updates

    @objc private func checkForUpdates() {
        guard !updater.isChecking else { return }
        beginBusy("update", "Checking for updates")
        updater.check { [weak self] result in
            guard let self else { return }
            self.busyKeys.remove("update")
            self.clearBusyIfIdle()
            self.showUpdateResult(result)
        }
    }

    @objc private func toggleAutoUpdate() {
        updater.checksAutomatically.toggle()
        render()
    }

    @objc private func openUpdate() {
        if let update = updater.available { NSWorkspace.shared.open(update.downloadURL) }
    }

    /// The answer to Check for Updates. The daily look says nothing: what it finds shows up in
    /// the menu.
    private func showUpdateResult(_ result: Result<UpdateOutcome, UpdateError>) {
        let current = updater.current.map { "\($0)" } ?? "an unknown version"
        let alert = NSAlert()
        switch result {
        case .success(.available(let update)):
            alert.messageText = "AutoHotspot \(update.version) is available"
            if update.isDirectDownload {
                alert.informativeText = "You have \(current). The download is a zip with the new "
                    + "app: quit AutoHotspot, then put the new app in place of the old one."
                alert.addButton(withTitle: "Download")
                alert.addButton(withTitle: "Later")
                alert.addButton(withTitle: "Release Notes")
            } else {
                alert.informativeText = "You have \(current). The release's page says how to get "
                    + "the new version."
                alert.addButton(withTitle: "Open Release Page")
                alert.addButton(withTitle: "Later")
            }
            switch show(alert) {
            case .alertFirstButtonReturn: NSWorkspace.shared.open(update.downloadURL)
            case .alertThirdButtonReturn: NSWorkspace.shared.open(update.pageURL)
            default: break
            }
        case .success(.upToDate(let latest)):
            alert.messageText = "AutoHotspot is up to date"
            alert.informativeText = updater.current.map { $0 > latest } == true
                ? "You have \(current), which is newer than the latest release, \(latest)."
                : "\(current) is the newest version."
            show(alert)
        case .failure(let error):
            alert.alertStyle = .warning
            alert.messageText = "Couldn't check for updates"
            alert.informativeText = error.message
            show(alert)
        }
    }

    /// The app has no windows and stays in the background, so an alert has to be brought forward.
    @discardableResult
    private func show(_ alert: NSAlert) -> NSApplication.ModalResponse {
        NSApp.activate(ignoringOtherApps: true)
        return alert.runModal()
    }

    // MARK: Icon

    private func setIcon(_ symbol: String, _ description: String) {
        iconIsAtRest = symbol == Self.idleSymbol
        statusItem?.button?.image = MenuStyle.statusBarImage(symbol, description: description)
        statusItem?.button?.toolTip = description
        statusItem?.button?.setAccessibilityLabel(description)
    }

    private func beginBusy(_ key: String, _ description: String) {
        busyKeys.insert(key)
        lastBusyDescription = description
        isFlashing = false
        flashCount += 1
        setIcon("antenna.radiowaves.left.and.right", description)
    }

    private func clearBusyIfIdle() {
        guard busyKeys.isEmpty, !isFlashing, !iconIsAtRest else { return }
        setIcon(Self.idleSymbol, "AutoHotspot")
        renderStatusItem(store.pinned, now: Date())
    }

    /// The menu has closed by the time a command finishes, so the icon shows the outcome.
    private func flash(_ symbol: String, _ description: String) {
        isFlashing = true
        flashCount += 1
        let current = flashCount
        setIcon(symbol, description)
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.flashTime) { [weak self] in
            guard let self, self.flashCount == current else { return }
            self.isFlashing = false
            if self.busyKeys.isEmpty {
                self.setIcon(Self.idleSymbol, "AutoHotspot")
                self.renderStatusItem(self.store.pinned, now: Date())
            } else {
                self.setIcon("antenna.radiowaves.left.and.right", self.lastBusyDescription)
            }
        }
    }

    /// Dims the icon when no phone can be reached. Beside it go the best phone's figures, for
    /// those who turned them on, and the time until the next turn-off.
    private func renderStatusItem(_ phones: [Phone], now: Date) {
        guard let button = statusItem?.button else { return }
        let nowMs = Clock.nowMs()
        let unreachable = !phones.isEmpty && !phones.contains { courier.canReach($0.address) }
        button.appearsDisabled = unreachable
        let best = likelyBest(phones, now: now)
        let next = phones.compactMap { offTimerRemainingMs($0.address) }.min()
        let title = BarReadout.title(
            readout: showsReadout ? BarReadout.text(best?.candidate.status, nowMs: nowMs) : "",
            countdown: next.map { OffTimer.short(remainingMs: $0) } ?? "")
        // The item is as wide as its title, and every change of width moves its neighbours in
        // the menu bar. So the title is only touched when it reads differently.
        if title != shownTitle {
            shownTitle = title
            button.attributedTitle = MenuStyle.statusBarTitle(title)
        }
        // A result or "contacting" keeps its own description for as long as it shows.
        guard iconIsAtRest else { return }
        var spoken = ["AutoHotspot"]
        if unreachable {
            spoken.append("no phones reachable")
        } else if let best {
            spoken.append(best.reason)
        }
        if let next {
            spoken.append("hotspot turns off in " + OffTimer.spoken(remainingMs: next))
        }
        button.setAccessibilityLabel(spoken.joined(separator: ", "))
        if let best {
            button.toolTip = "AutoHotspot – " + best.reason
        } else {
            button.toolTip = unreachable ? "AutoHotspot – No phones reachable" : "AutoHotspot"
        }
    }

    // MARK: Menu

    func menuNeedsUpdate(_ menu: NSMenu) {
        if menu === pinMenu {
            rebuildPinMenu()
            return
        }
        guard menu === self.menu else { return }
        if store.reloadKeysIfUnavailable() { courier.lookAround(again: true) }
        let uptime = ProcessInfo.processInfo.systemUptime
        let ordered = store.pinned.sorted { a, b in
            let aNear = states[a.address].map { !$0.isStale && $0.route == .bluetooth } ?? false
            let bNear = states[b.address].map { !$0.isStale && $0.route == .bluetooth } ?? false
            return aNear && !bNear
        }
        for phone in ordered {
            let needsCheck = states[phone.address]?.lastCheckUptime
                .map { uptime - $0 > Self.recheckAfter } ?? true
            if needsCheck { checkStatus(phone) }
        }
        courier.lookAround()
        render()
    }

    /// Rebuilds only when the phone list changes, so results can arrive while the menu is open.
    private func render() {
        let phones = store.pinned
        if phones != shownPhones { rebuild(phones) }
        let now = Date()
        let nowMs = Clock.nowMs()
        let anyReachable = phones.contains { courier.canReach($0.address) }

        var message = bluetoothProblem
        let canOpenSettings = bluetoothState == .unauthorized || bluetoothState == .poweredOff
        if message != nil, bluetoothState == .poweredOff, anyReachable {
            message = "Bluetooth is off. Only phones linked over Wi-Fi or Tailscale answer."
        } else if message == nil, store.areKeysUnavailable {
            message = "Keychain is locked. Unlock it and refresh to restore Wi-Fi and Tailscale links."
        } else if message == nil, phones.isEmpty {
            message = "No phones yet. Pair in Bluetooth, turn on Remote wake, then refresh."
        }
        if let message {
            let wrapped = MenuStyle.wrap(message, limit: 46)
            messageItem.title = message
            var attrs: [NSAttributedString.Key: Any] = [.font: NSFont.menuFont(ofSize: 0)]
            // Omit foregroundColor on clickable items so AppKit inverts text on highlight.
            if !canOpenSettings { attrs[.foregroundColor] = NSColor.secondaryLabelColor }
            messageItem.attributedTitle = NSAttributedString(string: wrapped, attributes: attrs)
            messageItem.setAccessibilityLabel(message)
        } else {
            messageItem.title = ""
            messageItem.attributedTitle = nil
            messageItem.setAccessibilityLabel(nil)
        }
        messageItem.isHidden = message == nil
        messageItem.target = canOpenSettings ? self : nil
        messageItem.action = canOpenSettings ? #selector(openBluetoothSettings) : nil
        messageItem.isEnabled = canOpenSettings
        messageItem.image = canOpenSettings ? MenuStyle.menuImage("gearshape") : nil
        messageItem.toolTip = canOpenSettings ? "Click to open Bluetooth settings" : nil
        messageItem.setAccessibilityHelp(canOpenSettings ? "Opens Bluetooth settings" : nil)
        let anyChecking = phones.contains { states[$0.address]?.isChecking == true }
        refreshItem.title = anyChecking ? "Refreshing…" : "Refresh All"
        refreshItem.isEnabled = bluetoothProblem == nil || anyReachable || store.areKeysUnavailable

        bestItem.isHidden = phones.count < 2
        bestItem.isEnabled = pick == nil && anyReachable
        topSeparator.isHidden = messageItem.isHidden && bestItem.isHidden
        let hint = pick != nil ? "Asking your phones…" : likelyBest(phones, now: now)?.reason
        if #available(macOS 14.4, *) {
            bestItem.subtitle = hint
        } else {
            bestItem.toolTip = hint
        }
        bestItem.setAccessibilityHelp(hint)

        for phone in phones {
            guard let row = items[phone.address] else { continue }
            let state = states[phone.address] ?? PhoneState()
            let remaining = offTimerRemainingMs(phone.address)
            let asOf = staleTimestamp(for: state)
            row.header.attributedTitle = header(phone, state, timerMs: remaining, asOf: asOf,
                                                nowMs: nowMs)
            row.header.setAccessibilityLabel(spokenSummary(phone, state, timerMs: remaining,
                                                           asOf: asOf, nowMs: nowMs))
            let reachable = courier.canReach(phone.address)
            [row.wake, row.off, row.ring].forEach { $0.isEnabled = reachable }
            row.timer.isEnabled = reachable || remaining != nil
            row.presets.forEach { $0.isEnabled = reachable }
            row.timer.title = remaining.map {
                "Turns Off in " + OffTimer.activeShort(remainingMs: $0)
            } ?? "Turn Off In"
            row.timer.setAccessibilityLabel(remaining.map {
                "Turns off in " + OffTimer.spoken(remainingMs: $0)
            })
            row.cancelTimer.isEnabled = remaining != nil
            let link = store.link(for: phone.address)
            let linkSummary = store.areKeysUnavailable && !link.isUsable
                ? "Keychain is locked. Unlock it and refresh to restore this link."
                : PhoneText.link(link, nowMs: nowMs)
            row.linkInfo.attributedTitle = MenuStyle.line(
                [.text(MenuStyle.wrap(linkSummary, limit: 46))])
            row.linkInfo.setAccessibilityLabel(linkSummary)
            row.testLink.isEnabled = link.isUsable
            row.sync.isEnabled = courier.bluetoothIsOn && !store.areKeysUnavailable
        }

        readoutItem.state = showsReadout ? .on : .off
        // A dash while macOS waits for the user to allow it in System Settings.
        loginItem.state = LoginItem.isEnabled ? .on : LoginItem.needsApproval ? .mixed : .off
        updateItem.title = updater.available?.menuTitle ?? ""
        updateItem.isHidden = updater.available == nil
        checkUpdatesItem.title = updater.isChecking ? "Checking for Updates…"
            : "Check for Updates…"
        checkUpdatesItem.isEnabled = !updater.isChecking
        autoUpdateItem.state = updater.checksAutomatically ? .on : .off
        renderStatusItem(phones, now: now)
    }

    private func staleTimestamp(for state: PhoneState) -> String? {
        guard let status = state.status, state.isStale else { return nil }
        let dateStyle: DateFormatter.Style = Calendar.current.isDateInToday(status.updatedAt)
            ? .none : .short
        return DateFormatter.localizedString(from: status.updatedAt, dateStyle: dateStyle,
                                             timeStyle: .short)
    }

    private func header(_ phone: Phone, _ state: PhoneState, timerMs: Int64?, asOf: String?,
                        nowMs: Int64) -> NSAttributedString {
        var lines: [NSAttributedString] = []
        if let status = state.status {
            let fresh = !state.isStale
            if let vitals = MenuStyle.vitals(status, fresh: fresh, asOf: asOf) {
                lines.append(vitals)
            }
            lines.append(MenuStyle.data(status, fresh: fresh, nowMs: nowMs))
            if state.isChecking { lines.append(MenuStyle.line([.text("Checking…")])) }
        } else if state.isChecking {
            lines.append(MenuStyle.line([.text("Checking…")]))
        } else if state.note == nil {
            lines.append(MenuStyle.line([.text("Not checked yet")]))
        }
        if let timerMs {
            lines.append(MenuStyle.line([
                .symbol("timer"),
                .text(" Hotspot turns off in " + OffTimer.activeShort(remainingMs: timerMs)),
            ]))
        }
        if let note = state.note {
            lines.append(MenuStyle.note(note, isError: state.noteIsError))
        }
        return MenuStyle.header(name: phone.name, badge: state.route.badge, lines: lines)
    }

    /// The header's symbols say nothing to VoiceOver, so it gets the same facts in words.
    private func spokenSummary(_ phone: Phone, _ state: PhoneState, timerMs: Int64?,
                               asOf: String?, nowMs: Int64) -> String {
        var parts = [phone.name]
        if let badge = state.route.badge { parts.append("reached over " + badge) }
        if let status = state.status {
            parts.append(PhoneText.spokenSummary(status, fresh: !state.isStale, nowMs: nowMs))
            if let asOf { parts.append("as of " + asOf) }
        } else if state.isChecking {
            parts.append("checking")
        } else if state.note == nil {
            parts.append("not checked yet")
        }
        if state.status != nil, state.isChecking { parts.append("checking") }
        if let timerMs {
            parts.append("hotspot turns off in " + OffTimer.spoken(remainingMs: timerMs))
        }
        if let note = state.note { parts.append(note) }
        return parts.joined(separator: ", ")
    }

    private func rebuild(_ phones: [Phone]) {
        shownPhones = phones
        items.removeAll()
        menu.removeAllItems()
        menu.addItem(messageItem)
        menu.addItem(bestItem)
        menu.addItem(topSeparator)

        for phone in phones {
            let header = NSMenuItem(title: phone.name, action: nil, keyEquivalent: "")
            header.isEnabled = false

            let timerMenu = NSMenu()
            timerMenu.autoenablesItems = false
            let presets = OffTimer.presetMinutes.map { minutes -> NSMenuItem in
                let item = actionItem("\(minutes) Minutes", nil, #selector(startOffTimer), phone)
                item.tag = minutes
                return item
            }
            let cancelTimer = actionItem("Cancel Timer", nil, #selector(stopOffTimer), phone)
            (presets + [.separator(), cancelTimer]).forEach(timerMenu.addItem)
            let timer = NSMenuItem(title: "Turn Off In", action: nil, keyEquivalent: "")
            timer.image = MenuStyle.menuImage("timer")
            timer.submenu = timerMenu

            let linkMenu = NSMenu()
            linkMenu.autoenablesItems = false
            let linkInfo = NSMenuItem(title: "", action: nil, keyEquivalent: "")
            linkInfo.isEnabled = false
            let address = actionItem("Set Address…", nil, #selector(editAddress), phone)
            let testLink = actionItem("Test Link", nil, #selector(testLink), phone)
            let sync = actionItem("Sync Over Bluetooth", nil, #selector(syncNow), phone)
            [linkInfo, .separator(), address, testLink, sync].forEach(linkMenu.addItem)
            let network = NSMenuItem(title: "Wi-Fi & Tailscale", action: nil, keyEquivalent: "")
            network.image = MenuStyle.menuImage("network")
            network.submenu = linkMenu

            let row = PhoneItems(
                header: header,
                wake: actionItem("Wake Hotspot", "personalhotspot", #selector(wake), phone),
                off: actionItem("Turn Off Hotspot", "power", #selector(turnOff), phone),
                timer: timer, presets: presets, cancelTimer: cancelTimer,
                ring: actionItem("Ring Phone", "bell", #selector(ring), phone),
                linkInfo: linkInfo, testLink: testLink, sync: sync)
            items[phone.address] = row
            [row.header, row.wake, row.off, row.timer, row.ring, network, .separator()]
                .forEach(menu.addItem)
        }

        menu.addItem(refreshItem)
        let choose = NSMenuItem(title: "Choose Paired Phones", action: nil, keyEquivalent: "")
        choose.image = MenuStyle.menuImage("checklist")
        choose.submenu = pinMenu
        menu.addItem(choose)
        menu.addItem(.separator())
        menu.addItem(readoutItem)
        if LoginItem.isSupported { menu.addItem(loginItem) }
        menu.addItem(.separator())
        // Without a version of its own, as when run outside its bundle, there is nothing to
        // compare a release with.
        if updater.current != nil {
            [updateItem, checkUpdatesItem, autoUpdateItem, .separator()].forEach(menu.addItem)
        }
        let quit = NSMenuItem(title: "Quit AutoHotspot",
                              action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        quit.target = NSApp
        menu.addItem(quit)
    }

    private func actionItem(_ title: String, _ symbol: String?, _ action: Selector,
                            _ phone: Phone) -> NSMenuItem {
        let item = NSMenuItem(title: title, action: action, keyEquivalent: "")
        item.target = self
        item.representedObject = phone.address
        item.image = symbol.flatMap(MenuStyle.menuImage)
        return item
    }

    /// Lists every paired device, phones first, since some devices report an unusual class.
    private func rebuildPinMenu() {
        pinMenu.removeAllItems()
        let pinned = store.pinned
        let pinnedAddrs = Set(pinned.map(\.address))
        var others: [(phone: Phone, isPhone: Bool)] = []
        for device in pairedDevices() {
            guard let phone = phone(from: device), !pinnedAddrs.contains(phone.address),
                  !others.contains(where: { $0.phone.address == phone.address }) else { continue }
            let isPhone = device.deviceClassMajor
                == BluetoothDeviceClassMajor(kBluetoothDeviceClassMajorPhone)
            others.append((phone, isPhone))
        }
        others.sort { a, b in
            if a.isPhone != b.isPhone { return a.isPhone }
            let order = a.phone.name.localizedCaseInsensitiveCompare(b.phone.name)
            return order == .orderedSame ? a.phone.address < b.phone.address
                : order == .orderedAscending
        }
        let choices = pinned + others.map(\.phone)
        if choices.isEmpty {
            let empty = NSMenuItem(title: bluetoothProblem ?? "No paired devices",
                                   action: nil, keyEquivalent: "")
            empty.isEnabled = false
            pinMenu.addItem(empty)
        }
        for phone in choices {
            let item = NSMenuItem(title: phone.name, action: #selector(togglePin), keyEquivalent: "")
            item.target = self
            item.representedObject = phone.address
            item.state = store.isPinned(phone.address) ? .on : .off
            pinMenu.addItem(item)
        }
        if let problem = bluetoothProblem, !choices.isEmpty {
            pinMenu.addItem(.separator())
            let note = NSMenuItem(title: problem, action: nil, keyEquivalent: "")
            note.isEnabled = false
            pinMenu.addItem(note)
        }
    }
}
