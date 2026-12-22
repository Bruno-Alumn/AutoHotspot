// SPDX-License-Identifier: GPL-3.0-only
import Foundation
import ServiceManagement

/// Opens the app when the user logs in. macOS keeps the setting itself and lists the app under
/// System Settings > General > Login Items, where it can be turned off as well, so the state is
/// always read from the system and never kept here.
enum LoginItem {
    /// Before macOS 13 there is no way to do this without a helper app inside the bundle.
    static var isSupported: Bool {
        if #available(macOS 13.0, *) { return true }
        return false
    }

    static var isEnabled: Bool {
        if #available(macOS 13.0, *) { return SMAppService.mainApp.status == .enabled }
        return false
    }

    /// The user has to allow it in System Settings before it takes effect.
    static var needsApproval: Bool {
        if #available(macOS 13.0, *) { return SMAppService.mainApp.status == .requiresApproval }
        return false
    }

    static func setEnabled(_ enabled: Bool) throws {
        guard #available(macOS 13.0, *) else { return }
        if enabled {
            try SMAppService.mainApp.register()
        } else {
            try SMAppService.mainApp.unregister()
        }
    }

    static func openSettings() {
        if #available(macOS 13.0, *) { SMAppService.openSystemSettingsLoginItems() }
    }
}
