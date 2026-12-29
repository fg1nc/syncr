import Foundation

/// What `GET /api/status` answers. Only the fields the menu shows are decoded;
/// the daemon is free to add more without this failing to parse.
struct DaemonStatus: Decodable {
    let pid: Int
    let started: String?
    let opening: Int?
    let roots: [Root]
    let unopened: [Unopened]?
    let ui: Ui?
    let notices: [String]?
    /// Why the daemon still runs an earlier version than the one installed.
    let updateNote: String?

    struct Root: Decodable, Identifiable {
        let root: String
        let repository: String?
        let provider: String?
        let paused: Bool
        let watch: String?
        let watchedDirectories: Int?
        let pendingSignals: Int?
        let unstable: Int?
        let conflicts: Int?
        let remoteError: String?
        let detection: String?

        let peer: Peer?
        let backend: Backend?

        struct Peer: Decodable {
            let error: String?
            let pendingTransfers: Int?
            let applicationPending: Int?
        }

        struct Backend: Decodable {
            let pending: Int
        }

        var id: String { root }

        /// The last path component, which is what a person calls the folder.
        var name: String { (root as NSString).lastPathComponent }

        /// One folder's state, in the order a reader cares about: a problem
        /// first, then whether it is busy, then rest.
        var state: RootState {
            if remoteError != nil || peer?.error != nil { return .error }
            if (conflicts ?? 0) > 0 { return .conflict }
            if paused { return .paused }
            if (pendingSignals ?? 0) > 0 || (unstable ?? 0) > 0 { return .syncing }
            if (peer?.pendingTransfers ?? 0) > 0 || (peer?.applicationPending ?? 0) > 0
                || (backend?.pending ?? 0) > 0 { return .pending }
            if watch == "WATCHING" { return .watching }
            return .idle
        }
    }

    /// A registered folder the daemon could not open, with the reason it gives.
    /// These are easy to miss in the web interface and are exactly the case
    /// where a person wonders why nothing is syncing, so the menu shows them.
    struct Unopened: Decodable, Identifiable {
        let root: String
        let reason: String?
        var id: String { root }
        var name: String { (root as NSString).lastPathComponent }
    }

    var overall: OverallState {
        if unopened?.isEmpty == false { return .error }
        let states = roots.map(\.state)
        if states.contains(.error) { return .error }
        if states.contains(.conflict) { return .conflict }
        if (opening ?? 0) > 0 { return .opening }
        if roots.isEmpty { return .empty }
        if states.contains(.paused) { return .paused }
        if states.contains(.pending) { return .pending }
        if states.contains(.syncing) { return .syncing }
        if states.contains(.idle) { return .idle }
        return .watching
    }

    struct Ui: Decodable {
        let port: Int?
        let configDir: String?
        let published: Bool?
    }
}

enum RootState {
    case watching, pending, syncing, paused, conflict, error, idle

    var label: String {
        switch self {
        case .watching: return "Watching"
        case .pending: return "Delivery pending"
        case .syncing: return "Syncing…"
        case .paused: return "Paused"
        case .conflict: return "Conflicts"
        case .error: return "Error"
        case .idle: return "Not watching"
        }
    }
}

/// What the menu bar icon says at a glance, worst-first across every folder.
enum OverallState {
    case stopped, error, conflict, syncing, paused, watching, opening, empty, pending, idle, updating

    /// The drawing of this state: icons/menu/<glyph>.svg, bundled as menu-<glyph>.png.
    var glyph: String {
        switch self {
        case .stopped: return "stopped"
        case .error: return "error"
        case .conflict: return "conflict"
        case .syncing: return "syncing"
        case .paused: return "paused"
        case .watching: return "watching"
        case .opening, .pending, .updating: return "pending"
        case .empty: return "empty"
        case .idle: return "idle"
        }
    }

    var summary: String {
        switch self {
        case .stopped: return "Syncr is not running"
        case .error: return "A folder needs attention"
        case .conflict: return "Conflicts to settle"
        case .syncing: return "Syncing…"
        case .paused: return "One or more folders paused"
        case .watching: return "Watching folders"
        case .opening: return "Opening folders…"
        case .empty: return "No folders yet"
        case .pending: return "Delivery pending"
        case .idle: return "Some folders are scan-only"
        case .updating: return "Restarting as the new version…"
        }
    }
}

/// Only react to the leading edge. Losing a poll is not proof of recovery.
struct NoticeTracker {
    private var active: Set<String> = []

    mutating func update(_ status: DaemonStatus) -> String? {
        guard (status.opening ?? 0) == 0 else { return nil }
        let next = Set(status.notices ?? [])
        let fresh = next.subtracting(active)
        active = next
        if fresh.isEmpty { return nil }
        return fresh.contains { !$0.hasPrefix("restored-") } ? "needs" : "log"
    }
}
