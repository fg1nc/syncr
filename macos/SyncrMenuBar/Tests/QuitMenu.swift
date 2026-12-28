import AppKit

// Exercise the normal app termination path. Only target this test's launchd job.
guard let pid = Int32(CommandLine.arguments[1]),
      let app = NSRunningApplication(processIdentifier: pid),
      app.bundleIdentifier == "io.fginc.syncr.menubar",
      app.executableURL?.path == CommandLine.arguments[2],
      app.isFinishedLaunching,
      app.activationPolicy == .accessory else { exit(2) }
print("Syncr is running as a menu bar app")
if !app.terminate() { exit(3) }
