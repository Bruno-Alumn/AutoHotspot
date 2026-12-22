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
        var lastCheck: Date?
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
        let startedAt: Date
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

    let menu = NSMenu()
    private let pinMenu = NSMenu()
    private let store: PhoneStore
    private let courier: PhoneCourier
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
    private var flashCount = 0
    private var iconIsAtRest = true
    private let messageItem = NSMenuItem(title: "", action: nil, keyEquivalent: "")
    private let bestItem = NSMenuItem(title: "Connect Best Phone", action: #selector(connectBest),
                                      keyEquivalent: "b")
    private let refreshItem = NSMenuItem(title: "Refresh All", action: #selector(refreshAll),
                                         keyEquivalent: "r")

    init(store: PhoneStore = PhoneStore(secrets: KeychainSecretStore())) {
        self.store = store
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
        courier.onLinksChanged = { [weak self] in self?.render() }
        render()
    }

    func start() {
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        item.autosaveName = "autohotspot_menubar"
        item.isVisible = true
        item.menu = menu
        item.button?.imagePosition = .imageLeading
        statusItem = item
        setIcon(Self.idleSymbol, "AutoHotspot")
        restoreOffTimers()
        NSWorkspace.shared.notificationCenter.addObserver(
            self, selector: #selector(didWake), name: NSWorkspace.didWakeNotification, object: nil)
        central = CBCentralManager(delegate: self, queue: .main,
                                   options: [CBCentralManagerOptionShowPowerAlertKey: false])
    }

    // MARK: Bluetooth state

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        bluetoothState = central.state
        courier.bluetoothChanged(isOn: bluetoothState == .poweredOn)
        // Without Bluetooth, phones linked over Wi-Fi or Tailscale still answer.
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

    private func pairedDevices() -> [IOBluetoothDevice] {
        guard bluetoothState == .poweredOn else { return [] }
        return IOBluetoothDevice.pairedDevices() as? [IOBluetoothDevice] ?? []
    }

    private func phone(from device: IOBluetoothDevice) -> Phone? {
        guard let address = device.addressString else { return nil }
        return Phone(address: address, name: device.name ?? address)
    }

    private func phone(for item: NSMenuItem) -> Phone? {
        guard let address = item.representedObject as? String else { return nil }
        return store.pinned.first { $0.address == address }
    }

    // MARK: Status checks

    /// Checks pinned phones and looks for AutoHotspot on other paired phones.
    @objc private func refreshAll() {
        let pinned = store.pinned
        pinned.forEach(checkStatus)
        for device in pairedDevices()
        where device.deviceClassMajor == BluetoothDeviceClassMajor(kBluetoothDeviceClassMajorPhone) {
            guard let phone = phone(from: device), !store.isHidden(phone.address),
                  !pinned.contains(where: { $0.address == phone.address }) else { continue }
            checkStatus(phone)
        }
        courier.lookAround()
        render()
    }

    private func checkStatus(_ phone: Phone) {
        let started = courier.send(HotspotCommand.status.rawValue, to: phone.address,
                                   priority: .background) { [weak self] result in
            self?.statusFinished(phone, result)
        }
        guard started else { return }
        states[phone.address, default: PhoneState()].isChecking = true
        states[phone.address]?.lastCheck = Date()
    }

    private func statusFinished(_ phone: Phone, _ result: DeliveryResult) {
        var state = states[phone.address] ?? PhoneState()
        state.isChecking = false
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
                if !store.isHidden(phone.address), !store.isPinned(phone.address) { store.pin(phone) }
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
        states[phone.address] = state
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

    private func send(_ command: HotspotCommand, to phone: Phone, because reason: String? = nil) {
        let address = phone.address
        let started = courier.send(command.rawValue, to: address, priority: .user) {
            [weak self] result in
            self?.commandFinished(command, phone, result, reason)
        }
        guard started else { return }
        let prefix = reason.map { $0 + ": " } ?? ""
        switch command {
        case .on: setNote(prefix + "Sending wake…", for: address)
        case .off: setNote(prefix + "Sending turn-off…", for: address)
        default: setNote("Ringing…", for: address)
        }
        showBusy("Contacting \(phone.name)")
        render()
    }

    private func commandFinished(_ command: HotspotCommand, _ phone: Phone,
                                 _ result: DeliveryResult, _ reason: String?) {
        let address = phone.address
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
            store.unpin(address)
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
        let now = Date()
        var run = PickRun(startedAt: now)
        var toAsk: [Phone] = []
        for phone in phones {
            let state = states[phone.address] ?? PhoneState()
            let isNear = !state.isStale && state.route == .bluetooth
            if let last = state.lastCheck, !state.isChecking,
               now.timeIntervalSince(last) < Self.pickReuse {
                run.answered[phone.address] = isNear
                continue
            }
            if state.lastCheck == nil || isNear { run.nearbyBefore.insert(phone.address) }
            toAsk.append(phone)
        }
        pick = run
        showBusy("Finding the best phone")
        // Bluetooth asks one phone at a time, so the ones that were near go first.
        let nearFirst = toAsk.filter { run.nearbyBefore.contains($0.address) }
            + toAsk.filter { !run.nearbyBefore.contains($0.address) }
        nearFirst.forEach(checkStatus)
        for delay in [SmartPick.gatherWindow, SmartPick.gatherLimit] {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay + 0.05) { [weak self] in
                guard let self, self.pick?.startedAt == now else { return }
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
            elapsed: Date().timeIntervalSince(run.startedAt), allAnswered: waiting.isEmpty,
            waitingOnNearby: waiting.contains { run.nearbyBefore.contains($0.address) }) else {
            return
        }
        pick = nil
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
        send(.on, to: phone, because: "Best phone")
        render()
    }

    /// What Connect Best Phone would choose from what is known right now.
    private func likelyBest(_ phones: [Phone], now: Date) -> SmartPick.Pick? {
        let candidates = phones.map { phone -> SmartPick.Candidate in
            let state = states[phone.address] ?? PhoneState()
            let isRecent = now.timeIntervalSince(state.lastCheck ?? .distantPast) < 2 * 60
            return SmartPick.Candidate(
                address: phone.address, name: phone.name, status: state.status,
                live: isRecent && !state.isStale && state.route == .bluetooth)
        }
        return SmartPick.pickBest(candidates, nowMs: Clock.nowMs())
    }

    // MARK: Turn-off timers

    @objc private func startOffTimer(_ sender: NSMenuItem) {
        guard let phone = phone(for: sender) else { return }
        let fireAtMs = Clock.nowMs() + Int64(sender.tag) * 60_000
        store.setOffTimer(fireAtMs, for: phone.address)
        armOffTimer(for: phone.address, fireAtMs: fireAtMs)
        render()
    }

    @objc private func stopOffTimer(_ sender: NSMenuItem) {
        guard let address = sender.representedObject as? String else { return }
        cancelOffTimer(for: address)
        render()
    }

    /// Picks saved timers up again after a relaunch or a sleep, unless they are long overdue.
    private func restoreOffTimers() {
        let nowMs = Clock.nowMs()
        for (address, fireAtMs) in store.offTimers {
            if store.isPinned(address),
               OffTimer.restoreDelayMs(fireAtMs: fireAtMs, nowMs: nowMs) != nil {
                armOffTimer(for: address, fireAtMs: fireAtMs)
            } else {
                cancelOffTimer(for: address)
            }
        }
        render()
    }

    /// A timer's clock stands still while the Mac sleeps, so every timer would come late by as
    /// long as that was. They are set again from the saved times, once Bluetooth and the network
    /// have had a moment to come back.
    @objc private func didWake() {
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.settleAfterWake) { [weak self] in
            self?.restoreOffTimers()
        }
    }

    private func armOffTimer(for address: String, fireAtMs: Int64) {
        offTimers[address]?.invalidate()
        let timer = Timer(fire: Date(timeIntervalSince1970: Double(fireAtMs) / 1000), interval: 0,
                          repeats: false) { [weak self] _ in self?.offTimerFired(address) }
        RunLoop.main.add(timer, forMode: .common)
        offTimers[address] = timer
        if countdown == nil {
            let tick = Timer(timeInterval: 20, repeats: true) { [weak self] _ in self?.render() }
            RunLoop.main.add(tick, forMode: .common)
            countdown = tick
        }
    }

    private func cancelOffTimer(for address: String) {
        offTimers.removeValue(forKey: address)?.invalidate()
        store.setOffTimer(nil, for: address)
        if offTimers.isEmpty {
            countdown?.invalidate()
            countdown = nil
        }
    }

    private func offTimerFired(_ address: String) {
        cancelOffTimer(for: address)
        if let phone = store.pinned.first(where: { $0.address == address }) {
            send(.off, to: phone, because: "Timer")
        }
        render()
    }

    private func offTimerRemainingMs(_ address: String, nowMs: Int64) -> Int64? {
        guard offTimers[address] != nil, let fireAtMs = store.offTimers[address] else { return nil }
        return OffTimer.remainingMs(fireAtMs: fireAtMs, nowMs: nowMs)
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
            field.frame = NSRect(x: 0, y: 0, width: 300, height: 24)
            alert.accessoryView = field
            alert.addButton(withTitle: "Save")
            alert.addButton(withTitle: "Cancel")
            alert.window.initialFirstResponder = field
            NSApp.activate(ignoringOtherApps: true)
            guard alert.runModal() == .alertFirstButtonReturn else { return }
            typed = field.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
            problem = NetAddress.hostError(typed)
            if problem == nil { break }
        }
        store.updateLink(phone.address) { $0.customHost = typed }
        checkStatus(phone)
        render()
    }

    @objc private func syncNow(_ sender: NSMenuItem) {
        guard let phone = phone(for: sender) else { return }
        setNote("Syncing over Bluetooth…", for: phone.address)
        showBusy("Syncing with \(phone.name)")
        courier.sync(phone.address) { [weak self] synced in
            self?.report(synced
                ? "Linked. It can now be reached over Wi-Fi or Tailscale."
                : "Couldn't sync. Keep it near, with AutoHotspot 1.9 or later.",
                isError: !synced, for: phone)
        }
        render()
    }

    /// One encrypted PING over Wi-Fi or Tailscale, to see whether and how fast the phone answers.
    @objc private func testLink(_ sender: NSMenuItem) {
        guard let phone = phone(for: sender) else { return }
        setNote("Testing the link…", for: phone.address)
        showBusy("Testing the link to \(phone.name)")
        courier.testLink(phone.address) { [weak self] ok, text in
            self?.report(text, isError: !ok, for: phone)
        }
        render()
    }

    private func report(_ text: String, isError: Bool, for phone: Phone) {
        setNote(text, for: phone.address, isError: isError)
        flash(isError ? "exclamationmark.triangle.fill" : "checkmark.circle.fill", text)
        render()
    }

    // MARK: Icon

    private func setIcon(_ symbol: String, _ description: String) {
        iconIsAtRest = symbol == Self.idleSymbol
        statusItem?.button?.image = MenuStyle.statusBarImage(symbol, description: description)
        statusItem?.button?.toolTip = description
    }

    private func showBusy(_ description: String) {
        flashCount += 1
        setIcon("antenna.radiowaves.left.and.right", description)
    }

    /// The menu has closed by the time a command finishes, so the icon shows the outcome.
    private func flash(_ symbol: String, _ description: String) {
        flashCount += 1
        let current = flashCount
        setIcon(symbol, description)
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.flashTime) { [weak self] in
            guard let self, self.flashCount == current else { return }
            self.setIcon(Self.idleSymbol, "AutoHotspot")
            self.renderStatusItem(self.store.pinned, now: Date())
        }
    }

    /// Dims the icon when no phone can be reached, and shows the next turn-off beside it.
    private func renderStatusItem(_ phones: [Phone], now: Date) {
        guard let button = statusItem?.button else { return }
        let nowMs = Clock.nowMs()
        button.appearsDisabled = !phones.isEmpty && !phones.contains { courier.canReach($0.address) }
        let next = phones.compactMap { offTimerRemainingMs($0.address, nowMs: nowMs) }.min()
        button.attributedTitle = MenuStyle.statusBarTitle(
            next.map { " " + OffTimer.short(remainingMs: $0) } ?? "")
        // A result or "contacting" keeps its own description for as long as it shows.
        guard iconIsAtRest else { return }
        if let best = likelyBest(phones, now: now) {
            button.toolTip = "AutoHotspot – " + best.reason
        } else {
            button.toolTip = "AutoHotspot"
        }
    }

    // MARK: Menu

    func menuNeedsUpdate(_ menu: NSMenu) {
        if menu === pinMenu {
            rebuildPinMenu()
            return
        }
        guard menu === self.menu else { return }
        for phone in store.pinned {
            let last = states[phone.address]?.lastCheck ?? .distantPast
            if Date().timeIntervalSince(last) > Self.recheckAfter { checkStatus(phone) }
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
        if message != nil, bluetoothState == .poweredOff, anyReachable {
            message = "Bluetooth is off. Only phones linked over Wi-Fi or Tailscale answer."
        } else if message == nil, phones.isEmpty {
            message = "No phones yet. Turn on Allow remote wake, then refresh."
        }
        messageItem.title = message ?? ""
        messageItem.isHidden = message == nil
        refreshItem.isEnabled = bluetoothProblem == nil || anyReachable

        bestItem.isHidden = phones.isEmpty
        bestItem.isEnabled = pick == nil && anyReachable
        let hint = pick != nil ? "Asking your phones…" : likelyBest(phones, now: now)?.reason
        if #available(macOS 14.4, *) {
            bestItem.subtitle = hint
        } else {
            bestItem.toolTip = hint
        }

        for phone in phones {
            guard let row = items[phone.address] else { continue }
            let state = states[phone.address] ?? PhoneState()
            let remaining = offTimerRemainingMs(phone.address, nowMs: nowMs)
            row.header.attributedTitle = header(phone, state, timerMs: remaining, nowMs: nowMs)
            row.header.setAccessibilityLabel(spokenSummary(phone, state, nowMs: nowMs))
            let reachable = courier.canReach(phone.address)
            [row.wake, row.off, row.timer, row.ring].forEach { $0.isEnabled = reachable }
            row.timer.title = remaining.map { "Turns Off in " + OffTimer.short(remainingMs: $0) }
                ?? "Turn Off In"
            row.cancelTimer.isEnabled = remaining != nil
            let link = store.link(for: phone.address)
            row.linkInfo.title = PhoneText.link(link, nowMs: nowMs)
            row.testLink.isEnabled = link.isUsable
            row.sync.isEnabled = courier.bluetoothIsOn
        }
        renderStatusItem(phones, now: now)
    }

    private func header(_ phone: Phone, _ state: PhoneState, timerMs: Int64?,
                        nowMs: Int64) -> NSAttributedString {
        var lines: [NSAttributedString] = []
        if let status = state.status {
            let fresh = !state.isStale
            let asOf = fresh ? nil : DateFormatter.localizedString(
                from: status.updatedAt, dateStyle: .none, timeStyle: .short)
            if let vitals = MenuStyle.vitals(status, fresh: fresh, asOf: asOf) {
                lines.append(vitals)
            }
            lines.append(MenuStyle.data(status, fresh: fresh, nowMs: nowMs))
        } else if state.isChecking {
            lines.append(MenuStyle.line([.text("Checking…")]))
        } else if state.note == nil {
            lines.append(MenuStyle.line([.text("Not checked yet")]))
        }
        if let timerMs {
            lines.append(MenuStyle.line([
                .symbol("timer"),
                .text(" Hotspot turns off in " + OffTimer.short(remainingMs: timerMs)),
            ]))
        }
        if let note = state.note {
            lines.append(MenuStyle.note(note, isError: state.noteIsError))
        }
        return MenuStyle.header(name: phone.name, badge: state.route.badge, lines: lines)
    }

    /// The header's symbols say nothing to VoiceOver, so it gets the same facts in words.
    private func spokenSummary(_ phone: Phone, _ state: PhoneState, nowMs: Int64) -> String {
        var parts = [phone.name]
        if let badge = state.route.badge { parts.append("reached over " + badge) }
        if let status = state.status {
            parts.append(PhoneText.summary(status, fresh: !state.isStale, nowMs: nowMs))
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
        menu.addItem(.separator())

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

    /// Lists every paired device, since some phones and tablets report an unusual device class.
    private func rebuildPinMenu() {
        pinMenu.removeAllItems()
        var choices = store.pinned
        for device in pairedDevices() {
            if let phone = phone(from: device),
               !choices.contains(where: { $0.address == phone.address }) {
                choices.append(phone)
            }
        }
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
    }
}
