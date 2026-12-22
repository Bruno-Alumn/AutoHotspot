// SPDX-License-Identifier: GPL-3.0-only
//
// Draws the AutoHotspot icon at every size macOS asks for: make-icon <folder.iconset>
// The mark is the one of the Android app (ic_launcher_fg.xml): a dot with two rings of signal
// around it, open at the bottom, in white on the app's cobalt.
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

let colorSpace = CGColorSpace(name: CGColorSpace.sRGB)!

func color(_ hex: UInt32, alpha: CGFloat = 1) -> CGColor {
    CGColor(
        colorSpace: colorSpace,
        components: [
            CGFloat((hex >> 16) & 0xFF) / 255,
            CGFloat((hex >> 8) & 0xFF) / 255,
            CGFloat(hex & 0xFF) / 255,
            alpha,
        ]
    )!
}

/// The mark in the 24-point viewport of the Android vector, y pointing down: a dot at (12, 13)
/// and rings around it, each with a sixth left out at the bottom. The original has rings at 5
/// and 9, each 2 wide, around a dot of radius 2.
let markCenter = CGPoint(x: 12, y: 13)

func mark(rings radii: [CGFloat], weight: CGFloat, dot: CGFloat) -> CGPath {
    let rings = CGMutablePath()
    for radius in radii {
        // From bottom left over the top to bottom right.
        let (start, end) = (2 * CGFloat.pi / 3, CGFloat.pi / 3)
        rings.move(to: CGPoint(x: markCenter.x + radius * cos(start),
                               y: markCenter.y + radius * sin(start)))
        rings.addArc(center: markCenter, radius: radius, startAngle: start, endAngle: end,
                     clockwise: false)
    }
    let path = CGMutablePath()
    path.addPath(rings.copy(strokingWithWidth: weight, lineCap: .butt, lineJoin: .miter,
                            miterLimit: 10))
    path.addEllipse(in: CGRect(x: markCenter.x - dot, y: markCenter.y - dot,
                               width: 2 * dot, height: 2 * dot))
    return path
}

func drawIcon(pixels: Int) -> CGImage {
    let context = CGContext(
        data: nil,
        width: pixels,
        height: pixels,
        bitsPerComponent: 8,
        bytesPerRow: 0,
        space: colorSpace,
        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
    )!
    // Everything below is laid out on a 1024-point canvas with y pointing down. Shadows are the
    // exception: Core Graphics wants them in pixels, y pointing up.
    let scale = CGFloat(pixels) / 1024
    context.translateBy(x: 0, y: CGFloat(pixels))
    context.scaleBy(x: scale, y: -scale)
    // The sizes of a list or a title bar have too few pixels to spend any on blur, so there the
    // edges are put on whole pixels.
    let small = pixels <= 64
    func snapped(_ value: CGFloat) -> CGFloat { small ? (value * scale).rounded() / scale : value }

    // The rounded square of macOS icons: 824 points wide, leaving room for its shadow.
    let inset = small ? max(1, (100 * scale).rounded(.down)) / scale : 100
    let side = 1024 - 2 * inset
    let corner = side * 0.225
    let tile = CGPath(
        roundedRect: CGRect(x: inset, y: inset, width: side, height: side),
        cornerWidth: corner, cornerHeight: corner, transform: nil
    )
    context.saveGState()
    context.setShadow(offset: CGSize(width: 0, height: -10 * scale), blur: 22 * scale,
                      color: color(0x06225F, alpha: 0.38))
    context.addPath(tile)
    context.setFillColor(color(0x155FE6))
    context.fillPath()
    context.restoreGState()

    // The launcher's diagonal, from a lighter blue through the app's cobalt to a deep one.
    context.saveGState()
    context.addPath(tile)
    context.clip()
    let cobalt = CGGradient(
        colorsSpace: colorSpace,
        colors: [color(0x2F80FF), color(0x155FE6), color(0x0A3FB4)] as CFArray,
        locations: [0, 0.5, 1]
    )!
    context.drawLinearGradient(cobalt, start: CGPoint(x: 190, y: 100), end: CGPoint(x: 834, y: 924),
                               options: [.drawsBeforeStartLocation, .drawsAfterEndLocation])
    // A little light from above, as on the system's own icons.
    let sheen = CGGradient(
        colorsSpace: colorSpace,
        colors: [color(0xFFFFFF, alpha: 0.16), color(0xFFFFFF, alpha: 0)] as CFArray,
        locations: [0, 1]
    )!
    context.drawLinearGradient(sheen, start: CGPoint(x: 0, y: 100), end: CGPoint(x: 0, y: 560),
                               options: [])
    context.restoreGState()

    // A hairline inside the edge keeps the tile's outline sharp on a dark Dock.
    if !small {
        context.saveGState()
        context.addPath(CGPath(
            roundedRect: CGRect(x: inset + 2, y: inset + 2, width: side - 4, height: side - 4),
            cornerWidth: corner - 2, cornerHeight: corner - 2, transform: nil))
        context.setStrokeColor(color(0xFFFFFF, alpha: 0.14))
        context.setLineWidth(4)
        context.strokePath()
        context.restoreGState()
    }

    // The mark is 20 wide in its viewport. Up to 32 pixels it is drawn larger, at 32 points of
    // the canvas for each of its own, which puts every ring and every gap on whole pixels. At
    // 16 pixels two rings would run into each other, so one heavier ring stands for both.
    let markScale: CGFloat = pixels <= 32 ? 32 : small ? 28 : 25
    let radii: [CGFloat] = pixels <= 16 ? [8.5] : [5, 9]
    let weight: CGFloat = pixels <= 16 ? 3 : 2
    let outer = radii[radii.count - 1] + weight / 2
    // Its box runs from the top of the outer ring down to the ends of that ring's arc.
    let top = markCenter.y - outer
    let bottom = markCenter.y + outer * sin(.pi / 3)
    let centerY = snapped(512 + (markCenter.y - (top + bottom) / 2) * markScale)
    context.saveGState()
    if !small {
        context.setShadow(offset: CGSize(width: 0, height: -8 * scale), blur: 20 * scale,
                          color: color(0x06225F, alpha: 0.30))
    }
    context.translateBy(x: 512, y: centerY)
    context.scaleBy(x: markScale, y: markScale)
    context.translateBy(x: -markCenter.x, y: -markCenter.y)
    context.addPath(mark(rings: radii, weight: weight, dot: weight))
    context.setFillColor(color(0xFFFFFF))
    context.fillPath()
    context.restoreGState()

    return context.makeImage()!
}

func write(_ image: CGImage, to url: URL) throws {
    guard let destination = CGImageDestinationCreateWithURL(
        url as CFURL, UTType.png.identifier as CFString, 1, nil) else {
        throw CocoaError(.fileWriteUnknown)
    }
    CGImageDestinationAddImage(destination, image, nil)
    guard CGImageDestinationFinalize(destination) else { throw CocoaError(.fileWriteUnknown) }
}

guard CommandLine.arguments.count == 2 else {
    FileHandle.standardError.write(Data("usage: make-icon <folder.iconset>\n".utf8))
    exit(64)
}
let folder = URL(fileURLWithPath: CommandLine.arguments[1])
do {
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    for points in [16, 32, 128, 256, 512] {
        try write(drawIcon(pixels: points),
                  to: folder.appendingPathComponent("icon_\(points)x\(points).png"))
        try write(drawIcon(pixels: points * 2),
                  to: folder.appendingPathComponent("icon_\(points)x\(points)@2x.png"))
    }
} catch {
    FileHandle.standardError.write(Data("make-icon: \(error.localizedDescription)\n".utf8))
    exit(1)
}
