import AppKit
import UserNotifications
import SwiftUI

/// A menu bar presence for a syncr daemon that is already running.
///
/// It owns no repository state and holds no passphrase: it talks to the local web UI
/// or uses daemon commands when the web UI is off. Quitting it stops nothing — the daemon keeps syncing,
/// which is the behaviour a person expects from a menu bar icon.
@main
struct SyncrMenuBarApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var model = StatusModel()

    var body: some Scene {
        MenuBarExtra {
            MenuContent(model: model)
        } label: {
            // A template symbol, so macOS tints it for the menu bar in light
            // and dark appearance rather than us shipping two icons.
            Image(systemName: model.overall.symbol)
                .accessibilityLabel(model.overall.summary)
        }
        .menuBarExtraStyle(.menu)
    }
}

/// Keeps the app out of the Dock and the app switcher. `LSUIElement` in the
/// bundle's Info.plist does the same thing; setting it here as well means a
/// binary run straight out of `swift build` behaves the same as the bundle.
final class AppDelegate: NSObject, NSApplicationDelegate, ObservableObject, UNUserNotificationCenterDelegate {
    @Published var launched = false

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.accessory)
        if Bundle.main.bundleURL.pathExtension == "app" { UNUserNotificationCenter.current().delegate = self }
        launched = true
    }
}

extension AppDelegate {
    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        let page = response.notification.request.identifier == "log" ? "log" : "needs"
        guard let link = await Task.detached(operation: { DaemonClient.browserURL() }).value,
              var parts = URLComponents(url: link, resolvingAgainstBaseURL: false) else { return }
        parts.fragment = page
        if let url = parts.url { await MainActor.run { _ = NSWorkspace.shared.open(url) } }
    }
}
