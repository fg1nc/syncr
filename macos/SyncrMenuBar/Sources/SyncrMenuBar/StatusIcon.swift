import AppKit

extension OverallState {
    /// The menu bar image of this state. A template image: macOS tints it for light and dark menu bars.
    ///
    /// The images are in the app bundle. A binary run straight out of `swift build` has none and shows a plain folder.
    var icon: NSImage {
        guard let image = Bundle.main.image(forResource: "menu-\(glyph)")
                ?? NSImage(systemSymbolName: "folder", accessibilityDescription: summary) else { return NSImage() }
        image.isTemplate = true
        return image
    }
}
