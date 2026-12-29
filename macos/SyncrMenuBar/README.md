# Syncr for macOS

Syncr in the menu bar: open it and your folders sync, the icon says what each
one is doing, and the menu drives the common actions without opening a browser.
The app carries syncr itself, so it is the whole installation.

```sh
brew install --cask syncr-app          # from the fg1nc/syncr tap
```

Or build it:

```sh
./build-app.sh                 # writes build/Syncr.app, syncr inside it
./build-app.sh release --archive   # also the release zip and its checksum
open build/Syncr.app
```

macOS 13 or newer. The app carries the GraalVM native `syncr`, so installing
the app installs syncr: nothing else to download, and no JVM to find.

Building the app needs a Swift 5.9 toolchain, which the Command Line Tools
provide; there is no Xcode project to keep in step. Building the bundled binary
needs a GraalVM JDK with `native-image`. Without one, `./build-app.sh --no-cli`
skips it and the app falls back to a syncr already on the machine — enough to
develop against, and much faster.

The bundle is `Syncr.app`. Its executable, the Swift package and this folder are called
`SyncrMenuBar`: the bundle also holds the `syncr` command, and an executable called `Syncr`
would be the same file on a case-insensitive volume.

## What happens when you open it

1. **A daemon is already running** — nothing is started. The icon simply
   reports what that daemon is doing. One exception: a daemon that this app
   started as another version [restarts as the installed one](../../docs/DISTRIBUTION.md#what-happens-to-a-running-daemon).
2. **No daemon** — one is started, with the syncr inside the app.
3. **No syncr command on this machine either** — `~/.local/bin/syncr` is linked
   to the one inside the app first, so the `syncr …` lines throughout the
   documentation work in a terminal.

A machine that already has a syncr keeps it. An install from Homebrew or from
the repository's Gradle tasks is somebody's choice, and a menu bar icon
replacing it silently would be a poor surprise; the menu says so instead and
leaves it alone.

**Stop Syncr** stays stopped: nothing restarts it until you ask, or until the
app is opened again. The first launch after an upgrade does not count, because
Homebrew reopens the app by itself.

**Quit menu bar icon** removes only the icon. The daemon keeps syncing, including when you started it from the terminal. **Stop Syncr** stops synchronization. Choose **Start at login** to select Off, Background only, or Background and icon. The local web interface has the same setting.

## What it is, and what it is not

Beyond starting and stopping the daemon, it is a **client** of it. It holds no
passphrase, opens no repository and keeps no sync state of its own. With a web
listener it reads the dashboard status and sends folder actions over HTTP.
With the listener disabled it checks the daemon through the bundled CLI.
It selects one transport before submitting an action and never resends it
automatically after a failure.

## The menu

| Entry | What it does |
| --- | --- |
| The first line | the worst state across every folder, which is what the icon shows |
| A line per folder | its state, with the full path inside |
| Sync now / Pause / Resume / Repair | `POST /api/roots/{sync,pause,resume,repair}` for that folder |
| Reveal in Finder | opens the folder |
| *name* — not opened | a registered folder the daemon could not open, with its reason |
| Settle N conflicts… | opens the UI, which is where conflicts are resolved |
| Open Syncr | a fresh one-use link obtained through `syncr ui` |
| Start Syncr / Stop Syncr | `daemon start` and `daemon stop`, with the bundled binary |
| Quit menu bar icon | exits while sync continues |
| Start at login | selects the behavior at the next sign-in |
| Command line tool | links or unlinks `~/.local/bin/syncr`, and says what it did |

The icon is two identical folders, one turned over. It is a template image, so macOS tints it for
light and dark menu bars. A badge gives the state by its shape, and VoiceOver reads the state in words:

| State | Badge |
| --- | --- |
| Watching folders | none |
| Delivery pending, opening folders or restarting as a new version | clock |
| No folders | plus |
| Scan only | minus |
| Syncing | three dots |
| Paused | two bars |
| Conflicts | exclamation mark in a disc |
| A folder needs attention | exclamation mark in a triangle |
| Daemon not running | pale and struck through |

A folder that needs attention is never hidden behind folders that are fine:
the icon reports the worst state, not an average.

The drawings and the script that turns them into image files are in [icons](../../icons/README.md).

## How it finds the daemon

When the daemon starts serving it writes two files into its configuration
directory — `$SYNCR_CONFIG`, `$XDG_CONFIG_HOME/syncr`, or `~/.config/syncr`:

- `ui.url`, the public loopback address
- `ui.token`, the native credential, rotated on each start.

For a browser launch the menu requests a fresh one-use link from `syncr ui`.
For native controls it sends the token in the `X-Syncr-Token` header. State-changing requests also
carry `X-Syncr`, which is the header the daemon requires and a cross-site form
post cannot add.

If HTTP is unavailable and a daemon PID file exists, the menu calls
`syncr status --all --json` to check the local control socket. Folder actions
and Stop remain available with `--no-ui`. The menu disables the browser link
until the daemon is serving HTTP again.

To watch a daemon with a different configuration directory — a test instance,
say — launch the app with that environment. `HOME` is honoured too, which is
how the command-line install can be exercised without touching the real one:

```sh
open -n --env XDG_CONFIG_HOME=/tmp/example/config build/Syncr.app
open -n --env HOME=/tmp/example --env XDG_CONFIG_HOME=/tmp/example/.config \
     build/Syncr.app
```

## The command line tool

**Install** links `~/.local/bin/syncr` to the binary inside the app — the same
path the repository's own install tasks use. A symlink rather than a copy, so
the command follows the app when it updates instead of staying at whatever
version was current the day it was installed. If the app is deleted the link
dangles, and **Remove it** clears it.

The link is only ever made or removed when it is this app's own. Anything else
at that path is reported and left alone.

If the app was installed as `SyncrMenuBar.app` in the same folder and that copy is gone, opening
`Syncr.app` points this link and the **Start at login** choice at itself. See
[changing to Syncr.app](../../docs/DISTRIBUTION.md#from-syncrmenubarapp-to-syncrapp).

## Why it polls

Status is fetched every three seconds rather than streamed from `/api/events`.
The menu only has to be right while it is open, the status route is a cheap
loopback call, and a stream would have to be torn down and rebuilt every time
the daemon restarts — which is exactly the moment this app should keep working.

## Packaging and setup

- **Signing.** `build-app.sh` selects a Developer ID Application identity if available.
  Use `--require-developer-id` to require one, or `--ad-hoc` for a local test build.
  A failed signing attempt stops the build.
- **Notarisation.** Create a notarytool profile interactively. Use its name to submit
  the signed app, staple the ticket and validate it before creating the final ZIP.

  ```sh
  xcrun notarytool store-credentials syncr
  SYNCR_NOTARY_PROFILE=syncr ./build-app.sh release --archive --notarize
  ```

  For [hosted release signing](../../docs/DISTRIBUTION.md#apple-rehearsal), configure the
  protected GitHub environment. The local profile above is only used for local builds.
- **Other systems.** See the [native Windows app and bundled JVM packages](../../docs/DISTRIBUTION.md).
- **Setup.** Open the web interface from the menu to add a folder or pair a device.

The app is about 67 MB, nearly all of it the native binary.

### Live login check on macOS

Build the app with its native CLI, then run `./test-login.sh` from this
directory in a logged-in Mac desktop session. It refuses to displace an
existing Syncr agent. It builds temporary login definitions, asks launchd
to load them in the current GUI domain, checks that changing the next
login to Off leaves the running daemon alone, and quits the menu app
before publishing another file through the same daemon. Both the registry
and the command link use a disposable home. The check unloads its jobs
on exit. A full logout and login is a separate manual test.

The app leaves existing launchers alone, including symlinks whose targets
are temporarily unavailable. To switch a command to this app, first move
the previous launcher yourself.
