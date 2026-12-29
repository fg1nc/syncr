import AppKit
import SwiftUI

/// The menu itself. Every action maps to a route the daemon already serves, so
/// nothing here can do something the CLI or the web interface cannot undo.
struct MenuContent: View {
    @ObservedObject var model: StatusModel

    var body: some View {
        Text(model.overall.summary)
        if Bundle.main.bundleURL.pathExtension == "app" {
            Button("Allow notifications…") { model.allowNotifications() }
        }

        if let error = model.actionError ?? model.lastError ?? model.stoppedNote ?? model.status?.updateNote {
            Text(error)
        }

        Divider()

        if let status = model.status {
            if status.ui == nil {
                Text("Web UI unavailable · using daemon controls")
            }
            ForEach(status.roots) { root in
                folderMenu(root)
            }
            ForEach(status.unopened ?? []) { folder in
                Menu("\(folder.name) — not opened") {
                    Text(folder.reason ?? "the daemon did not say why")
                    Text(folder.root)
                }
            }
            if model.totalConflicts > 0 && status.ui != nil {
                Divider()
                Button("Settle \(model.totalConflicts) conflict\(model.totalConflicts == 1 ? "" : "s")…") {
                    openWeb()
                }
            }
        } else if SyncrBinary.url != nil {
            Button(model.updating ? "Updating…" : model.isDaemonBusy ? "Starting…" : "Start Syncr") { model.startDaemon() }
                .disabled(model.isDaemonBusy)
        } else {
            Text("No syncr binary in this app")
        }

        Divider()

        Button("Open Syncr") { openWeb() }
            .disabled(model.status?.ui == nil)
        Button("Refresh") { model.refreshNow(); model.startup() }
        Menu("Start at login") {
            if let message = model.startupError { Text(message) }
            ForEach(["off", "background", "desktop"], id: \.self) { mode in
                Button {
                    model.startup(mode)
                } label: {
                    let name = mode == "off" ? "Off" : mode == "background" ? "Background only" : "Background and icon"
                    if model.startupMode == mode { Label(name, systemImage: "checkmark") }
                    else { Text(name) }
                }
            }
        }.onAppear { model.startup() }

        if SyncrBinary.isBundled {
            Menu("Command line tool") {
                if let note = model.cliNote {
                    Text(note)
                    Divider()
                }
                if model.cliInstalled {
                    Text("Linked at \(SyncrBinary.cliLink.path)")
                    Button("Remove it") { model.removeCLI() }
                } else {
                    Button("Install the syncr command") { model.installCLI() }
                    Text("links \(SyncrBinary.cliLink.path)")
                }
            }
        }
        if model.status != nil {
            Button(model.isDaemonBusy ? "Stopping…" : "Stop Syncr") { model.stopDaemon() }
                .disabled(model.busyRoot != nil || SyncrBinary.url == nil)
        }

        Divider()

        Button("Quit menu bar icon") { NSApplication.shared.terminate(nil) }
        .keyboardShortcut("q")
    }

    @ViewBuilder
    private func folderMenu(_ root: DaemonStatus.Root) -> some View {
        Menu("\(root.name) — \(model.busyRoot == root.root ? "working…" : root.state.label)") {
            Text(root.root)
            if let error = root.remoteError ?? root.peer?.error {
                Text(error)
            }
            if let conflicts = root.conflicts, conflicts > 0 {
                Text("\(conflicts) conflict\(conflicts == 1 ? "" : "s")")
            }
            Divider()
            Group {
                Button("Sync now") { model.act("sync", on: root.root) }
                if root.paused {
                    Button("Resume") { model.act("resume", on: root.root) }
                } else {
                    Button("Pause") { model.act("pause", on: root.root) }
                }
                Button("Repair") { model.act("repair", on: root.root) }
            }.disabled(model.busyRoot != nil)
            Divider()
            Button("Reveal in Finder") {
                NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: root.root)])
            }
        }
    }

    private func openWeb() {
        Task {
            if let url = await Task.detached(operation: { DaemonClient.browserURL() }).value {
                NSWorkspace.shared.open(url)
            }
        }
    }
}
