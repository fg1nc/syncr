# Syncr implementation roadmap · CLI and desktop

**Goal** — install Syncr once and manage the same folders from a shell or the desktop. Each user has one daemon. A one-off sync works without starting a background service. The web app is the full control panel. The tray or menu bar offers shortcuts and remains available when the service stops.

Baseline eeefb81 already has bidirectional sync, a daemon, an embedded web app, OS service helpers and a Mac menu. A two-folder test on macOS reproduced a lock error on a hosted folder, a failure below the root and a JSON status filter that returned both folders. These are the first regression tests. No separate `update` is planned because `sync` already receives and publishes in one invocation.

## Delivery sequence

| Phase | Deliverable | Ready when |
| --- | --- | --- |
| 1 · Everyday CLI | SYN-065–067 · Select the folder, report status and route work to the owning daemon. | From `notes/2026`, sync just `notes` with the daemon running or stopped. The sibling `notes2` never appears in filtered text or JSON. |
| 2 · Service lifecycle | SYN-068 · Open the dashboard, stop, restart and attach without duplicate processes. | A browser can close and the Mac icon can quit while another device continues receiving changes. A deliberate stop stays stopped. |
| 3 · Install and login | SYN-069–070 · Provide one command on PATH and a shared per-user login setting. | After install, a fresh shell finds `syncr`. On sign-in the selected mode starts exactly once. Disabling it leaves the current session alone. |
| 4 · Desktop clients | SYN-071–073 · Mac menu, Windows tray and Linux desktop. | Each client shows errors, paused state and conflicts, opens the dashboard, and has independent controls for the icon and the daemon. |
| 5 · Full web control | SYN-074–075 · Complete setup, peer, provider, recovery and administration workflows. | From a fresh account, connect two folders, resolve a conflict, restore a file, export a recovery kit and retire a device without a shell. |
| 6 · Release evidence | SYN-076 · Exercise packaged builds, upgrades, rollback and sign-in across platforms. | Publish a result per OS and installation type, naming gaps and unsupported desktop sessions. |

**Scheduling** — begin packaging alongside phase 1. Start the web work as soon as the shared daemon operations are available. The three desktop clients can progress independently once startup behavior is defined. Ship CLI improvements first, then each verified desktop package. Full desktop readiness requires all three platforms. Existing provider, security and soak gates remain in force. Budget roughly 8–14 additional engineer-weeks for the whole track, with low confidence until the Windows and Linux login tests and the web command inventory are complete.

## User-facing contract

- **From anywhere** — `syncr init <folder>` creates a repository and `syncr connect <folder>` joins one. Supply backend or invite details. Use `.` for the current directory. Both register the folder and report any missing credentials for unattended use.
- **Inside a folder** — find the nearest parent containing `.syncr/config.properties`. An explicit `--folder` wins. Relative file arguments refer to the current directory when discovery is implicit. Preserve explicit-root scripts. Outside a root, a bare write command fails with guidance and never touches every folder.
- **Status** — `syncr status` selects the enclosing folder or gives an overview outside. `--all` forces the overview. A stopped service cannot certify remote freshness. Keep a stable daemon health check for installers and scripts.
- **Ownership** — dispatch hosted operations through the existing control channel. A stopped daemon permits a standalone operation. A timeout, incompatible daemon or ambiguous result must never trigger a second write. An unavailable peer remains pending until delivery is confirmed.
- **Desktop** — opening Syncr starts or attaches to the service. Closing the browser and quitting the icon leave it running. Stop syncing is a separate action. A stopped web server cannot start itself, so the launcher, tray and CLI remain available.
- **Start at login** — Off, Background only, or Background and icon. Use the OS registration as the source of truth. No browser opens on login. A missing credential surfaces under Needs attention. Only a local authenticated user can change machine settings.
- **Installation** — native and packaged JVM installations expose `syncr`. Preserve existing launchers, profiles, credentials and synchronized data. On Windows offer the current user's PATH. Document desktop environments without a tray.

## Release test

Use two isolated users and a disposable backend. Create and join, change a different file on each side, sync, and compare bytes. Repeat in a nested directory with the daemon active. Exercise simultaneous starts, no UI, interrupted service, missing credentials and a paused folder. Test peer and hybrid delivery independently. Repeat the main workflow entirely from the desktop, then log out and back in for each startup option. Upgrade and roll back with the same folders, confirm there is one coordinator per root, and uninstall without removing user data.

The work packages SYN-065 through SYN-076 are M8 additions. The effort estimate is incremental to the original beta plan. Each package needs tests and user documentation. A package number identifies planned work and does not imply a published GitHub issue.

### Repeatable local dashboard check

With Chrome, Node and `playwright-core` available, run
`./gradlew :syncr-cli:installDist` followed by
`node tools/dashboard_smoke.cjs syncr-cli/build/install/syncr/bin/syncr`.
On Windows, pass `syncr.bat`; the device-to-device part is skipped there.
The harness starts and stops two isolated daemons. It drives the local
dashboards in separate browser contexts with temporary folders and a
disposable filesystem store. It checks the following workflows.

| Dashboard entry | Evidence |
| --- | --- |
| Use a folder already set up | Choose a directory without submitting. Verify that a refresh keeps what is typed and that the page sends the typed credentials using simulated SFTP endpoints. |
| Add a folder | Refuse two different passphrases. Export a kit, reject a damaged kit without reusing stale settings, import the good kit on the second profile and compare file contents. |
| Files, Syncs, Needs you | Pause both clients, edit the same file on each, resume, resolve the conflict from Needs you, browse files, cancel a restore, then restore and compare both copies. |
| Devices, Remove this device | Cancel first, then remove the other test actor, check the changed epoch and the list, and verify the source file. |
| Leave out, Advanced | Preview and save rules, check, repair, write and list save points, request a storage report, preview migration, restore a directory, migrate and compare the source and restored copies. |
| Another device | Create a peer folder, copy a direct invite, compare fingerprints, approve, join and verify a file transfer over loopback. Attach local storage, then check a second direct transfer after reconnecting. |

This check uses no production credentials. Live provider sign-in, relay
failover, multi-device migration, OS login and interactive tray checks remain separate
release tests. The browser dependency is optional and is never packaged.

### Real Mac and Windows services without signing out

Use a disposable profile on each machine. Run the [Mac login check](../macos/SyncrMenuBar/README.md)
from a logged-in GUI session. For Windows, dispatch `distributions.yml` with
`desktopCheck=login`. This builds and installs the ZIP in a temporary directory,
checks the XML for both modes with Task Scheduler's validation-only API and
runs the installed background command twice. Check the authenticated dashboard
and a managed folder after each start. The check leaves existing tasks alone.
A service runner cannot confirm tray visibility. Confirm the icon and the
login trigger separately during an interactive sign-in.

To test both machines together, use a trusted private Tailscale network and
three distinct devices. The Linux host needs Docker, ssh-keyscan, Python 3.9+
and the Tailscale CLI. Both clients connect out to that host. Allow the chosen
rendezvous port and an ephemeral SFTP port within this test network. Use only
trusted hosts since the two selected addresses receive disposable credentials.
No personal profile, repository, password or token is needed.

1. Dispatch `distributions.yml` with `desktopCheck=store` and
   `desktopPeers=MAC_IP,WINDOWS_IP,45893` using the clients' Tailscale IPv4
   addresses. Read the `Ready` line in the Linux job. For a local Linux host,
   run `python3 -u tools/mac_windows_smoke.py store MAC_IP WINDOWS_IP 45893`.
2. Within ten minutes run the following command on the Mac with the printed
   address. Keep it running until it confirms the exchange.

   ```sh
   python3 -u tools/mac_windows_smoke.py mac \
     macos/SyncrMenuBar/build/SyncrMenuBar.app/Contents/MacOS/syncr STORE_IP:45893
   ```

3. When the Mac reports publication, dispatch `distributions.yml` with
   `desktopCheck=sync` and `desktopPeers=STORE_IP:45893`. Use the same
   revision for all three roles. Alternatively run
   `python -u tools/mac_windows_smoke.py windows PATH_TO_ZIP STORE_IP:45893`
   directly on the selected PC. The store waits ten minutes for this client.
4. Require success on all three devices. The clients compare a binary file
   under a nested path with spaces and an accent, the reversed bytes in a
   different file and a revision. The Windows service then stops and restarts.
   Both machines exchange fresh acknowledgements before the store shuts down.
   This checks encrypted repository sync over SFTP. Direct peer mode has
   [separate filesystem requirements](P2P-SMOKE.md).

### Dashboard setup and recovery during a storage outage

Follow the same three-device procedure with a fresh store. Use Node 22 and
`playwright-core@1.66.1` on the Mac with Chrome installed. Add `--dashboard`
to the Mac command. For Windows use `desktopCheck=dashboard` with the same
store endpoint. The workflow installs the browser driver in temporary storage
and uses the machine's Edge installation. For a direct Windows run, provide
Node and the same driver and append `--dashboard` to the Windows command.

Both clients start with empty profiles. The browser test creates a folder,
shares it and joins it through the dashboard. Each client checks the SSH
fingerprint against the disposable server's key before accepting it. The
test closes the browser before waiting for background transfers. It then
stops only the test SFTP forwarder while both devices edit the same file
and save independent drafts. Windows restarts offline. When storage returns,
Windows must reopen its folder without a command or a new passphrase.
Both devices must see the conflict, preserve each other's draft and converge
on the version chosen in **Needs you** on the Mac.

The harness starts and stops the daemons, writes test files and checks
status. Folder configuration and conflict resolution use the real browser
controls. This run does not exercise OS sign-in or the interactive tray.

### Manual sync protocol and recovery

The terminal and hosted sessions use `ManualSync` for one pass. Discovery and application precede publication, a second application lays out any new siblings, and hybrid roots deliver retained history to the backend. The daemon checks the peer separately. A device outside the daemon cannot confirm peer delivery. A blocked or incomplete destination makes the whole request unsuccessful.

The control command `sync-json [absolute folder]` returns an `OK` transport header and one JSON line. The web endpoint `POST /api/roots/sync` returns the same body. The transport header acknowledges a readable envelope. Determine success from the boolean `ok`.

```json
{"ok":false,"action":"sync","schema":1,"error":"notes: PARTIAL 1 pending","roots":[{"root":"notes","state":"PARTIAL","detail":"PARTIAL 1 pending","result":"failed: PARTIAL 1 pending"}]}
```

Each root carries a stable `state` of `COMPLETE`, `PARTIAL`, `BLOCKED` or `FAILED`. The top-level `error` lists unsuccessful folders. Treat `detail` and the legacy `result` as display text. Older clients can continue using the `sync` socket command and its OK/ERROR header. The macOS menu also understands unversioned web replies with a boolean `ok`. The current Windows tray requires a daemon supporting `sync-json`. Upgrade an older daemon before repeating a refused command. Never repeat a mutation automatically after an unknown schema, lost connection or timeout.

The daemon accepts up to 32 live control connections. A request has five seconds to send a line of at most 1,048,576 characters. At most 16 ordinary commands can run or wait concurrently, leaving capacity for status, ping and stop. A single folder admits up to four explicit sync requests including the one in progress. A busy refusal means the rejected operation never started on that folder. Other folders in a multi-folder request may have finished. To observe an outstanding request use `syncr status --json` and check `manualSyncs` for the folder, then inspect destination states and last verification. Zero outstanding operations alone does not establish successful delivery.
