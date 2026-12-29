# Distributions and beta upgrades (SYN-030)

Release packaging and upgrade checks are implemented. Publication requires successful
platform CI and the remaining M8 gates, including [SYN-024 live-provider evidence](PROVIDER-RELEASE.md).
A signed archive proves origin and integrity; it does not establish that every beta gate passed.

For a checkout without release artifacts, use the [Java 25 source build](GETTING-STARTED.md#before-anything-else). The package instructions below apply after publication. Homebrew also requires the checksum PR to be merged.

## Supported packages

The workflow builds Linux x86-64, macOS Apple Silicon, and Windows x86-64 ZIPs on
native runners. Each `syncr-VERSION-OS-ARCH.zip` contains launchers, all storage plugins and
application libraries, Eclipse Temurin **25.0.5.1+2**, its module legal notices, per-user
installers and optional login-service helpers, `VERSION`, `SBOM.cdx.json`, `LICENSE`,
`NOTICE`, `THIRD-PARTY-NOTICES.txt`, and this guide. No system Java or administrator account is required. Launchers
always select the bundled runtime.

Every package carries `THIRD-PARTY-NOTICES.txt`: the license, source address and license
text of each library in it. Native packages add those of the GraalVM and OpenJDK runtime
inside the executable. In the macOS app the license files are in `Contents/Resources`.
The build fails when a library is missing from `gradle/third-party/components.txt`.

These are per-user portable installations. Tagged releases use the GitHub-hosted
Ubuntu 24.04, macOS 15 (Apple Silicon) and Windows Server 2025 images.
Do not copy an installed runtime between platforms.

The relay ships separately, because the host that relays for two devices has no reason
to hold a client. `syncr-relay-VERSION-OS-ARCH.tar.gz` and its SHA-256 manifest carry the
relay, the same pinned Temurin runtime, a system-service installer, a systemd unit, the
annotated `relay.conf.example`, and the operator guide. It installs as root into
`/opt/syncr-relay` with versioned directories and the same rollback shape as the client.
[RELAY-OPERATOR.md](RELAY-OPERATOR.md) is the deployment, upgrade and rollback
procedure. The relay is closed source and built apart, so the **Release** workflow does
not include it: its archive joins the release afterwards.

## Homebrew setup

On an Apple Silicon Mac:

```sh
brew tap fg1nc/syncr https://github.com/fg1nc/syncr
```

This needs no GitHub account. Until the repository is public, neither the tap nor the
downloads work anonymously: take the archive with `gh release download` instead.

Choose the command or the menu bar app below. On Homebrew versions that require
trust for third-party taps, review the recipe and trust just the package you want
with `brew trust --formula fg1nc/syncr/syncr` or
`brew trust --cask fg1nc/syncr/syncr-app`.

Homebrew checks the SHA-256 of each download before installing. If a new version is
missing, run `brew update`.

## Homebrew (macOS native CLI)

macOS users can install a GraalVM native `syncr` that does not need Java, Gradle or a
source checkout. Homebrew ships Apple Silicon (arm64) only. Intel Macs use the jlink ZIP
below.

```sh
brew install syncr
syncr --version    # reports "[native]"
```

`brew upgrade syncr` replaces the executable and leaves configuration, credentials,
repositories and synchronized files in place. A running daemon
[restarts as the new version](#what-happens-to-a-running-daemon). After upgrading from 0.4.1 or
earlier, run `syncr daemon update` once: those daemons do not notice an upgrade.

Run `syncr daemon stop`, and `syncr daemon uninstall` if you use the login service, before
`brew uninstall syncr`. A daemon left running closes by itself ten minutes after its program is gone.
Uninstalling removes only the package; user files stay. After uninstall, `~/.config/syncr`, `~/.local/share/syncr`
and folder `.syncr` directories are untouched.

## Homebrew (macOS menu bar app)

After [setting up the tap](#homebrew-setup), install the
**cask** to put the menu bar app in `/Applications`.
Its token is `syncr-app`, because one tap carrying a formula and a cask both called
`syncr` would make `brew install syncr` ambiguous.

```sh
brew install --cask syncr-app
```

The app carries the same native `syncr` inside it, so the cask alone is a complete
installation — opening the app starts the daemon, and on a machine with no syncr of its
own it links `~/.local/bin/syncr` to the copy in the bundle. Installing both the formula
and the cask is fine: the app sees the formula's command and leaves it alone.

macOS 13 or newer, Apple Silicon only. Quitting the icon leaves the daemon running.
Homebrew applies its normal quarantine checks. Check the release notes for
Apple notarization before opening the app. A successful download does not
guarantee that macOS will launch an unnotarized build.

To upgrade, run:

```sh
brew upgrade --cask syncr-app
```

Homebrew quits the icon, installs the new app and opens it again if it was open. The daemon
[restarts as the new version](#what-happens-to-a-running-daemon). Homebrew does this since 5.1.12.
Earlier versions replace the app under the open icon: quit the icon and open Syncr again.
`brew upgrade --no-quit` does the same on purpose.

**Once, from 0.4.1 or earlier:** those versions are called `SyncrMenuBar.app` and do not close on
upgrade. After `brew upgrade --cask syncr-app`, choose **Quit menu bar icon** in the old icon and open
Syncr from Applications. It restarts the daemon as the new version and
[takes over the login choice and the command link](#from-syncrmenubarapp-to-syncrapp).

For removal, first turn off login and remove the app's own command link from its menu.
Stop syncing, quit the icon and run `brew uninstall --cask syncr-app`. User files stay in place.

## What happens to a running daemon

On macOS, the daemon of the native app or command follows the program that started it:

1. The daemon notices within about ten seconds that another version stands at its path, and checks
   that it runs. Opening the app checks at once.
2. The daemon stops as `syncr daemon stop` does: it closes its folders itself and is never killed.
   A transfer in progress continues after the restart. A slow stop is waited for, up to ten minutes.
3. The new version starts with the same options. A daemon run by the login service is started again
   by launchd.

What you stopped or paused stays that way. A paused folder stays paused. If you stopped Syncr, the
first launch of a new version of the app leaves it stopped.

These daemons keep running the earlier version, and `syncr status` and the menu say so:

- one started in a terminal with `syncr daemon run`, because it may hold a passphrase you typed there:
  stop it and run it again;
- one that belongs to a launchd job of your own.

The app and the command each update only their own daemon. When the app shows a daemon that the Homebrew
command started, that daemon changes with `brew upgrade syncr`.

If the new version does not start, `syncr status` and the menu give the reason. `syncr daemon update`
asks for the restart by hand and does nothing when there is nothing to change. A new app that macOS has
yet to let you open is not started by the daemon. Open the app to approve it.

On other systems and with the portable packages, stop the daemon before you upgrade.

## Windows app (native)

`syncr-VERSION-windows-x86_64-app.zip` holds one folder, `Syncr`, with two programs and no
Java: `SyncrTray.exe`, the icon near the clock, and `syncr.exe`, the native command, daemon
and web page. Extract the folder where it can stay, for example `%LOCALAPPDATA%\Programs`,
and open `SyncrTray.exe`. It starts the daemon. Windows 10 or 11, x86-64.

- **Start when I sign in** registers a task for the current user, under the name the
  portable package uses, so that only one of the two starts.
- **Use the syncr command in a terminal** adds the folder to the user's PATH, or removes it.
- **Quit the icon** leaves the daemon running. **Stop Syncr** stops it.

To update, follow the ZIP procedure below. To remove the app,
first choose **Start when I sign in → No** and turn the terminal command off.
Choose **Stop Syncr**, then **Quit the icon**, and delete the app folder.
User files stay in place. The default build is unsigned and SmartScreen may warn on first use.

Build it on Windows with the C++ build tools of Visual Studio 2022 and `GRAALVM_HOME` set to
GraalVM 25. The archive and its checksum are written to `windows/SyncrTray/build`:

```powershell
.\gradlew.bat appReleaseArchive
python tools\windows_app_smoke.py windows\SyncrTray\build\syncr-VERSION-windows-x86_64-app.zip
```

## Native app ZIPs on macOS and Windows

To build the Mac client locally, set `JAVA_HOME` and `GRAALVM_HOME` as described in
[Build and release](#build-and-release). Stop the running app and daemon before rebuilding.
From the checkout run:

```sh
./gradlew :syncr-cli:appReleaseArchive
open macos/SyncrMenuBar/build/Syncr.app
```

This runs a local build. For an installation independent of the checkout, move the app
into `~/Applications` before first launch. If a command already points into the checkout,
remove that link from the old app's **Command line tool** menu before switching copies.
See [native code signatures](#native-code-signatures) for Developer ID builds.

For a first install, verify the archive, extract it and move the entire `Syncr.app`
or `Syncr` folder into its final location before opening it. Keep the profile, managed
folders and repository outside this location. Homebrew users should use the cask commands above.

1. Back up your data as described in [Data locations and upgrades](#data-locations-and-upgrades).
   Quit the icon. On Windows, stop syncing too and check `syncr status --all` for a stopped daemon.
   On a Mac the daemon can stay on: it restarts as the new version.
2. Extract the verified ZIP to a separate directory on the same volume. Rename the existing
   application or folder to keep a backup. Move the replacement into the original path so
   the command, login entry and shortcuts keep working. Avoid merging two sets of files.
3. Reopen the app. Check `syncr status --all` and run `syncr verify --full` inside a managed
   folder. Keep the previous application until verification succeeds.
4. If the replacement is interrupted, put the intact previous app back at the original path.
   To roll back after opening the new app, stop it first and check [schema compatibility](#supported-compatibility).
   Restore only the application. Never overwrite the live profile or folder metadata with an older copy.

To remove a manually installed Mac app, disable login, remove its own command link via the menu,
stop syncing, quit the icon and delete the app. The Windows removal steps are above.

Run `python3 tools/native_upgrade_smoke.py NEW.zip --previous OLD.zip` on the target OS
(`python` on Windows). This exercises both apps' native CLIs in a disposable profile,
including a daemon restart, publication and full verification at each stage. It checks
data preservation after removal. Without `--previous` it tests reinstalling the same build.
The **distributions** workflow's `desktopCheck=native` option builds a separate 0.0.0 test
package from the same sources on each OS. It exercises switching binaries and never publishes
the test package. Compatibility with a historical release requires its actual archive.

### From SyncrMenuBar.app to Syncr.app

Versions up to 0.4.1 are called `SyncrMenuBar.app`. Copying `Syncr.app` from a disk image or a
ZIP leaves the old app beside it, and running both shows two icons for the same daemon:

1. Choose **Quit menu bar icon** in the old app.
2. Copy `Syncr.app` into the same folder and move `SyncrMenuBar.app` out of it.
3. Open `Syncr.app`. It restarts the daemon of the old app as the new version. It points the **Start at login** choice and the `~/.local/bin/syncr` link of the
   old app at itself. It does this only when the old app was in the same folder and is no longer there.

Folders, settings and the bundle identifier do not change. macOS can ask again to allow notifications.
To go back to the old app, turn off login and remove the command link from the menu of `Syncr.app`, quit
it, move the old app back and set both again from its menu.

## Development launchers

```sh
devbin="$HOME/.local/syncr-dev/bin"
./gradlew devInstall -PbinDir="$devbin"
export PATH="$devbin:$PATH"
syncr --version
./gradlew devInstall -PbinDir="$devbin" -Pnative   # GraalVM 25 with native-image
./gradlew devUninstall -PbinDir="$devbin"
```

`syncr --version` and `syncr-relay --version` print the version on the first line, the only
one scripts should read. A banner follows with the build, the runtime (JVM or native image)
and the system. The build is the time and id of the commit, with `-dirty` when tracked files
were changed, rather than the clock: the same commit must give the same archives.

The default is `~/.local/bin`. Both tasks accept the same `-PbinDir`. macOS and Linux
use symlinks into this checkout, Windows uses forwarding `.cmd` files. Use Java 25
for the JVM scripts. Set `GRAALVM_HOME` for `-Pnative` to point `syncr` at the native
image. Omit the flag or use `-Pnative=false` to
switch back. Rerun after changing code, cleaning the build or switching worktrees.
An unrelated file or symlink blocks installation.
Uninstall removes only the development launcher. These commands leave shell profiles,
services, configuration and synchronized data alone.

## Build and release

For local packages, point `JAVA_HOME` at Temurin 25.0.5.1+2. On Apple Silicon also
set `GRAALVM_HOME` to GraalVM 25 and install Swift and the macOS command line tools.

```sh
./gradlew assembleRelease -PreleaseJdk="$JAVA_HOME"
ls build/releases
```

The task refreshes `build/releases/` with the current version and its checksums.
It builds the portable ZIP and SBOM on every host. Apple Silicon also builds the
native CLI and the menu bar ZIP around the same image, with an ad-hoc signature
for local use. On Windows the native app is a separate task, `appReleaseArchive`,
because it needs GraalVM. Individual packaging and persistent install tasks remain available.

### Day, night and release

| When | What runs | Where |
| --- | --- | --- |
| Pull request | **build** on Linux | GitHub-hosted Ubuntu 24.04 |
| Merge queue | **build** on Linux, which only compiles the code and the tests | Same as pull requests |
| Push to `main` | **build** on Linux. On `main`, of several waiting merges only the last one is built | Same as pull requests |
| Every night, on `main` | **Nightly**: **build** on the three systems, reproducible archives, **distributions** | GitHub-hosted |
| Tag `vX.Y.Z` | **Release** | GitHub-hosted by default, self-hosted only for configured Windows signing |

Maintainers can start the nightly checks with `gh workflow run nightly.yml --ref main`.
A failed run opens or updates an issue labelled `nightly`.

The merge queue does not run the tests: they passed on the pull request and run again on `main` after
the merge. Two pull requests that compile together but break each other therefore show up on `main`.

A pull request that changes only `README.md`, `ROADMAP.md`, `CONTRIBUTING.md`, `CLAUDE.md` or Markdown
files under `docs/` skips Gradle and the tool tests, on the pull request and in the merge queue. The
document checks (cost model, RFC 2119 keywords) still run. Any other file in the change brings
back the full build, and `main` always gets it. The rule is in `tools/docs_only.py`.

### Choosing runners

Public pull requests, merge queue checks and builds on `main` use GitHub-hosted runners.
See [CI trust boundaries](CI-TRUST.md) for permission and signing requirements.

For **all seven archives** from one revision, run the **distributions** workflow
manually with `publish` enabled. This keeps the three platform ZIPs,
native macOS CLI, macOS DMG and app ZIP, and Windows app as workflow artifacts for three days. It does
not create a tag or GitHub Release.

```sh
gh workflow run distributions.yml --ref main -f publish=true
```

The `publish` input controls artifact retention independently
of `hosted`. Manual runs never publish a release. The **Release** workflow on a
`v*` tag uses GitHub-hosted machines for packaging, provider checks and publication.
[Configured native signing](#signing-tagged-releases) uses disposable GitHub Macs and a dedicated Windows signing machine.

### Publishing a version

Run from a clean `main` at the current `origin/main` commit. The command pushes one
tag to start **Release**. GitHub Actions builds and publishes the binaries. The release
has the same visibility as the repository.

```sh
./release --dry-run          # preview without changing Git or starting CI
./release --wait             # first release uses VERSION, then defaults to patch
```

For a specific bump use `./release patch`, `./release minor`, `./release major` or
`./release 1.2.3`. Both `./relase` and `script/release.sh` accept the same arguments.
Without `--wait` the command returns once the tag has been pushed. With `--wait`, sign
in with GitHub CLI first. It follows the run for this tag and commit, reports failures
and prints the release URL on success. If a run fails, inspect or rerun that workflow
on GitHub. An existing tag cannot be reused by the script.

Bumps start from the highest stable tag on origin, or the current VERSION before the first
tag. With no version argument, an unreleased VERSION takes precedence. If the requested
version matches main, the tag points to that commit. Otherwise the script prepares a
child commit for the tag only, with VERSION and both Homebrew recipes set to the target.
It leaves the checkout, index and remote main unchanged.

Publication requires the [provider gate](PROVIDER-RELEASE.md#release-workflow) and package
checks. The workflow verifies the manifests, signs them with Sigstore and uploads the
binaries, manifests, signature bundles, SBOMs and Homebrew recipes to GitHub Releases.
With [Mac signing enabled](#signing-tagged-releases), the DMG is separately signed and
notarized after the app ZIP. The Homebrew cask installs the ZIP.

After publication, the workflow proposes VERSION and both checksums together on a branch.
If the repository disallows automated PR creation, follow the link in the Actions summary
to open the PR. Review and merge it before updating the tap.

Evidence: `python3 -m unittest tools/test_homebrew_formula.py tools/test_homebrew_cask.py`,
`python3 tools/native_smoke.py syncr-VERSION-macos-ARCH-native.tar.gz` and
`python3 tools/app_smoke.py syncr-VERSION-macos-ARCH-app.zip` on each
architecture. The smoke runs `--help`/`--version`, then `init`/`sync`/`verify` against a
temporary filesystem backend with `JAVA_HOME` pointing at a missing directory, and finally
asks the image to build an SSH client at all. That last leg needs no server: a connection
refused by a closed port has already proved the reachability metadata is there, and a run
that dies before the socket has proved it is not. It exists because a backend that could
not open a connection in the native image shipped once already, unnoticed because
this smoke only ever asked for `--backend filesystem`.

### Publishing the libraries

The release also carries the [libraries](LIBRARY.md): a JAR and a `.module` file for each module
whose build file applies `syncr.library`. One signed manifest, `syncr-VERSION-libraries.sha256`,
covers them all. To build them and run the example against them:

```sh
./gradlew stageLibraries                         # build/libraries
./gradlew -p examples/library run -Pstaged
```

## Verify before installing

Download the archive, matching `.sbom.cdx.json`, `.zip.sha256`, and
`.zip.sha256.sigstore.json` from the same release tag. Authenticate the manifest with
[Cosign](https://docs.sigstore.dev/cosign/signing/signing_with_blobs/) 3.1.3 or a compatible
version, substituting the exact tag and platform:

```sh
cosign verify-blob \
  --bundle syncr-0.1.0-linux-x86_64.zip.sha256.sigstore.json \
  --certificate-identity 'https://github.com/fg1nc/syncr/.github/workflows/release.yml@refs/tags/v0.1.0' \
  --certificate-oidc-issuer 'https://token.actions.githubusercontent.com' \
  syncr-0.1.0-linux-x86_64.zip.sha256
sha256sum --check syncr-0.1.0-linux-x86_64.zip.sha256
```

On macOS use `shasum -a 256 --check` for the last command. In PowerShell run the same
`cosign verify-blob` command on one line, then verify both entries:

```powershell
Get-Content .\syncr-0.1.0-windows-x86_64.zip.sha256 | ForEach-Object {
    $expected, $file = $_ -split '  ', 2
    if ((Get-FileHash -Algorithm SHA256 -LiteralPath $file).Hash.ToLowerInvariant() -ne $expected) {
        throw "Checksum mismatch: $file"
    }
}
```

Stop on any error. Checksum comparison alone does not authenticate a download. The expected
certificate identity names the **exact tag**, never a wildcard matching other branches or
forks. The [Sigstore bundle](https://docs.sigstore.dev/quickstart/quickstart-ci/) includes
signature, certificate and transparency evidence; the repo stores no long-lived signing
secret.

### Native code signatures

Sigstore verifies the release manifest. Check native signatures separately. The default CI
build uses ad-hoc signing on Mac and unsigned executables on Windows. Do not assume a download
will be accepted by Gatekeeper or SmartScreen.

- On a Mac with a Developer ID Application identity, run
  `./gradlew :syncr-cli:appReleaseArchive -Psyncr.macSigning=developer-id`.
  Set `SYNCR_SIGN_IDENTITY` to choose among identities. Both the CLI and the bundle are
  signed with a secure timestamp. For distribution, set `SYNCR_NOTARY_PROFILE` to a
  [notarytool keychain profile](../macos/SyncrMenuBar/README.md#packaging-and-setup)
  and use `-Psyncr.macSigning=notarize`. The build requires Apple acceptance, a validated stapled ticket
  and a successful Gatekeeper assessment. Check the extracted bundle with
  `codesign --verify --deep --strict Syncr.app` and `xcrun stapler validate Syncr.app`.
- On Windows install the SDK Signing Tools. Set `SYNCR_WINDOWS_CERT_THUMBPRINT` to the
  40 hexadecimal digits of the code signing certificate in the current user's Personal
  store and `SYNCR_WINDOWS_TIMESTAMP_URL` to your provider's RFC 3161 endpoint. Run
  `.\gradlew.bat :syncr-cli:appReleaseArchive`. SignTool signs both executables with SHA-256
  and verifies their signatures and timestamps before packaging. In a developer shell run
  `signtool verify /pa /all /tw Syncr\syncr.exe Syncr\SyncrTray.exe` after extraction.
  A partial configuration or a failed signing step stops the build.

### Signing tagged releases

Configure each platform independently. A tag push uses the settings below from the
repository's **Actions variables**. Local environment variables configure only local builds.
Protect main and release tags. Limit tag creation and Actions administration to
trusted maintainers. Windows signing uses the Windows runner account. Apple
signing and notarization use a fresh GitHub-hosted macOS 15 machine and a
temporary keychain. No machine of ours or interactive login is required for signing.

| Repository variables | Runner and checks |
| --- | --- |
| `SYNCR_APPLE_SIGNING=true` | Selects hosted Apple signing. A nonempty legacy `SYNCR_NOTARY_PROFILE` also requires hosted signing to prevent silent downgrade. Neither setting supplies credentials. |
| `SYNCR_WINDOWS_CERT_THUMBPRINT` and `SYNCR_WINDOWS_TIMESTAMP_URL` | Self-hosted Windows. Use a public timestamp URL without embedded credentials. Check the user store of the runner account, which may differ from your desktop account. The build verifies the signer and timestamp on both extracted programs. |

Run `gh workflow run distributions.yml --ref main -f desktopCheck=preflight` to check whether
the Windows runner account has a current code signing certificate with a private key.
This diagnostic does not sign anything or establish certificate trust.

With neither platform configured, both app jobs keep their default signing modes.
A partial Windows configuration or a failed signing check stops the configured release.
Release notes report the outcome for each app. The standalone CLI and portable packages
remain separate. Ordinary CI and manual distribution checks never request release signing.
The separate [Apple rehearsal](#apple-rehearsal) requires
an explicit submission from main and publishes no release.

[Microsoft's SmartScreen guidance](https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/smartscreen-reputation)
explains why a new signed download can still trigger a warning. Keep a consistent publisher
identity across releases and distribute the verified files unchanged. Verify the publisher
and checksum before use. Stop if the expected signer is missing or different.

### Apple rehearsal

A repository administrator sets up the **apple-signing** GitHub environment
once. Permit only the branch `main` and tags matching `v*`. These tags can
access signing secrets automatically. Protect who can create or update them.
The workflow checks that the tag matches VERSION and that the revision is on
main, or is exactly the version commit that `./release` makes from main.

1. In Keychain Access, under My Certificates, select the **Developer ID
   Application** identity with its private key. Export as an encrypted .p12
   outside the checkout. If export is unavailable, obtain an exportable
   signing identity through the Apple Developer account.
2. In App Store Connect, under Users and Access → Integrations → App Store
   Connect API, create a team key with notarization access. Keep the .p8 file,
   Key ID and Issuer ID private. Store both files in secure storage.
3. Review the [configuration helper](../tools/configure_apple_signing.py).
   From a private terminal with GitHub CLI authenticated as an administrator,
   run the first command below. It checks the environment restrictions before
   setting or replacing its five secrets and enabling automatic signing.
   Omit both file options to configure and verify the environment alone.

```sh
python3 tools/configure_apple_signing.py --p12 /private/DeveloperID.p12 --p8 /private/AuthKey.p8
gh workflow run apple-readiness.yml --ref main -f submit=true
```

The two base64 file secrets are `APPLE_CERTIFICATE_P12_BASE64` and
`APPLE_API_KEY_P8_BASE64`. The remaining secrets are
`APPLE_CERTIFICATE_PASSWORD`, `APPLE_API_KEY_ID` and `APPLE_API_ISSUER_ID`.
Keep these in the protected environment only. The signing step restores the
keychain search list and removes the temporary keychain on exit. Never attach
credentials or the keychain to a workflow artifact.

The workflow signs the app and DMG on the Mac, submits both to Apple,
staples their tickets and keeps the candidate in Actions for one day.
Separate hosted Macs verify Gatekeeper and the installed app, then exercise
login jobs and removal. The cask test uses a local tap and the candidate ZIP
in place of the private release URL. It leaves the production tap unchanged.
Record real download and Finder behavior separately after publication.

## Install and run

Extract the verified ZIP, preserving Unix executable bits (for example with `unzip`):

```sh
sh ./syncr-0.1.0/install.sh
export PATH="$HOME/.local/share/syncr/bin:$PATH"
syncr --version
syncr daemon start
syncr status
syncr daemon stop
```

On Windows:

```powershell
Expand-Archive .\syncr-0.1.0-windows-x86_64.zip -DestinationPath .\extracted
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\extracted\syncr-0.1.0\install.ps1 -AddToPath
$env:Path = "$env:LOCALAPPDATA\syncr\bin;$env:Path"
syncr --version
syncr daemon start
syncr status
syncr daemon stop
```

Default install locations are `~/.local/share/syncr` and `%LOCALAPPDATA%\syncr`.
Override with `--home <directory>` / `-HomeDirectory <directory>`, or `SYNCR_HOME`.
The default Unix install also places a launcher in `~/.local/bin` when no existing command occupies it. Include that directory in your shell PATH. On Windows, `-AddToPath` appends the installation bin directory to the user PATH once. Open a new terminal to pick up the change. Omit the switch for manual PATH setup. The installer stages and validates
the runtime before switching `current-version` to a new `versions/VERSION/` directory.
It retains old versions, refuses to overwrite a version or update a running daemon, and
does not register a service or start syncing automatically.

Before an upgrade or rollback, the installer checks the daemon for the current
shell and the configuration recorded by the login service. Stop both if they
are different. An unrelated or incomplete Syncr folder in the caller's working
directory does not affect the service check.

### Desktop and login choices

The Windows default install adds a Start menu shortcut. Linux installs an application entry. You can also launch `syncr tray`. On macOS use the native menu bar app. The [native Windows app](#windows-app-native) brings its own icon. The portable Windows and Linux tray depends on the desktop session supporting Java SystemTray. When unavailable, manually opening the launcher opens the web UI instead. Headless systems can use the service alone.

```sh
syncr daemon login             # show the registered mode
syncr daemon login background  # daemon at next login
syncr daemon login desktop     # daemon and icon
syncr daemon login off         # disable future startup
```

These choices also appear under **Settings → Start when I sign in** in the local web UI. The native Mac executable uses a LaunchAgent. Installed JVM packages use their service helper. The Mac JVM package supports background startup, with desktop startup available through the native app. Development classpaths and uninstalled ZIPs cannot register a stable login command.

### Login service

On macOS, the command installs it for itself, which is the route for a Homebrew
install or the menu bar app — neither ships `service.sh`:

```sh
syncr daemon install          # start at every login
syncr daemon install --now    # and start it straight away
syncr daemon install --print  # show the definition, install nothing
syncr daemon uninstall        # stop starting at login; data untouched
```

It writes `~/Library/LaunchAgents/io.fginc.syncr.plist` under the same label
`service.sh` uses, so a machine never ends up with two definitions of one service, and
refuses to replace an existing one without `--force`. The configuration directory is
written into the definition rather than left to the environment: a launchd job inherits no
login shell, so an `XDG_CONFIG_HOME` exported by a shell profile would not reach it.

A crash is restarted; `syncr daemon stop` is not, so a deliberate stop stays stopped.
The definition names the command as you ran it. For a Homebrew install that is the link in Homebrew's
`bin` directory, which stays valid across `brew upgrade` and `brew cleanup`.
Startup output that precedes the daemon's own log goes to `<config>/launchd.log`.

This needs a single executable to name, so it works for the native binary and refuses for
the jlink launcher, which is a shell script in front of `java` — that install has
`service.sh` below. On Linux and Windows, `daemon login` uses the packaged helpers.

After registering roots and passphrase-file references with `init`, `connect` or `daemon add`,
run the helper **in the install directory**:

```sh
~/.local/share/syncr/service.sh install
~/.local/share/syncr/service.sh start
~/.local/share/syncr/service.sh status
~/.local/share/syncr/service.sh stop
```

On Windows, after verifying the package, use
`powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$env:LOCALAPPDATA\syncr\service.ps1" install`,
substituting the action. The execution-policy exception applies to that process only; the
scripts are covered by the archive signature, not Authenticode.
Linux uses a systemd user unit, macOS a launchd LaunchAgent, and Windows an interactive-user
scheduled task. Startup is at user login; Linux requires a systemd user session and Windows
requires the user to be logged in. No machine-wide service or elevation is configured.
`uninstall` removes login startup, retaining software and data. `render` writes a definition
without registering it.

Service mode runs `daemon run --no-prompt`, with the ordinary protected registry and loopback
UI. Roots without passphrase-file references remain unopened with a status explanation.
Secret values never appear in service definitions. Use `--config <directory>` (PowerShell
`-ConfigDirectory`) during service installation for a custom registry; for interactive
packaged commands set `SYNCR_CONFIG` to the same directory.

Service output is in `<install>/logs/daemon.log`; a manually detached daemon writes
`<config>/daemon.log`.

## Data locations and upgrades

| Data | Location | Upgrade rule |
| --- | --- | --- |
| Binaries and runtime | Install directory, `versions/VERSION/` | Stage, validate, switch selector. Never store user data here. |
| Registry, daemon control, UI secrets | `SYNCR_CONFIG` when set, else `$XDG_CONFIG_HOME/syncr` or `~/.config/syncr`; `%APPDATA%\syncr` on Windows | Retained in place. |
| Config, H2 state, incarnation marker, spool, recovery data | `<managed-folder>/.syncr/` | Retained and checked before use; schema upgrade follows preflight. |
| Passphrase/provider files | Registered paths or protected configuration `secrets/` | Retained, absent from packages and SBOMs. |
| Encrypted repository | Configured backend/namespace | Binary updates do not migrate the remote format. |

1. Quit the tray or menu bar icon. Stop the service with its helper, or stop the manually started daemon. Stop foreground
   `sync --watch` processes too, and quiesce applications for a consistent backup.
2. Back up managed files, complete `.syncr` state, registry and separately protected credentials
   offline. Keep recovery kits and passphrases independently.
3. Verify/extract the next release and run its installer with the **same install location**.
   Set the same `SYNCR_CONFIG` override if applicable.
4. Restart, inspect `syncr status`, and run
   `syncr verify --folder <folder> --passphrase-file <file>`.

There is no automatic move between data directories. Relocation requires stopping clients,
copying complete directories offline with permissions intact, and updating registry paths
before restart. Do not copy only `state.mv.db` or retain stale secret-file paths.
The development `installSyncrJvm` task is separate; use a fresh release install location when
transitioning from it, preserving the existing external registry and managed folders.

### Assisted portable upgrade

Run the assistant **from your existing trusted installation** or a trusted source
checkout. Never run update tools from an unverified download. Use native Python 3.9+
(`py -3` on Windows), GitHub CLI with read access to the release, and Cosign 3.1.3
on a trusted PATH. Keep the installation's usual `SYNCR_CONFIG` setting. Pass the
existing install directory containing `current-version`, not a managed folder.
From the installed `versions/<current>` directory or checkout root:

```sh
python3 tools/upgrade.py --home "$HOME/.local/share/syncr"
python3 tools/upgrade.py --home "$HOME/.local/share/syncr" --install
```

```powershell
py -3 tools/upgrade.py --home "$env:LOCALAPPDATA\syncr"
py -3 tools/upgrade.py --home "$env:LOCALAPPDATA\syncr" --install
```

The first command only previews. Both runs fetch the latest stable GitHub release for
this host, require the exact tag's workflow identity and issuer, and check the archive,
checksums, SBOM, runtime and version in temporary storage. Review the unsigned release
notes separately from the verified compatibility changes. The comparison uses the
installed and candidate guides. It does not open or assess your individual databases.
A missing guide or compatibility section requires manual review.

Stop clients and finish the offline backups above before typing the exact confirmation
shown by `--install`. A failed download or signature check never starts the installer.
The installer retains the previous binary. Inspect the selector after an interrupted
activation. On restart, check `syncr status`, then run `syncr sync --folder <folder>`
and `syncr verify --folder <folder>` with your usual credentials for each registration.
If migration fails, stop and follow the recovery limits below.

Only stable X.Y.Z portable ZIP installations on the three platforms above are supported.
Use the separate native app, Homebrew or relay procedure for those installations.

### Supported compatibility

- Root configs, registries and incarnation markers without `formatVersion` are legacy **0**.
  Readers accept **0 and 1**; writers record **1**. Reads do not rewrite legacy files.
- Schema **11** gives each folder the key that signs its history. A folder set up by 0.1.2 or
  earlier (schemas **1–10**) has no such key and its repository uses format 1, so it cannot be
  upgraded: syncr refuses to open it and changes nothing. To set it up again, stop syncr, move
  the `.syncr` directory out of the folder and run `syncr init` to create a new repository; the
  files stay where they are. Then write a kit with `syncr repo kit --into <file>`. On each other
  device, move `.syncr` out as well and join with `syncr repo rebuild <folder> --kit <file>`,
  which adopts the files already there. The old repository keeps the earlier versions, which
  only the old release can read.
- Later schema changes keep a pre-migration backup in **H2 2.5.250 or 2.6.260**, taken
  before schema-changing SQL at `.syncr/migration-backup-vN-to-vM-<random>/`: `state.zip`
  contains H2 state, with copies of the available incarnation marker and root configuration
  beside it. It is not a complete backup of the root, spool, epoch anchors or credentials.
  Schema 5 adds independent retained object/root/dependency catalogs;
  existing backend roots do not populate them or change their publication boundary.
  Schemas 6 and 7 add peer discovery cursors, receipts, application observations and durable
  dependency work. Schemas 8–10 add a backend delivery watermark, local filename
  collision tracking and directory indexes. Peer replication keeps the peer major version and requires format 2 on both sides.
  Arbitrary development commits, other
  H2 file versions and hand-modified migration histories are not promised compatible.
- Unknown, malformed or newer local formats and future database schemas are rejected before
  changing the guarded state, including permission changes and H2 write opens. Tests snapshot
  bytes, timestamps and permissions. H2 DDL is not transactional.
- The encrypted remote format is version 2. Format 1 is not read. This is not a stable-v1 compatibility promise.

### Rollback and interrupted upgrades

While stopped, rerun an extracted installer's `--rollback VERSION` (PowerShell `-Rollback`)
with the same install location to select an already installed binary. This switches software;
**it does not downgrade data**. The older binary must understand the current local formats
and schema. Pre-SYN-030 development builds lack refusal fences and are not supported rollback
targets after a future incompatible migration.

Never restore an old database together with an old incarnation marker and resume syncing:
it can reuse a published actor sequence. Preserve the live sequence floor and follow
[rebuild/recovery](../README.md#recovery), using a fresh incarnation if continuity is unproved.
Migration backups are recovery input, not an automatic rollback command. After failed or
interrupted DDL preserve the failed state for diagnosis; do not blindly replay migrations.
After an interrupted installation, inspect any `.install-lock` or staging directory only
after confirming no installer is active; the prior selected version remains available.

## Build and release evidence

```sh
./gradlew :syncr-cli:releaseChecksums -PreleaseJdk=/absolute/path/to/temurin-25.0.5.1+2
python3 -m unittest discover -s tools -p 'test_upgrade.py'
./gradlew :syncr-state-h2:test --tests '*StateStoreTest'
python3 tools/verify_distribution.py syncr-cli/build/releases/syncr-0.1.0-OS-ARCH.zip
python3 tools/distribution_smoke.py syncr-cli/build/releases/syncr-0.1.0-OS-ARCH.zip
```

Archive order/timestamps are deterministic; reproduction requires identical source, exact
JDK and host platform. Different platforms differ. Signing-time evidence makes Sigstore
bundles non-reproducible. `releaseJdkVersion` overrides are for development experiments,
not evidence for the pinned release.

Run these checks per platform. The Python tests simulate GitHub and Cosign responses,
including interrupted transfers and signature refusal. StateStoreTest forces an H2
index conflict after the first DDL statement of a migration and inspects the pre-DDL backup.
The smoke uses temporary install/config/root directories (including spaces), an unusable
system-Java setting, a real filesystem repository and persisted synced content. It exercises
daemon start/stop, update refusal while running, and state retention across assisted activation,
post-upgrade sync, verification and binary rollback.
Without `--previous <archive>` it uses the same payload under a fixture version to test
installer mechanics, not a prior released binary. Numbered-schema and legacy-format fixtures
provide separate compatibility evidence. Supply a supported prior release via `--previous`
when promoting subsequent betas.

`distributions.yml` runs every night on `main` and retains the reports of a failure. Native service
definitions and manager interactions have isolated tests; real login/reboot and OS trust
prompts still require platform release review. A **vX.Y.Z** tag matching `VERSION` runs
the Release workflow: it reuses those package jobs, signs checksums, publishes the GitHub
Release, and opens a Homebrew checksum PR. Ordinary PRs create no tags or releases.
