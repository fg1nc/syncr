# Desktop checks and known limits

**Before setup** choose storage-backed folders on Windows. Peer and hybrid
folders require macOS or Linux. Verify the [release manifest](DISTRIBUTION.md)
against the tagged Syncr release workflow before extracting your download.
Sigstore proves the origin of that manifest. The operating system checks the
application publisher separately. Stop if a signature differs or an OS
security check blocks launch. Leave quarantine and reputation checks enabled.

| Target | Delivery | Additional checks before claiming platform trust |
| --- | --- | --- |
| Apple Silicon | Menu bar app in DMG and Homebrew cask | Developer ID Application, notarization, stapled tickets and Gatekeeper on the downloaded products |
| Windows x64 | ZIP with tray and CLI | Authenticode and timestamp on both extracted programs. No MSI is shipped. |
| Linux x64 | Portable ZIP with bundled runtime | Verify the archive and inventory. No client deb or rpm is shipped. The relay is a separate server archive. |

All three platforms have a portable ZIP. Native app signing results do not
extend to these ZIPs. See each release's actual signing status. The v0.1.2
Mac app was ad-hoc signed and its downloaded cask failed Gatekeeper on Apple
Silicon. The Windows app was unsigned.

## Reproduce the checks

Use a reviewed revision and disposable profiles with no existing login job.
Record the commit, OS version and architecture, package digest, signing status,
and each step's outcome.
Never include private folder names, user names, tokens or certificate details.

```sh
gh workflow run distributions.yml --ref main -f desktopCheck=preflight
gh workflow run distributions.yml --ref main -f hosted=all -f publish=false
gh workflow run distributions.yml --ref main -f hosted=all -f desktopCheck=native -f publish=false
```

Preflight reports Windows identity availability. The [Apple rehearsal](DISTRIBUTION.md#apple-rehearsal)
runs on GitHub-hosted Macs. Hosted distribution jobs test the bundled runtime,
first sync, upgrade, binary rollback and data retention after software removal.
The native mode also builds a separate prior version for replacement testing.

- Linux creates a temporary account on the disposable Ubuntu runner, installs
  the ZIP and enables the login service. Restarting that account's user
  manager must reopen the folder through default.target. After uninstalling
  the service a second restart must leave it stopped. The check compares
  hashes of the user files, profile, passphrase and store after program removal.
- On a disposable Windows VM, manual hosted builds exercise the login tasks
  on demand in both background and desktop modes. The test refuses to
  replace an existing task. It verifies sync, service shutdown, task removal
  and persistence of data after removing the application. For a configured
  Authenticode release, a separate clean VM checks the expected signer and
  timestamp on **both** extracted executables before running those tests.
  Unsigned manual builds cannot provide this publisher evidence.
- The Apple rehearsal on macOS 15.8.3
  passed Developer ID, notarization, stapling, Gatekeeper, installed login
  checks and native sync for both the DMG and candidate cask.

These checks exercise startup mechanisms without an interactive sign-out.
Record actual session changes and the downloaded release separately.

1. In a clean Mac account download the notarized DMG. Run
   `xcrun stapler validate "$image"` and
   `spctl --assess --type open --context context:primary-signature "$image"`.
   Install from the mounted image. Repeat in another clean profile with the
   Homebrew tap using `brew install --cask syncr-app`. For **both** run
   `codesign --verify --deep --strict /Applications/SyncrMenuBar.app`,
   `xcrun stapler validate /Applications/SyncrMenuBar.app` and
   `spctl --assess --type execute --verbose=2 /Applications/SyncrMenuBar.app`.
   Confirm the expected publisher and open normally in Finder.
2. On Windows check both extracted programs with
   `signtool verify /pa /all /tw Syncr\syncr.exe Syncr\SyncrTray.exe`.
   Verify the expected publisher and timestamp before opening the tray.
   For [SmartScreen reputation](https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/smartscreen-reputation),
   maintain the same verified publisher across versions, timestamp each build
   and distribute the original bytes from the official release. Even signed
   downloads can warn. Investigate unexpected detections with Microsoft
   before distribution. Never instruct users to disable SmartScreen.
3. For each portable ZIP follow [per-user installation](DISTRIBUTION.md#install-and-run).
   For every delivery path create a disposable filesystem folder pair,
   sync a known file, compare bytes and run verification. Enable login startup
   using the desktop setting or the documented service helper. Sign out and
   back in. Confirm one daemon, the original registration and another sync.
4. Disable login startup, stop Syncr and remove only the installed software
   (use `brew uninstall --cask syncr-app` for the cask). Preserve the registry,
   recovery material, folder contents and .syncr state. Check their hashes,
   then sign in again and confirm that no previous login job started.
