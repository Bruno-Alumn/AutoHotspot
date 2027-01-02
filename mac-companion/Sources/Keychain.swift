// SPDX-License-Identifier: GPL-3.0-only
import Foundation
import Security

/// Keeps the keys shared with the phones in one item of the login keychain. Whoever holds a key
/// can wake, ring and query that phone, so it doesn't belong in a preferences file that every
/// app can read. One item means one question after a rebuild changes the app's signature.
struct KeychainSecretStore: SecretStore {
    private static let service = "io.github.brunoalumn.autohotspot.mac"
    private static let account = "wifi-keys"

    private var item: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: Self.service,
         kSecAttrAccount as String: Self.account]
    }

    func loadKeys() -> SecretLoadResult {
        var query = item
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var found: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &found)
        if status == errSecItemNotFound {
            return .loaded([:])
        }
        guard status == errSecSuccess,
              let data = found as? Data,
              let keys = try? JSONDecoder().decode([String: String].self, from: data) else {
            return .unavailable
        }
        return .loaded(keys)
    }

    @discardableResult
    func saveKeys(_ keys: [String: String]) -> Bool {
        if keys.isEmpty {
            let status = SecItemDelete(item as CFDictionary)
            return status == errSecSuccess || status == errSecItemNotFound
        }
        guard let data = try? JSONEncoder().encode(keys) else { return false }
        let update = SecItemUpdate(item as CFDictionary,
                                   [kSecValueData as String: data] as CFDictionary)
        guard update == errSecItemNotFound else { return update == errSecSuccess }
        var new = item
        new[kSecValueData as String] = data
        new[kSecAttrLabel as String] = "AutoHotspot phone keys"
        let addStatus = SecItemAdd(new as CFDictionary, nil)
        if addStatus == errSecDuplicateItem {
            return SecItemUpdate(item as CFDictionary,
                                 [kSecValueData as String: data] as CFDictionary) == errSecSuccess
        }
        return addStatus == errSecSuccess
    }
}
