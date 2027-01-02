// SPDX-License-Identifier: GPL-3.0-only
import AppKit

/// Fonts, colours and symbols for the menu, in one place so every phone reads the same. Only
/// system fonts and semantic colours are used, so light and dark mode need no special cases.
enum MenuStyle {
    enum Piece {
        case text(String)
        /// An SF Symbol, drawn in the colour of the text around it. Skipped where it is missing.
        case symbol(String, value: Double? = nil)
    }

    static let nameFont = NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .semibold)
    /// Digits of equal width, so numbers don't shift as they change with the menu open.
    static let detailFont = NSFont.monospacedDigitSystemFont(
        ofSize: NSFont.smallSystemFontSize, weight: .regular)
    private static let badgeFont = NSFont.systemFont(ofSize: 10, weight: .semibold)
    private static let statusFont = NSFont.monospacedDigitSystemFont(ofSize: 12, weight: .medium)

    // MARK: A phone's header

    /// The name, an optional badge after it, and the detail lines underneath.
    static func header(name: String, badge: String?,
                       lines: [NSAttributedString]) -> NSAttributedString {
        let title = NSMutableParagraphStyle()
        title.paragraphSpacing = lines.isEmpty ? 0 : 3
        title.lineBreakMode = .byTruncatingTail
        let detail = NSMutableParagraphStyle()
        detail.paragraphSpacing = 2
        detail.lineBreakMode = .byTruncatingTail

        let text = NSMutableAttributedString(string: name, attributes: [
            .font: nameFont, .foregroundColor: NSColor.labelColor,
        ])
        if let badge {
            text.append(NSAttributedString(string: "  ", attributes: [.font: nameFont]))
            text.append(self.badge(badge))
        }
        text.addAttribute(.paragraphStyle, value: title,
                          range: NSRange(location: 0, length: text.length))
        for line in lines {
            let start = text.length
            text.append(NSAttributedString(string: "\n"))
            text.append(line)
            text.addAttribute(.paragraphStyle, value: detail,
                              range: NSRange(location: start, length: text.length - start))
        }
        return text
    }

    static func line(_ pieces: [Piece],
                     color: NSColor = .secondaryLabelColor) -> NSAttributedString {
        let text = NSMutableAttributedString()
        for piece in pieces {
            switch piece {
            case .text(let string):
                text.append(NSAttributedString(string: string))
            case .symbol(let name, let value):
                guard let image = symbol(name, value: value, color: color) else { continue }
                let attachment = NSTextAttachment()
                attachment.image = image
                attachment.bounds = NSRect(x: 0,
                                           y: round((detailFont.capHeight - image.size.height) / 2),
                                           width: image.size.width, height: image.size.height)
                text.append(NSAttributedString(attachment: attachment))
            }
        }
        text.addAttributes([.font: detailFont, .foregroundColor: color],
                           range: NSRange(location: 0, length: text.length))
        return text
    }

    /// Mobile signal and battery, for example "▂▄▆ 5G · 81% ⚡". Empty when neither is known.
    static func vitals(_ status: HostStatus, fresh: Bool, asOf: String?) -> NSAttributedString? {
        var groups: [NSAttributedString] = []
        // The signal is only worth showing while it is current.
        if fresh, !PhoneText.signal(status).isEmpty {
            if status.signalBars >= 0, hasVariableSymbols {
                let level = Double(status.signalBars) / Double(HostStatus.maxBars)
                groups.append(line([.symbol("cellularbars", value: level),
                                    .text(status.netType.isEmpty ? "" : " " + status.netType)]))
            } else {
                groups.append(line([.text(PhoneText.signal(status))]))
            }
        }
        if status.batteryPct >= 0 {
            let low = status.batteryPct < SmartPick.lowBatteryPct && !status.charging
            var pieces: [Piece] = [.symbol(batterySymbol(status.batteryPct)),
                                   .text(" \(status.batteryPct)%")]
            if status.charging { pieces += [.text(" "), .symbol("bolt.fill")] }
            groups.append(line(pieces, color: low ? .systemOrange : .secondaryLabelColor))
        }
        if let asOf {
            groups.append(line([.text((groups.isEmpty ? "As of " : "as of ") + asOf)]))
        }
        guard !groups.isEmpty else { return nil }
        let text = NSMutableAttributedString()
        for (index, group) in groups.enumerated() {
            if index > 0 { text.append(line([.text(" · ")])) }
            text.append(group)
        }
        return text
    }

    static func data(_ status: HostStatus, fresh: Bool, nowMs: Int64) -> NSAttributedString {
        let color: NSColor
        switch PhoneText.dataTone(status, fresh: fresh, nowMs: nowMs) {
        case .normal: color = .secondaryLabelColor
        case .low: color = .systemOrange
        case .critical: color = .systemRed
        }
        return line([.text(PhoneText.data(status, fresh: fresh, nowMs: nowMs))], color: color)
    }

    static func note(_ text: String, isError: Bool) -> NSAttributedString {
        let wrapped = wrap(text, limit: 46)
        guard isError else { return line([.text(wrapped)]) }
        let warning = NSMutableAttributedString(attributedString: line(
            [.symbol("exclamationmark.triangle.fill"), .text(" ")], color: .systemOrange))
        warning.append(line([.text(wrapped)]))
        return warning
    }

    /// Breaks long notes across lines so NSMenu items don't widen the whole menu across the screen.
    static func wrap(_ text: String, limit: Int = 46) -> String {
        guard limit > 0, text.count > limit else { return text }
        var lines: [String] = []
        for paragraph in text.components(separatedBy: "\n") {
            var current = ""
            for word in paragraph.split(separator: " ", omittingEmptySubsequences: true) {
                let piece = String(word)
                if current.isEmpty {
                    current = piece
                } else if current.count + 1 + piece.count <= limit {
                    current += " " + piece
                } else {
                    lines.append(current)
                    current = piece
                }
            }
            if !current.isEmpty || paragraph.isEmpty { lines.append(current) }
        }
        return lines.joined(separator: "\n")
    }

    // MARK: Badge

    /// A small rounded label such as "Wi-Fi", drawn with whatever colours are current when it is
    /// shown, so it follows the menu between light and dark.
    private static func badge(_ label: String) -> NSAttributedString {
        let textSize = (label as NSString).size(withAttributes: [.font: badgeFont])
        let size = NSSize(width: ceil(textSize.width) + 10, height: 15)
        let image = NSImage(size: size, flipped: false) { rect in
            let highContrast = NSWorkspace.shared.accessibilityDisplayShouldIncreaseContrast
            NSColor.labelColor.withAlphaComponent(highContrast ? 0.14 : 0.09).setFill()
            let path = NSBezierPath(roundedRect: rect.insetBy(dx: 0.5, dy: 0.5),
                                    xRadius: 4, yRadius: 4)
            path.fill()
            if highContrast {
                NSColor.tertiaryLabelColor.setStroke()
                path.lineWidth = 1
                path.stroke()
            }
            let origin = NSPoint(x: (rect.width - textSize.width) / 2,
                                 y: (rect.height - textSize.height) / 2 + 0.5)
            (label as NSString).draw(at: origin, withAttributes: [
                .font: badgeFont,
                .foregroundColor: highContrast ? NSColor.labelColor : NSColor.secondaryLabelColor,
            ])
            return true
        }
        image.cacheMode = .never
        image.accessibilityDescription = label
        let attachment = NSTextAttachment()
        attachment.image = image
        // Sits on the name's baseline, centred on its capital letters.
        attachment.bounds = NSRect(x: 0, y: (nameFont.capHeight - size.height) / 2,
                                   width: size.width, height: size.height)
        return NSAttributedString(attachment: attachment)
    }

    // MARK: Symbols

    /// For the menu bar: a template image, so the system tints it for any wallpaper.
    static func statusBarImage(_ name: String, description: String) -> NSImage? {
        let image = NSImage(systemSymbolName: name, accessibilityDescription: description)?
            .withSymbolConfiguration(NSImage.SymbolConfiguration(pointSize: 15, weight: .medium))
        image?.isTemplate = true
        return image
    }

    /// Text next to the menu-bar icon, such as a countdown.
    static func statusBarTitle(_ text: String) -> NSAttributedString {
        NSAttributedString(string: text, attributes: [.font: statusFont])
    }

    static func menuImage(_ name: String) -> NSImage? {
        NSImage(systemSymbolName: name, accessibilityDescription: nil)
    }

    private static var hasVariableSymbols: Bool {
        if #available(macOS 13.0, *) { return true }
        return false
    }

    private static func symbol(_ name: String, value: Double?, color: NSColor) -> NSImage? {
        let image: NSImage?
        if let value, #available(macOS 13.0, *) {
            image = NSImage(systemSymbolName: name, variableValue: value,
                            accessibilityDescription: nil)
        } else {
            image = NSImage(systemSymbolName: name, accessibilityDescription: nil)
        }
        let config = NSImage.SymbolConfiguration(pointSize: detailFont.pointSize, weight: .regular)
            .applying(NSImage.SymbolConfiguration(paletteColors: [color]))
        return image?.withSymbolConfiguration(config)
    }

    private static func batterySymbol(_ percent: Int) -> String {
        if #available(macOS 14.0, *) {
            switch percent {
            case ..<13: return "battery.0percent"
            case ..<38: return "battery.25percent"
            case ..<63: return "battery.50percent"
            case ..<88: return "battery.75percent"
            default: return "battery.100percent"
            }
        }
        switch percent {
        case ..<13: return "battery.0"
        case ..<38: return "battery.25"
        case ..<63: return "battery.50"
        case ..<88: return "battery.75"
        default: return "battery.100"
        }
    }
}
