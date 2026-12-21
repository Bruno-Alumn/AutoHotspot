// SPDX-License-Identifier: GPL-3.0-only
import Foundation

struct Phone: Equatable {
    let address: String
    var name: String
}

/// Remembers which paired phones appear in the menu. Phones running AutoHotspot are added when
/// found, unless the user has removed them.
final class PhoneStore {
    private let defaults: UserDefaults
    private static let pinnedKey = "pinnedPhones"
    private static let hiddenKey = "hiddenPhones"

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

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

    func unpin(_ address: String) {
        var saved = defaults.dictionary(forKey: Self.pinnedKey) as? [String: String] ?? [:]
        saved[address] = nil
        defaults.set(saved, forKey: Self.pinnedKey)
        if !isHidden(address) { defaults.set(hidden + [address], forKey: Self.hiddenKey) }
    }

    private var hidden: [String] { defaults.stringArray(forKey: Self.hiddenKey) ?? [] }
}
