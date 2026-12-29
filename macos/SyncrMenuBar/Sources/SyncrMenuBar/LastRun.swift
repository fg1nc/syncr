import Foundation

/// Whether the daemon ran the last time this app saw it, and under which version of the app.
///
/// Opening the app starts syncing. The exception is the first launch of another version: an
/// upgrade closes and reopens the icon by itself, and a daemon somebody had stopped must not come
/// back because of it.
enum LastRun {

    private static var file: URL { DaemonClient.configDirectory.appendingPathComponent("menubar.last-run") }

    /// A daemon that closed by itself removes this. After a crash it is still there.
    private static var pid: URL { DaemonClient.configDirectory.appendingPathComponent("daemon.pid") }

    /// Left while a daemon is closing to come back as another version, or could not come back.
    private static var restart: URL { DaemonClient.configDirectory.appendingPathComponent("daemon.update") }

    private static func exists(_ url: URL) -> Bool { FileManager.default.fileExists(atPath: url.path) }

    /// True when a daemon runs, or was about to run again: worth asking it to follow this version.
    static var hasDaemon: Bool { exists(pid) || exists(restart) }

    /// Why the daemon did not come back as another version, while it has not.
    static var restartNote: String? {
        let lines = try? String(contentsOf: restart, encoding: .utf8).split(separator: "\n")
        return lines.flatMap { $0.count > 1 ? String($0[1]) : nil }
    }

    static func record(running: Bool, version: String) {
        guard running || !hasDaemon else { return }
        let line = "\(version) \(running ? "running" : "stopped")\n"
        guard (try? String(contentsOf: file, encoding: .utf8)) != line else { return }
        try? line.write(to: file, atomically: true, encoding: .utf8)
    }

    /// True when the daemon was stopped under another version, so this launch leaves it stopped.
    static func staysStopped(version: String) -> Bool {
        guard !hasDaemon, let words = try? String(contentsOf: file, encoding: .utf8).split(whereSeparator: \.isWhitespace)
        else { return false }
        return words.count == 2 && words[1] == "stopped" && words[0] != version
    }
}
