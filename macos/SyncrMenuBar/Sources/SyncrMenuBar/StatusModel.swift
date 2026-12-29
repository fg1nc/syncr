import AppKit
import UserNotifications
import Foundation
import SwiftUI

/// Holds what the menu draws, refreshed on a timer.
///
/// Polling rather than `/api/events`: the menu only has to be right when it is
/// open, the status route is a cheap local call, and a stream would have to be
/// torn down and rebuilt every time the daemon restarts — which is exactly the
/// moment this app has to keep working. The interval is short enough that the
/// icon follows a sync, and the menu refreshes on open regardless.
@MainActor
final class StatusModel: ObservableObject {

    @Published private(set) var startupMode = ""
    @Published private(set) var startupError: String?

    func startup(_ choice: String? = nil) {
        Task {
            do {
                startupMode = try await Task.detached {
                    try SyncrBinary.run(["daemon", "login"] + (choice.map { [$0] } ?? []))
                }.value
                startupError = nil
            } catch { startupError = error.localizedDescription }
        }
    }

    @Published private(set) var status: DaemonStatus?
    @Published private(set) var lastError: String?
    /// Set while an action runs, so the menu can say so rather than look inert.
    @Published private(set) var busyRoot: String?

    private var tracker = NoticeTracker()

    func allowNotifications() {
        Task {
            do {
                let allowed = try await UNUserNotificationCenter.current().requestAuthorization(options: [.alert])
                if allowed { tracker = NoticeTracker() }
                else { actionError = "Use System Settings → Notifications to allow alerts. Needs you is always available." }
            } catch { actionError = error.localizedDescription }
        }
    }

    private func notify(_ current: DaemonStatus) {
        guard Bundle.main.bundleURL.pathExtension == "app", let page = tracker.update(current) else { return }
        let attention = page == "needs"
        Task {
            let center = UNUserNotificationCenter.current()
            let settings = await center.notificationSettings()
            guard settings.authorizationStatus == .authorized else { return }
            let content = UNMutableNotificationContent()
            content.title = "Syncr"
            content.body = attention ? "Sync needs attention. Open Needs you to review." : "Restore complete. Open Log for details."
            let request = UNNotificationRequest(identifier: attention ? "needs" : "log", content: content, trigger: nil)
            try? await center.add(request)
        }
    }

    private var timer: Timer?
    private var refreshGeneration = 0
    private var refreshing = false
    @Published private(set) var actionError: String?
    private static let interval: TimeInterval = 3

    /// Polling begins with the model rather than on a scene event. A menu bar
    /// app has no window to appear, and the delegate's "did finish launching"
    /// can land before the scene observes it — which leaves the timer unstarted
    /// and the icon permanently claiming the daemon is down.
    init() {
        // Keep what was set up before the bundle was renamed: the login choice and the command.
        startup(SyncrBinary.formerLoginMode())
        if SyncrBinary.isBundled && SyncrBinary.isCLIFormerSelf { installCLI() }
        updateDaemon()
    }

    /// Set while a daemon left by the version before this one makes way for the bundled one.
    @Published private(set) var updating = false

    /// Says that this launch left the daemon stopped, until somebody starts it.
    @Published private(set) var stoppedNote: String?

    private static let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String

    /// Quitting the icon leaves the daemon running, so after an upgrade the one that runs is the
    /// former version. The command decides what to do with it: it restarts a daemon of this app,
    /// and leaves alone one that is current or belongs to another installation. Polling starts
    /// afterwards, so nothing here takes the pause between the two for a stop.
    private func updateDaemon() {
        guard SyncrBinary.isBundled, LastRun.hasDaemon else { return start() }
        updating = true
        busyRoot = daemonBusyKey
        Task {
            do {
                _ = try await Task.detached { try SyncrBinary.run(["daemon", "update"]) }.value
            } catch {
                actionError = error.localizedDescription.components(separatedBy: .newlines).last
            }
            busyRoot = nil
            updating = false
            start()
        }
    }

    func start() {
        guard timer == nil else { return }
        refreshNow()
        let t = Timer.scheduledTimer(withTimeInterval: Self.interval, repeats: true) { [weak self] _ in
            Task { @MainActor in
                guard let self, !self.refreshing, self.busyRoot == nil else { return }
                self.refreshNow()
            }
        }
        // The menu tracking mode matters: without it the timer stops firing
        // while the menu is open, which is the one time it is being read.
        RunLoop.main.add(t, forMode: .common)
        timer = t
    }

    func stop() {
        timer?.invalidate()
        timer = nil
    }

    func refreshNow() {
        Task { await refresh() }
    }

    /// Set once the launch-time start has been tried, or as soon as somebody
    /// chooses **Stop Syncr**. Without it the poll would start a daemon again
    /// three seconds after every deliberate stop, which would make that menu
    /// item look broken.
    private var handledLaunchStart = false

    func refresh() async {
        refreshGeneration += 1
        let generation = refreshGeneration
        refreshing = true
        defer { if generation == refreshGeneration { refreshing = false } }
        do {
            let current = try await DaemonClient.status()
            guard generation == refreshGeneration else { return }
            status = current
            notify(current)
            lastError = nil
            stoppedNote = nil
            if let version = Self.version { LastRun.record(running: true, version: version) }
            // A daemon that was already up needs no starting, and must not be
            // restarted later in this run.
            handledLaunchStart = true
        } catch {
            guard generation == refreshGeneration else { return }
            // A daemon that is not running is the ordinary case, not a fault:
            // it clears the folder list and the icon says so.
            status = nil
            if case DaemonClient.Failure.notRunning = error {
                lastError = nil
                if handledLaunchStart {
                    if busyRoot == nil, let version = Self.version { LastRun.record(running: false, version: version) }
                } else {
                    startOnLaunchIfNeeded()
                }
            } else {
                lastError = error.localizedDescription
            }
        }
    }

    /// Opening the app is how somebody asks for their folders to sync, so the
    /// daemon starts with it rather than waiting to be asked twice. It happens
    /// once: a stop stays stopped until it is started again on purpose, and a stop
    /// from before an upgrade outlives it.
    ///
    /// A machine with no syncr command of its own also gets one, linked from
    /// the app — installing the app is then the whole installation, and the
    /// documentation's `syncr …` lines work in a terminal without a second
    /// download. A machine that already has one is left exactly as it is.
    private func startOnLaunchIfNeeded() {
        guard !handledLaunchStart, SyncrBinary.url != nil else { return }
        handledLaunchStart = true
        if SyncrBinary.isBundled && !SyncrBinary.hasExistingCLI {
            installCLI()
        }
        if let version = Self.version, LastRun.staysStopped(version: version) {
            stoppedNote = "Syncr was stopped before this update, and stays stopped."
            return
        }
        startDaemon()
    }

    func startDaemon() {
        runDaemon("start")
    }

    func stopDaemon() {
        handledLaunchStart = true
        runDaemon("stop")
    }

    private func runDaemon(_ action: String) {
        guard busyRoot == nil else { return }
        busyRoot = daemonBusyKey
        actionError = nil
        Task {
            do {
                _ = try await Task.detached { try SyncrBinary.run(["daemon", action]) }.value
            } catch {
                actionError = error.localizedDescription
            }
            busyRoot = nil
            await refresh()
        }
    }

    /// A sentinel for "the daemon itself is busy", which is not a folder path
    /// and so can never collide with one.
    let daemonBusyKey = ""

    /// What the last install or removal said, shown in the menu until the next
    /// one. Installing a command and then finding nothing different anywhere
    /// is worse than a line of text saying where it went.
    @Published private(set) var cliNote: String?
    @Published private(set) var cliInstalled = SyncrBinary.isCLIInstalled

    func installCLI() {
        do {
            cliNote = try SyncrBinary.installCLI()
        } catch {
            cliNote = error.localizedDescription
        }
        cliInstalled = SyncrBinary.isCLIInstalled
    }

    func removeCLI() {
        do {
            cliNote = try SyncrBinary.removeCLI()
        } catch {
            cliNote = error.localizedDescription
        }
        cliInstalled = SyncrBinary.isCLIInstalled
    }

    var isDaemonBusy: Bool { busyRoot == daemonBusyKey && busyRoot != nil }

    func act(_ action: String, on root: String) {
        guard let status, busyRoot == nil else { return }
        busyRoot = root
        actionError = nil
        Task {
            do {
                try await DaemonClient.act(action, root: root, useWeb: status.ui != nil)
            } catch {
                actionError = error.localizedDescription
            }
            busyRoot = nil
            await refresh()
        }
    }

    /// The one line of explanation the menu has room for.
    var message: String? {
        if let message = actionError ?? lastError ?? stoppedNote { return message }
        return status.map(\.updateNote) ?? (updating ? nil : LastRun.restartNote)
    }

    var overall: OverallState {
        status?.overall ?? (updating ? .updating : lastError == nil ? .stopped : .error)
    }

    var totalConflicts: Int {
        status?.roots.reduce(0) { $0 + ($1.conflicts ?? 0) } ?? 0
    }
}
