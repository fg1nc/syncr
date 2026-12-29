import Foundation

/// The syncr command this app drives.
///
/// A release bundle carries the GraalVM native binary at
/// `Contents/MacOS/syncr`, so the app is self-contained: installing it
/// installs syncr, and the menu can start the daemon rather than telling
/// someone to open a terminal and type. A development build assembled without
/// it falls back to a syncr already on the machine, so `swift build` stays
/// useful without waiting on a native-image compile.
enum SyncrBinary {

    enum Failure: Error, LocalizedError {
        case missing
        case failed(String)

        var errorDescription: String? {
            switch self {
            case .missing: return "no syncr binary in this app or on this machine"
            case .failed(let why): return why
            }
        }
    }

    /// The user's home. `NSHomeDirectory()` reads the password database and
    /// ignores `HOME`, which is right for a shipped app and impossible to
    /// point somewhere else for a test; an explicit `HOME` wins, the same way
    /// an explicit `XDG_CONFIG_HOME` decides where the daemon is looked for.
    static var home: String {
        let env = ProcessInfo.processInfo.environment
        if let home = env["HOME"], !home.isEmpty { return home }
        return NSHomeDirectory()
    }

    /// Where an installed syncr tends to be, for a build without one bundled.
    private static var fallbacks: [String] {
        ["\(home)/.local/bin/syncr", "/opt/homebrew/bin/syncr", "/usr/local/bin/syncr"]
    }

    static var bundled: URL? {
        guard let dir = Bundle.main.executableURL?.deletingLastPathComponent() else { return nil }
        let candidate = dir.appendingPathComponent("syncr")
        return FileManager.default.isExecutableFile(atPath: candidate.path) ? candidate : nil
    }

    static var url: URL? {
        if let bundled { return bundled }
        for path in fallbacks where FileManager.default.isExecutableFile(atPath: path) {
            return URL(fileURLWithPath: path)
        }
        return nil
    }

    /// True when the command came with the app rather than off the machine.
    static var isBundled: Bool { bundled != nil }

    /// True when this machine already has a syncr command of its own, from
    /// Homebrew or one of the repository's install tasks. The app installs its
    /// own only when there is none: an existing install is somebody's choice,
    /// and replacing it from a menu bar icon is not this app's call.
    static var hasExistingCLI: Bool {
        // isExecutableFile follows links, including ones on an unmounted volume.
        let files = FileManager.default
        return files.fileExists(atPath: cliLink.path)
            || (try? files.destinationOfSymbolicLink(atPath: cliLink.path)) != nil
            || fallbacks.contains { files.isExecutableFile(atPath: $0) }
    }

    /// Runs syncr and waits. The daemon detaches itself, so `daemon start`
    /// returns as soon as it is up rather than blocking for its lifetime.
    @discardableResult
    static func run(_ arguments: [String]) throws -> String {
        guard let url else { throw Failure.missing }
        let process = Process()
        process.executableURL = url
        process.arguments = arguments
        // Pass the environment through, so a daemon started here reads the
        // same XDG_CONFIG_HOME the app itself read to find it.
        process.environment = ProcessInfo.processInfo.environment
        let out = Pipe()
        process.standardOutput = out
        process.standardError = out
        try process.run()
        let data = out.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        let text = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard process.terminationStatus == 0 else {
            throw Failure.failed(text.isEmpty ? "syncr exited \(process.terminationStatus)" : text)
        }
        return text
    }

    /// The version string, for the menu's About line. Nil when there is no
    /// binary at all, which is what the menu says instead of a version.
    static func version() -> String? {
        guard url != nil else { return nil }
        return try? run(["--version"]).split(separator: "\n").first.map(String.init) ?? ""
    }

    // MARK: - Following the app when its bundle is renamed

    /// True when `path` ran from an app that stood beside this one under another
    /// name and is gone, such as `/Applications/SyncrMenuBar.app` for a
    /// `/Applications/Syncr.app`. A program that still exists, or that lived in
    /// another folder or on another volume, belongs to somebody else.
    static func isFormerSelf(_ path: String, bundle: URL = Bundle.main.bundleURL) -> Bool {
        // Resolve the folder, which exists. Foundation spells the path of a missing file differently.
        func folder(of app: URL) -> String { app.deletingLastPathComponent().resolvingSymlinksInPath().path }
        let program = URL(fileURLWithPath: path)
        let macOS = program.deletingLastPathComponent()
        let former = macOS.deletingLastPathComponent().deletingLastPathComponent()
        return bundle.pathExtension == "app" && former.pathExtension == "app"
            && macOS.path == former.path + "/Contents/MacOS"
            && ["SyncrMenuBar", "syncr"].contains(program.lastPathComponent)
            && folder(of: former) == folder(of: bundle)
            && !FileManager.default.fileExists(atPath: former.path)
    }

    /// The login choice to write again because it names a former self, or nil
    /// when the login item is absent, valid or not this app's.
    static func formerLoginMode() -> String? {
        let plist = URL(fileURLWithPath: home).appendingPathComponent("Library/LaunchAgents/io.fginc.syncr.plist")
        guard let agent = NSDictionary(contentsOf: plist),
              let program = (agent["ProgramArguments"] as? [String])?.first, isFormerSelf(program) else { return nil }
        return program.hasSuffix("/SyncrMenuBar") ? "desktop" : "background"
    }

    // MARK: - The `syncr` command on the PATH

    /// Where the repository's own installers put it, so an app-installed
    /// command and `./gradlew installSyncrJvm` do not disagree about the path.
    static var cliDirectory: URL {
        URL(fileURLWithPath: home).appendingPathComponent(".local/bin")
    }

    /// Installed as `syncr`, not `syncrn`: someone who installed the app has
    /// no jlink launcher to keep the plain name for, and every command in the
    /// documentation is `syncr`.
    static var cliLink: URL { cliDirectory.appendingPathComponent("syncr") }

    /// True when `~/.local/bin/syncr` is this app's binary — a symlink we own,
    /// not somebody else's install that happens to share the name.
    static var isCLIInstalled: Bool {
        guard let bundled,
              let target = try? FileManager.default.destinationOfSymbolicLink(atPath: cliLink.path)
        else { return false }
        return URL(fileURLWithPath: target).standardizedFileURL == bundled.standardizedFileURL
    }

    /// True when `~/.local/bin/syncr` is a link this app made under a former name.
    static var isCLIFormerSelf: Bool {
        guard let target = try? FileManager.default.destinationOfSymbolicLink(atPath: cliLink.path) else { return false }
        return isFormerSelf(target)
    }

    /// Links the bundled binary onto the PATH. A symlink rather than a copy,
    /// so the command follows the app when it updates instead of silently
    /// staying at the version that was current the day it was installed.
    ///
    /// Anything already at that path that is not ours is left alone: an
    /// install put there by the Gradle tasks or Homebrew is not this app's to
    /// replace, and quietly overwriting it would be the kind of surprise a
    /// menu item should never spring.
    static func installCLI() throws -> String {
        guard let bundled else { throw Failure.missing }
        let files = FileManager.default
        try files.createDirectory(at: cliDirectory, withIntermediateDirectories: true)

        if isCLIInstalled { return "already installed at \(cliLink.path)" }
        if isCLIFormerSelf { try files.removeItem(at: cliLink) }
        if files.fileExists(atPath: cliLink.path)
            || (try? files.destinationOfSymbolicLink(atPath: cliLink.path)) != nil {
            throw Failure.failed("\(cliLink.path) already exists and was not put there by this app; "
                + "remove it first if you want the app's syncr instead")
        }

        try files.createSymbolicLink(at: cliLink, withDestinationURL: bundled)
        let path = ProcessInfo.processInfo.environment["PATH"] ?? ""
        let onPath = path.split(separator: ":").contains { $0 == cliDirectory.path }
        return onPath
            ? "installed \(cliLink.path)"
            : "installed \(cliLink.path) — it may need adding to your PATH"
    }

    /// Removes the link, and only ever the link this app made.
    static func removeCLI() throws -> String {
        guard isCLIInstalled else { return "nothing installed by this app" }
        try FileManager.default.removeItem(at: cliLink)
        return "removed \(cliLink.path)"
    }
}
