// SPDX-License-Identifier: GPL-3.0-only
import Foundation

struct Phone: Equatable {
    /// The Bluetooth address as macOS writes it, "aa-bb-cc-dd-ee-ff".
    let address: String
    var name: String
}

/// Outcome of reading the secret store. Distinguishing "no item saved yet" from a transient
/// Keychain error (locked keychain or denied prompt) prevents overwriting other phones' keys.
enum SecretLoadResult: Equatable {
    case loaded([String: String])
    case unavailable
}

/// Where the keys shared with the phones are kept. The app uses the login keychain.
protocol SecretStore {
    /// Phone address to base64 key, or `.unavailable` when the keychain could not be read.
    func loadKeys() -> SecretLoadResult
    /// False when the keys couldn't be saved; they then last until the app quits.
    @discardableResult
    func saveKeys(_ keys: [String: String]) -> Bool
}

/// Remembers which paired phones appear in the menu, how to reach each one without Bluetooth,
/// and any turn-off timers. Phones running AutoHotspot are added when found, unless the user has
/// removed them.
final class PhoneStore {
    private enum PendingKeyChange {
        case set(String)
        case remove
    }

    private let defaults: UserDefaults
    private let secrets: SecretStore
    private let clock: TimerClock
    /// Read once on success, so the keychain is asked at most once per launch.
    private var cachedKeys: [String: String]?
    private var keysUnavailable = false
    /// In-memory additions and deletions held while the keychain is unreadable, applied on merge.
    private var pendingKeyChanges: [String: PendingKeyChange] = [:]

    /// The keys as last read, so that a keychain that refuses a write doesn't cost the links that
    /// already work. Only used while `cachedKeys` is nil.
    private var lastReadKeys: [String: String] = [:]

    private static let pinnedKey = "pinnedPhones"
    private static let hiddenKey = "hiddenPhones"
    private static let linksKey = "wifiLinks"
    private static let timersKey = "offTimers"
    private static let timerEndsKey = "offTimerEnds"
    private static let timerRequestIdsKey = "offTimerRequestIds"

    init(defaults: UserDefaults = .standard, secrets: SecretStore, clock: TimerClock = .system) {
        self.defaults = defaults
        self.clock = clock
        self.secrets = secrets
    }

    // MARK: Phones in the menu

    var pinned: [Phone] {
        let saved = defaults.dictionary(forKey: Self.pinnedKey) as? [String: String] ?? [:]
        return saved.map { Phone(address: $0.key, name: $0.value) }
            .sorted {
                let order = $0.name.localizedCaseInsensitiveCompare($1.name)
                return order == .orderedSame ? $0.address < $1.address : order == .orderedAscending
            }
    }

    func isPinned(_ address: String) -> Bool { pinned.contains { $0.address == address } }

    func isHidden(_ address: String) -> Bool { hidden.contains(address) }

    func pin(_ phone: Phone) {
        var saved = defaults.dictionary(forKey: Self.pinnedKey) as? [String: String] ?? [:]
        saved[phone.address] = phone.name
        defaults.set(saved, forKey: Self.pinnedKey)
        defaults.set(hidden.filter { $0 != phone.address }, forKey: Self.hiddenKey)
    }

    /// Also forgets the phone's key, addresses and timer.
    func unpin(_ address: String) {
        var saved = defaults.dictionary(forKey: Self.pinnedKey) as? [String: String] ?? [:]
        saved[address] = nil
        defaults.set(saved, forKey: Self.pinnedKey)
        if !isHidden(address) { defaults.set(hidden + [address], forKey: Self.hiddenKey) }
        removeLink(address)
        setOffTimer(nil, for: address)
    }

    private var hidden: [String] { defaults.stringArray(forKey: Self.hiddenKey) ?? [] }

    // MARK: Wi-Fi and Tailscale links

    /// True when the secret store could not be read on launch (e.g. locked login keychain) and
    /// has not been loaded yet.
    var areKeysUnavailable: Bool { cachedKeys == nil && keysUnavailable }

    /// Ensures the secret store has been queried at least once, retrying if previously unavailable.
    @discardableResult
    func ensureKeysLoaded() -> Bool {
        if cachedKeys != nil { return true }
        if keysUnavailable { return reloadKeysIfUnavailable() }
        _ = currentKeys()
        return cachedKeys != nil
    }

    /// Retries loading from the secret store if an earlier launch read found it unavailable
    /// (for example while the login keychain was still locked). Merges any pending in-memory
    /// changes on success. Returns true if keys were newly loaded.
    @discardableResult
    func reloadKeysIfUnavailable() -> Bool {
        guard cachedKeys == nil, keysUnavailable else { return false }
        switch secrets.loadKeys() {
        case .loaded(let original):
            var merged = original
            for (k, change) in pendingKeyChanges {
                switch change {
                case .set(let value): merged[k] = value
                case .remove: merged[k] = nil
                }
            }
            if merged != original, !secrets.saveKeys(merged) {
                // Keep pendingKeyChanges intact and stay unavailable so the next reload retries.
                lastReadKeys = original
                return false
            }
            pendingKeyChanges.removeAll()
            keysUnavailable = false
            cachedKeys = merged
            return true
        case .unavailable:
            return false
        }
    }

    private func currentKeys() -> [String: String] {
        if let cachedKeys { return cachedKeys }
        if keysUnavailable { return ephemeralSnapshot() }
        switch secrets.loadKeys() {
        case .loaded(let found):
            cachedKeys = found
            return found
        case .unavailable:
            keysUnavailable = true
            return ephemeralSnapshot()
        }
    }

    private func ephemeralSnapshot() -> [String: String] {
        var out = lastReadKeys
        for (address, change) in pendingKeyChanges {
            switch change {
            case .set(let key): out[address] = key
            case .remove: out[address] = nil
            }
        }
        return out
    }

    private func setKey(_ key: String?, for address: String) {
        if cachedKeys == nil {
            switch secrets.loadKeys() {
            case .loaded(let original):
                var merged = original
                for (k, change) in pendingKeyChanges {
                    switch change {
                    case .set(let value): merged[k] = value
                    case .remove: merged[k] = nil
                    }
                }
                merged[address] = key
                if merged != original, !secrets.saveKeys(merged) {
                    lastReadKeys = original
                    keysUnavailable = true
                    pendingKeyChanges[address] = key.map { .set($0) } ?? .remove
                    return
                }
                pendingKeyChanges.removeAll()
                keysUnavailable = false
                cachedKeys = merged
                return
            case .unavailable:
                keysUnavailable = true
                pendingKeyChanges[address] = key.map { .set($0) } ?? .remove
                return
            }
        }
        var updated = cachedKeys ?? [:]
        guard updated[address] != key else { return }
        updated[address] = key
        if secrets.saveKeys(updated) {
            cachedKeys = updated
        } else {
            // Keychain locked or write denied mid-session: hold pending change until next reload.
            lastReadKeys = cachedKeys ?? [:]
            cachedKeys = nil
            keysUnavailable = true
            pendingKeyChanges[address] = key.map { .set($0) } ?? .remove
        }
    }

    func link(for address: String) -> WifiLink {
        var link = WifiLink()
        link.key = currentKeys()[address] ?? ""
        guard let saved = savedLinks[address] else { return link }
        link.name = saved["name"] as? String ?? ""
        link.selfMac = saved["selfMac"] as? String ?? ""
        link.tailscaleIp = saved["tailscaleIp"] as? String ?? ""
        link.lanIp = saved["lanIp"] as? String ?? ""
        link.customHost = saved["customHost"] as? String ?? ""
        let rawPort = saved["port"] as? Int ?? WifiLink.defaultPort
        link.port = (1...65535).contains(rawPort) ? rawPort : WifiLink.defaultPort
        link.syncedAtMs = (saved["syncedAt"] as? NSNumber)?.int64Value ?? 0
        return link
    }

    /// Changes one phone's link, creating it if needed, and returns the saved result.
    @discardableResult
    func updateLink(_ address: String, _ change: (inout WifiLink) -> Void) -> WifiLink {
        let before = link(for: address)
        var link = before
        change(&link)
        guard link != before else { return link }
        var links = savedLinks
        links[address] = ["name": link.name, "selfMac": link.selfMac,
                          "tailscaleIp": link.tailscaleIp, "lanIp": link.lanIp,
                          "customHost": link.customHost, "port": link.port,
                          "syncedAt": NSNumber(value: link.syncedAtMs)]
        defaults.set(links, forKey: Self.linksKey)
        if link.key != before.key {
            setKey(link.key.isEmpty ? nil : link.key, for: address)
        }
        return link
    }

    func removeLink(_ address: String) {
        var links = savedLinks
        if links.removeValue(forKey: address) != nil { defaults.set(links, forKey: Self.linksKey) }
        if cachedKeys == nil || cachedKeys?[address] != nil {
            setKey(nil, for: address)
        }
    }

    /// Pinned phones the Mac shares a confirmed key with.
    var syncedPhones: [Phone] { pinned.filter { link(for: $0.address).isSynced } }

    private var savedLinks: [String: [String: Any]] {
        defaults.dictionary(forKey: Self.linksKey) as? [String: [String: Any]] ?? [:]
    }

    // MARK: Turn-off timers

    /// When each phone's hotspot is due to be turned off, in milliseconds since 1970. After a
    /// restart of the Mac this is all there is to go by.
    var offTimers: [String: Int64] {
        let saved = defaults.dictionary(forKey: Self.timersKey) as? [String: NSNumber] ?? [:]
        return saved.mapValues(\.int64Value)
    }

    func setOffTimer(_ fireAtMs: Int64?, for address: String) {
        var saved = defaults.dictionary(forKey: Self.timersKey) as? [String: NSNumber] ?? [:]
        saved[address] = fireAtMs.map { NSNumber(value: $0) }
        defaults.set(saved, forKey: Self.timersKey)
        var ends = timerEnds
        if ends.removeValue(forKey: address) != nil { defaults.set(ends, forKey: Self.timerEndsKey) }
        if fireAtMs == nil {
            var ids = timerRequestIds
            if ids.removeValue(forKey: address) != nil {
                defaults.set(ids, forKey: Self.timerRequestIdsKey)
            }
        }
    }

    func startOffTimer(afterMs delayMs: Int64, for address: String, requestId: String? = nil) {
        let fireAtMs = clock.wallMs() + delayMs
        setOffTimer(fireAtMs, for: address)
        let reqId = (requestId?.isEmpty == false ? requestId : nil) ?? WifiCrypto.newId()
        var ids = timerRequestIds
        ids[address] = reqId
        defaults.set(ids, forKey: Self.timerRequestIdsKey)
        let boot = clock.bootId()
        guard !boot.isEmpty else { return }
        var ends = timerEnds
        ends[address] = ["boot": boot, "end": NSNumber(value: clock.elapsedMs() + delayMs),
                         "fireAt": NSNumber(value: fireAtMs)]
        defaults.set(ends, forKey: Self.timerEndsKey)
    }

    /// Stable request id for this phone's active off timer, reused if sleep interrupts its send.
    func offTimerRequestId(_ address: String) -> String? {
        guard offTimers[address] != nil,
              let id = timerRequestIds[address], !id.isEmpty else { return nil }
        return id
    }

    /// Time until the phone's hotspot is turned off, negative once that has passed. Until the Mac
    /// restarts this doesn't go by the clock: setting that forward would drop the timer as one
    /// that was missed, and setting it back would keep the hotspot on for longer.
    func offTimerLeftMs(_ address: String) -> Int64? {
        guard let fireAtMs = offTimers[address] else { return nil }
        // An older version only writes `offTimers`, so an end that doesn't match is a former one.
        if let end = timerEnds[address], (end["fireAt"] as? NSNumber)?.int64Value == fireAtMs,
           let boot = end["boot"] as? String, boot == clock.bootId(),
           let endMs = (end["end"] as? NSNumber)?.int64Value {
            return endMs - clock.elapsedMs()
        }
        return fireAtMs - clock.wallMs()
    }

    /// Delay until the turn-off: 0 when slightly overdue, nil when too late or without a timer.
    func offTimerDelayMs(_ address: String, graceMs: Int64 = 0) -> Int64? {
        offTimerLeftMs(address).flatMap {
            OffTimer.restoreDelayMs(fireAtMs: $0, nowMs: 0, graceMs: graceMs)
        }
    }

    /// Whether a timer that has run out should turn the hotspot off now; one that is too late is
    /// dropped. Otherwise it stays saved until `settleOffTimer`, so that a turn-off cut short by
    /// sleep or by quitting the app is picked up again.
    func offTimerIsDue(_ address: String, graceMs: Int64 = 0) -> Bool {
        if offTimerDelayMs(address, graceMs: graceMs) != nil { return true }
        setOffTimer(nil, for: address)
        return false
    }

    /// Drops a timer that has run out, and leaves alone one that is still running.
    func settleOffTimer(_ address: String) {
        if let leftMs = offTimerLeftMs(address), leftMs <= 0 { setOffTimer(nil, for: address) }
    }

    /// `offTimerDelayMs` for a timer picked up after a relaunch or a sleep. Saves its end anew,
    /// since the clock may have been changed, or the Mac restarted, in the meantime.
    func resumeOffTimer(_ address: String) -> Int64? {
        guard let leftMs = offTimerLeftMs(address),
              let delayMs = offTimerDelayMs(address) else { return nil }
        let reqId = offTimerRequestId(address) ?? WifiCrypto.newId()
        startOffTimer(afterMs: leftMs, for: address, requestId: reqId)
        return delayMs
    }

    /// The end of each timer by `TimerClock.elapsedMs`, and the run of the Mac in which it holds.
    private var timerEnds: [String: [String: Any]] {
        defaults.dictionary(forKey: Self.timerEndsKey) as? [String: [String: Any]] ?? [:]
    }

    private var timerRequestIds: [String: String] {
        defaults.dictionary(forKey: Self.timerRequestIdsKey) as? [String: String] ?? [:]
    }
}
