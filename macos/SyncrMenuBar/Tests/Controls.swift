import Foundation

/// Exercise the menu's real client without depending on an interactive desktop or XCTest.
@main
struct Controls {
    static func main() async throws {
        func summary(_ fields: String) throws -> OverallState {
            let json = "{\"pid\":1," + fields + "}"
            return try JSONDecoder().decode(DaemonStatus.self, from: Data(json.utf8)).overall
        }

        let examples: [(String, OverallState)] = [
            (#""roots":[]"#, .empty),
            (#""roots":[],"opening":1"#, .opening),
            (#""roots":[],"unopened":[{"root":"/closed"}]"#, .error),
            (#""roots":[{"root":"/a","paused":false,"watch":"WATCHING"},{"root":"/b","paused":true}]"#, .paused),
            (#""roots":[{"root":"/a","paused":false,"peer":{"applicationPending":1}}]"#, .pending),
            (#""roots":[{"root":"/a","paused":false,"peer":{"pendingTransfers":2}}]"#, .pending),
            (#""roots":[{"root":"/a","paused":false,"backend":{"pending":1}}]"#, .pending),
            (#""roots":[{"root":"/a","paused":false,"peer":{"error":"offline"}}]"#, .error),
            (#""roots":[{"root":"/a","paused":false,"conflicts":1}]"#, .conflict),
        ]
        for (fields, expected) in examples {
            let actual = try summary(fields)
            precondition(actual == expected, fields)
        }

        var tracker = NoticeTracker()
        let noticeTests: [([String], String?)] = [(["review-a", "space-b"], "needs"), (["space-b"], nil),
                                    (["space-b", "restored-1"], "log"), ([], nil), (["space-b"], "needs")]
        for (notices, expected) in noticeTests {
            let data = try JSONSerialization.data(withJSONObject: ["pid": 1, "roots": [], "notices": notices])
            let status = try JSONDecoder().decode(DaemonStatus.self, from: data)
            precondition(tracker.update(status) == expected)
        }

        precondition(SyncrBinary.isBundled)
        // The script gives us a private home next to the test executable.
        let files = FileManager.default
        precondition(SyncrBinary.home == Bundle.main.executableURL!.deletingLastPathComponent().path)
        try files.createDirectory(at: SyncrBinary.cliDirectory, withIntermediateDirectories: true)
        for target in ["../other-tools/syncr", "/bin/sh"] {
            try files.createSymbolicLink(atPath: SyncrBinary.cliLink.path, withDestinationPath: target)
            precondition(SyncrBinary.hasExistingCLI)
            do {
                _ = try SyncrBinary.installCLI()
                preconditionFailure("Replaced a pre-existing launcher")
            } catch SyncrBinary.Failure.failed(_) {}
            _ = try SyncrBinary.removeCLI()
            let actual = try files.destinationOfSymbolicLink(atPath: SyncrBinary.cliLink.path)
            precondition(actual == target)
            try files.removeItem(at: SyncrBinary.cliLink)
        }
        // A renamed app follows its own login item and command, and nobody else's.
        let apps = files.temporaryDirectory.appendingPathComponent("syncr-\(UUID().uuidString)")
        defer { try? files.removeItem(at: apps) }
        let app = apps.appendingPathComponent("Syncr.app")
        let inside = "/Contents/MacOS/"
        for (program, expected) in [("SyncrMenuBar.app" + inside + "SyncrMenuBar", true), ("SyncrMenuBar.app" + inside + "syncr", true),
                                    ("Other.app" + inside + "other", false), ("elsewhere/SyncrMenuBar.app" + inside + "syncr", false),
                                    ("bin/syncr", false)] {
            precondition(SyncrBinary.isFormerSelf(apps.path + "/" + program, bundle: app) == expected, program)
        }
        precondition(!SyncrBinary.isFormerSelf(apps.path + "/SyncrMenuBar.app" + inside + "syncr", bundle: apps))
        try files.createDirectory(at: apps.appendingPathComponent("SyncrMenuBar.app"), withIntermediateDirectories: true)
        precondition(!SyncrBinary.isFormerSelf(apps.path + "/SyncrMenuBar.app" + inside + "syncr", bundle: app))
        precondition(SyncrBinary.formerLoginMode() == nil)
        _ = try SyncrBinary.installCLI()
        _ = try SyncrBinary.installCLI()
        precondition(SyncrBinary.isCLIInstalled)
        _ = try SyncrBinary.removeCLI()
        print("Existing and dangling launcher links preserved")
        // A daemon stopped before an upgrade stays stopped once; a crash or a restart is not a stop.
        try files.createDirectory(at: DaemonClient.configDirectory, withIntermediateDirectories: true)
        precondition(!LastRun.staysStopped(version: "2.0.0"))
        LastRun.record(running: true, version: "1.0.0")
        precondition(!LastRun.staysStopped(version: "2.0.0"))
        for leftover in ["daemon.pid", "daemon.update"] {
            let file = DaemonClient.configDirectory.appendingPathComponent(leftover)
            try Data().write(to: file)
            LastRun.record(running: false, version: "1.0.0")
            try files.removeItem(at: file)
            precondition(!LastRun.staysStopped(version: "2.0.0"), leftover)
        }
        let restart = DaemonClient.configDirectory.appendingPathComponent("daemon.update")
        precondition(LastRun.restartNote == nil)
        try Data("failed\nthe port is taken\n".utf8).write(to: restart)
        precondition(LastRun.restartNote == "the port is taken")
        try files.removeItem(at: restart)
        LastRun.record(running: false, version: "1.0.0")
        precondition(LastRun.staysStopped(version: "2.0.0") && !LastRun.staysStopped(version: "1.0.0"))
        LastRun.record(running: false, version: "2.0.0")
        precondition(!LastRun.staysStopped(version: "2.0.0"))
        let root = CommandLine.arguments[1]
        for web in [false, true] {
            try SyncrBinary.run(["daemon", "start", web ? "--ui" : "--no-ui"])
            defer { _ = try? SyncrBinary.run(["daemon", "stop"]) }
            var status = try await DaemonClient.status()
            for _ in 0..<100 where status.roots.isEmpty || (status.ui != nil) != web {
                try await Task.sleep(nanoseconds: 100_000_000)
                status = try await DaemonClient.status()
            }
            precondition(status.roots.count == 1 && (status.ui != nil) == web)
            let link = DaemonClient.browserURL()
            precondition((link != nil) == web)
            if let link {
                precondition(link != DaemonClient.browserURL())
                let (_, first) = try await URLSession.shared.data(from: link)
                let (_, replay) = try await URLSession.shared.data(from: link)
                precondition((first as? HTTPURLResponse)?.statusCode == 200)
                precondition((replay as? HTTPURLResponse)?.statusCode == 403)
            }
            for action in ["pause", "resume", "sync"] {
                try await DaemonClient.act(action, root: root, useWeb: status.ui != nil)
                let updated = try await DaemonClient.status()
                precondition(updated.pid == status.pid && updated.roots[0].paused == (action == "pause"))
            }
            print("Status and folder controls passed with web UI \(web ? "on" : "off")")
        }
    }
}
