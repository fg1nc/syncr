import Foundation

/// Talks to the daemon's loopback interface, the same one `syncr ui` opens.
///
/// The daemon writes two files into its configuration directory when it starts
/// serving: `ui.url`, the public loopback address, and
/// `ui.token`, the native client credential. Reading them is how this app finds a
/// daemon that picked a free port, and it is also why the app needs no
/// configuration of its own. A running daemon can also have the web UI disabled.
struct DaemonClient {

    enum Failure: Error, LocalizedError {
        case notRunning
        case http(Int)
        case refused(String)

        var errorDescription: String? {
            switch self {
            case .notRunning: return "syncr is not running"
            case .http(let code): return "the daemon answered \(code)"
            case .refused(let why): return why
            }
        }
    }

    /// `$XDG_CONFIG_HOME/syncr`, or `~/.config/syncr`, matching the CLI.
    static var configDirectory: URL {
        let env = ProcessInfo.processInfo.environment
        if let config = env["SYNCR_CONFIG"], !config.isEmpty { return URL(fileURLWithPath: config) }
        if let xdg = env["XDG_CONFIG_HOME"], !xdg.isEmpty {
            return URL(fileURLWithPath: xdg).appendingPathComponent("syncr")
        }
        return FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent(".config/syncr")
    }

    /// The token the loopback entrance accepts, or nil when no daemon has served.
    static func token() -> String? {
        let file = configDirectory.appendingPathComponent("ui.token")
        guard let raw = try? String(contentsOf: file, encoding: .utf8) else { return nil }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : trimmed
    }

    static func baseURL() -> URL? {
        let file = configDirectory.appendingPathComponent("ui.url")
        guard let raw = try? String(contentsOf: file, encoding: .utf8) else { return nil }
        let line = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard var parts = URLComponents(string: line),
              parts.scheme == "http", parts.host == "127.0.0.1", parts.port != nil,
              parts.user == nil, parts.password == nil else { return nil }
        parts.query = nil
        parts.fragment = nil
        parts.path = ""
        return parts.url
    }

    /// Each browser launch needs a new, short-lived code from the control socket.
    static func browserURL() -> URL? {
        guard let output = try? SyncrBinary.run(["ui"]),
              let first = output.split(separator: "\n").first,
              let base = baseURL(),
              first.hasPrefix(base.absoluteString + "/?code=") else { return nil }
        return URL(string: String(first))
    }

    private static func request(_ path: String, method: String, body: String?) throws -> URLRequest {
        guard let base = baseURL(), let token = token() else { throw Failure.notRunning }
        guard let url = URL(string: path, relativeTo: base) else { throw Failure.notRunning }
        var r = URLRequest(url: url)
        r.httpMethod = method
        r.timeoutInterval = 10
        r.httpShouldHandleCookies = false
        r.setValue(token, forHTTPHeaderField: "X-Syncr-Token")
        // Every state-changing route requires this header. A browser form post
        // from another site cannot add it, which is what it is there for.
        r.setValue("1", forHTTPHeaderField: "X-Syncr")
        if let body {
            r.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
            r.httpBody = Data(body.utf8)
        }
        return r
    }

    static func status() async throws -> DaemonStatus {
        do {
            return try await webStatus()
        } catch {
            // With --no-ui there are no web files. A PID file is only a hint:
            // require the control socket to return a real status before attaching.
            guard FileManager.default.fileExists(atPath: configDirectory.appendingPathComponent("daemon.pid").path),
                  SyncrBinary.url != nil else { throw error }
            return try await Task.detached {
                do {
                    let json = try SyncrBinary.run(["status", "--all", "--json"])
                    return try JSONDecoder().decode(DaemonStatus.self, from: Data(json.utf8))
                } catch SyncrBinary.Failure.failed(let message)
                    where message.components(separatedBy: .newlines).contains(#"{"daemon":false}"#) {
                    throw Failure.notRunning
                }
            }.value
        }
    }

    private static func webStatus() async throws -> DaemonStatus {
        let (data, response) = try await URLSession.shared.data(
            for: try request("/api/status", method: "GET", body: nil))
        guard let http = response as? HTTPURLResponse else { throw Failure.notRunning }
        guard http.statusCode == 200 else { throw Failure.http(http.statusCode) }
        return try JSONDecoder().decode(DaemonStatus.self, from: data)
    }

    /// Drives one folder: `sync`, `pause`, `resume` or `repair`. The daemon
    /// answers `{"ok":false}` or an `error` for a request it will not honour,
    /// which is a refusal to show rather than a failure to retry.
    @discardableResult
    static func act(_ action: String, root: String, useWeb: Bool) async throws -> String {
        // Choose one transport before sending. Never repeat an ambiguous write.
        if !useWeb {
            return try await Task.detached {
                try SyncrBinary.run(["daemon", action, "--folder", root])
            }.value
        }
        var escaped = CharacterSet.alphanumerics
        escaped.insert(charactersIn: "-._~")
        let encoded = root.addingPercentEncoding(withAllowedCharacters: escaped) ?? root
        let (data, response) = try await URLSession.shared.data(
            for: try request("/api/roots/\(action)", method: "POST", body: "root=\(encoded)"))
        guard let http = response as? HTTPURLResponse else { throw Failure.notRunning }
        let text = String(data: data, encoding: .utf8) ?? ""
        guard http.statusCode == 200 else {
            throw Failure.refused(errorMessage(in: text) ?? "the daemon answered \(http.statusCode)")
        }
        if action == "sync" {
            // An unversioned envelope is the legacy response. Never replay a missing or unknown reply.
            guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  object["schema"] == nil || object["schema"] as? Int == 1,
                  object["ok"] as? Bool == true, object["error"] == nil else {
                throw Failure.refused(errorMessage(in: text) ?? "Check sync status before trying again.")
            }
        } else if let why = errorMessage(in: text) { throw Failure.refused(why) }
        return text
    }

    /// The daemon's refusals are `{"error":"…"}`; pull the sentence out so the
    /// menu can show it instead of a status code.
    private static func errorMessage(in body: String) -> String? {
        guard let data = body.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else { return nil }
        if let error = object["error"] as? String { return error }
        return nil
    }
}
