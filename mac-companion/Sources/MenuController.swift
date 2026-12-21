// SPDX-License-Identifier: GPL-3.0-only
import AppKit
import CoreBluetooth
import IOBluetooth

/// Owns the menu-bar icon and its menu.
final class MenuController: NSObject, NSMenuDelegate, CBCentralManagerDelegate {
    private struct PhoneState {
        var status: HostStatus?
        var note: String?
        var lastCheck: Date?
        var isStale = false
    }

    private struct PhoneItems {
        let header: NSMenuItem
        let wake: NSMenuItem
        let off: NSMenuItem
    }

    private static let recheckAfter: TimeInterval = 60
    private static let flashTime: TimeInterval = 4

    let menu = NSMenu()
    private let pinMenu = NSMenu()
    private let store: PhoneStore
    private let link = BluetoothLink()
    private var statusItem: NSStatusItem?
    /// Used only for the permission prompt and on/off state; IOBluetooth does the talking.
    private var central: CBCentralManager?
    private var bluetoothState: CBManagerState = .unknown
    private var states: [String: PhoneState] = [:]
    private var items: [String: PhoneItems] = [:]
    private var shownPhones: [Phone]?
    private let messageItem = NSMenuItem(title: "", action: nil, keyEquivalent: "")
    private let refreshItem = NSMenuItem(title: "Refresh All", action: #selector(refreshAll),
                                         keyEquivalent: "r")
    private var flashCount = 0

    init(store: PhoneStore = PhoneStore()) {
        self.store = store
        super.init()
        menu.delegate = self
        menu.autoenablesItems = false
        pinMenu.delegate = self
        pinMenu.autoenablesItems = false
        messageItem.isEnabled = false
        refreshItem.target = self
        render()
    }

    func start() {
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        item.menu = menu
        statusItem = item
        setIcon("personalhotspot", "AutoHotspot")
        central = CBCentralManager(delegate: self, queue: .main,
                                   options: [CBCentralManagerOptionShowPowerAlertKey: false])
    }

    // MARK: Bluetooth state

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        bluetoothState = central.state
        statusItem?.button?.appearsDisabled = bluetoothState != .poweredOn
        if bluetoothState == .poweredOn {
            refreshAll()
        } else {
            link.cancelAll()
            flashCount += 1
            setIcon("personalhotspot", "AutoHotspot")
            for address in states.keys {
                states[address]?.note = nil
                states[address]?.isStale = true
            }
            render()
        }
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

    // MARK: Actions

    /// Checks pinned phones and looks for AutoHotspot on other paired phones.
    @objc private func refreshAll() {
        guard bluetoothState == .poweredOn else { return }
        let pinned = store.pinned
        pinned.forEach(checkStatus)
        for device in pairedDevices()
        where device.deviceClassMajor == BluetoothDeviceClassMajor(kBluetoothDeviceClassMajorPhone) {
            guard let phone = phone(from: device), !store.isHidden(phone.address),
                  !pinned.contains(where: { $0.address == phone.address }) else { continue }
            checkStatus(phone)
        }
        render()
    }

    private func checkStatus(_ phone: Phone) {
        let started = link.send(.status, to: phone.address) { [weak self] result in
            self?.statusFinished(phone, result)
        }
        guard started else { return }
        states[phone.address, default: PhoneState()].note = "Checking…"
        states[phone.address]?.lastCheck = Date()
    }

    private func statusFinished(_ phone: Phone, _ result: LinkResult) {
        var state = states[phone.address] ?? PhoneState()
        switch result {
        case .success(let reply):
            if let status = HostStatus(response: reply) {
                state.status = status
                state.isStale = false
                state.note = nil
                if !store.isHidden(phone.address), !store.isPinned(phone.address) { store.pin(phone) }
            } else {
                state.isStale = true
                state.note = LinkError.badReply.message
            }
        case .failure(let error):
            state.isStale = true
            state.note = error.message
        }
        states[phone.address] = state
        render()
    }

    @objc private func wake(_ sender: NSMenuItem) { sendCommand(.on, from: sender) }
    @objc private func turnOff(_ sender: NSMenuItem) { sendCommand(.off, from: sender) }

    private func sendCommand(_ command: HotspotCommand, from item: NSMenuItem) {
        guard let address = item.representedObject as? String else { return }
        let started = link.send(command, to: address) { [weak self] result in
            guard let self else { return }
            switch result {
            case .success:
                // OK only means the phone got the request, not that the hotspot has switched.
                self.states[address, default: PhoneState()].note = command == .on
                    ? "Wake sent. Join its Wi-Fi once it appears."
                    : "Turn-off sent."
                self.flash("checkmark.circle.fill", "Sent")
            case .failure(let error):
                self.states[address, default: PhoneState()].note = error.message
                self.flash("exclamationmark.triangle.fill", error.message)
            }
            self.render()
        }
        guard started else { return }
        states[address, default: PhoneState()].note = command == .on ? "Sending wake…" : "Sending turn-off…"
        flashCount += 1
        setIcon("antenna.radiowaves.left.and.right", "Contacting phone")
        render()
    }

    @objc private func togglePin(_ sender: NSMenuItem) {
        guard let address = sender.representedObject as? String else { return }
        if store.isPinned(address) {
            store.unpin(address)
        } else {
            let phone = Phone(address: address, name: sender.title)
            store.pin(phone)
            if bluetoothState == .poweredOn { checkStatus(phone) }
        }
        render()
    }

    // MARK: Icon

    private func setIcon(_ symbol: String, _ description: String) {
        let image = NSImage(systemSymbolName: symbol, accessibilityDescription: description)
        image?.isTemplate = true
        statusItem?.button?.image = image
        statusItem?.button?.toolTip = description
    }

    /// The menu has closed by the time a command finishes, so the icon shows the outcome.
    private func flash(_ symbol: String, _ description: String) {
        flashCount += 1
        let current = flashCount
        setIcon(symbol, description)
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.flashTime) { [weak self] in
            guard let self, self.flashCount == current else { return }
            self.setIcon("personalhotspot", "AutoHotspot")
        }
    }

    // MARK: Menu

    func menuNeedsUpdate(_ menu: NSMenu) {
        if menu === pinMenu {
            rebuildPinMenu()
            return
        }
        if bluetoothState == .poweredOn {
            for phone in store.pinned {
                let last = states[phone.address]?.lastCheck ?? .distantPast
                if Date().timeIntervalSince(last) > Self.recheckAfter { checkStatus(phone) }
            }
        }
        render()
    }

    /// Rebuilds only when the phone list changes, so results can arrive while the menu is open.
    private func render() {
        let phones = store.pinned
        if phones != shownPhones { rebuild(phones) }

        let problem = bluetoothProblem
        let message = problem ?? (phones.isEmpty
            ? "No phones yet. Turn on Allow remote wake, then refresh." : nil)
        messageItem.title = message ?? ""
        messageItem.isHidden = message == nil
        refreshItem.isEnabled = problem == nil

        for phone in phones {
            guard let row = items[phone.address] else { continue }
            row.header.attributedTitle = headerText(phone, states[phone.address] ?? PhoneState())
            row.wake.isEnabled = problem == nil
            row.off.isEnabled = problem == nil
        }
    }

    private func headerText(_ phone: Phone, _ state: PhoneState) -> NSAttributedString {
        let text = NSMutableAttributedString(string: phone.name, attributes: [
            .font: NSFont.boldSystemFont(ofSize: NSFont.systemFontSize),
            .foregroundColor: NSColor.labelColor,
        ])
        var lines: [String] = []
        if let status = state.status {
            var line = status.summary
            if state.isStale {
                let time = DateFormatter.localizedString(from: status.updatedAt,
                                                         dateStyle: .none, timeStyle: .short)
                line += " (as of \(time))"
            }
            lines.append(line)
        }
        if let note = state.note { lines.append(note) }
        if lines.isEmpty { lines.append("Not checked yet") }
        text.append(NSAttributedString(string: "\n" + lines.joined(separator: "\n"), attributes: [
            .font: NSFont.systemFont(ofSize: NSFont.smallSystemFontSize),
            .foregroundColor: NSColor.secondaryLabelColor,
        ]))
        return text
    }

    private func rebuild(_ phones: [Phone]) {
        shownPhones = phones
        items.removeAll()
        menu.removeAllItems()
        menu.addItem(messageItem)

        for phone in phones {
            let header = NSMenuItem(title: phone.name, action: nil, keyEquivalent: "")
            header.isEnabled = false
            let row = PhoneItems(
                header: header,
                wake: actionItem("Wake Hotspot", "personalhotspot", #selector(wake), phone),
                off: actionItem("Turn Off Hotspot", "power", #selector(turnOff), phone))
            items[phone.address] = row
            [row.header, row.wake, row.off, .separator()].forEach(menu.addItem)
        }
        if phones.isEmpty { menu.addItem(.separator()) }

        menu.addItem(refreshItem)
        let choose = NSMenuItem(title: "Choose Paired Phones", action: nil, keyEquivalent: "")
        choose.submenu = pinMenu
        menu.addItem(choose)
        menu.addItem(.separator())
        let quit = NSMenuItem(title: "Quit AutoHotspot",
                              action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        quit.target = NSApp
        menu.addItem(quit)
    }

    private func actionItem(_ title: String, _ symbol: String, _ action: Selector,
                            _ phone: Phone) -> NSMenuItem {
        let item = NSMenuItem(title: title, action: action, keyEquivalent: "")
        item.target = self
        item.representedObject = phone.address
        item.image = NSImage(systemSymbolName: symbol, accessibilityDescription: nil)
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
