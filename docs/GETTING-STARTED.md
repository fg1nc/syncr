# Getting started

Three ways to put a folder under synchronization, in the order people usually
want them:

1. [one folder to a storage location, from the terminal](#1-sync-a-folder-to-a-storage-location-from-the-terminal)
2. [the same thing in the web interface](#2-the-same-thing-in-the-web-interface)
3. [two folders directly, device to device](#3-sync-two-folders-directly-device-to-device),
   and [across networks, through a relay](#4-across-networks-with-a-relay)

Each one stands on its own. Read the first anyway: it explains the passphrase
and the daemon, which the others assume.

## From the desktop

Install the [desktop package](DISTRIBUTION.md#install-and-run) or the macOS menu bar app. Open Syncr, choose **Open Syncr** from its icon and select **Add a folder**. Choose the folder, then where its copy goes, then a passphrase. Leave Syncr running on both devices for peer sync.

- **Settings → Start when I sign in** offers No, In the background, or With an icon where an icon is installed. It takes effect the next time you sign in. The browser stays closed until you open it.
- Closing the page or quitting the icon leaves the daemon running. Choose **Settings → Stop Syncr** to stop it. Use the launcher or icon to start again.
- To recover to a fresh folder, open the folder in **Syncs** and choose **Save a recovery kit**. On the other computer choose **Add a folder → Recover a folder**, open the kit and check the storage location. Enter your passphrase and any credentials separately. Restore your ignore rules first. The kit contains configuration, so keep it private. See [Recovery](RECOVERY.md) for rebuilding an existing folder.
- What waits for an answer is in **Needs you**. When storage is unreachable at startup, or memory is too short to check a passphrase, Syncr retries folders with a saved passphrase file after 5 seconds and doubles the delay up to 5 minutes. Choose **Fix** and **Try again** to retry immediately. Correct invalid credentials or a changed server key before retrying. The same panel updates its passphrase or follows a move to another repository.
- In **Devices**, open a device to check its full id, then choose **Remove this device** from a device you keep. Save the new passphrase separately and update the remaining devices. **Advanced → Move to a new repository** changes the selected repository and keeps the old one. Preview it first and keep a backup.
- In **Advanced**, a folder that syncs from device to device can also get a relay or a storage. File paths in those controls belong to the computer hosting the daemon. A page opened from another device cannot use the options that belong to the computer itself.

### First sync and a second device

Use the local dashboard on both computers. You can try the steps with a
disposable folder before moving important files.

1. Choose **Sync a new folder** and a folder outside other sync roots.
   Use storage if the devices may be online at different times. **Another
   device** needs both computers online for transfers and POSIX storage on
   each. Windows supports storage folders. For a hybrid folder, first pair
   directly and then choose **Syncs → Advanced → Add a storage**.
2. Check the file count, bytes and exclusions before starting. Cancel to
   adjust your local rules first. The dashboard checks directory access,
   storage placement, mounted drive access and rule syntax. The preview
   reads metadata and the rules file. It cannot verify remote credentials,
   guarantee free space or check every file's contents.
3. Choose a passphrase and **Start syncing**. Compare any server fingerprint
   over a trusted channel. Before registering a storage folder, Syncr lists
   and confirms the first write for a new repository, or fetches and unlocks
   the matching bootstrap for a join. A join does not prove write access.
   Save the [recovery kit](RECOVERY.md). Keep your passphrase, provider
   sign-in, `.syncrignore` and an independent backup separate from the kit.
4. Choose **Share**. On the other device choose **Join a folder from
   another device** and paste the invitation. Transfer the passphrase by a
   different channel. Choose a new or empty destination. You can put your
   own `.syncrignore` there first. Sign in to the same storage, or for a
   direct connection use **Wait for the device** and the pairing address.
   In **Needs you** approve only a matching fingerprint.
5. Create a test file on the first device. Check its contents on the second,
   edit it there and verify that the first device receives the edit.

If you close the page before starting, repeat the steps. After starting,
check **Syncs** first. Choose **Use a folder already set up** if the
configuration is present but the folder is no longer registered. If direct
pairing stopped before approval, retry with the same invitation, a fresh
pairing address and the same folder. Syncr checks that the saved enrollment
matches before reusing its actor. Use a fresh empty folder for a different
repository. Leave existing files and hidden state intact.

### A missing file or an unexpected exclusion

From **Files** open a folder and choose **Find a missing file**. Enter the
relative path, for example `drafts/outline.md`. A listed file also offers
**Why is this file not syncing?** on its details panel. The local dashboard
checks name portability, links, access, the winning exclusion and conflicts.
It shows the last known state and verification time of each destination.
Quota, access and connectivity warnings apply to the folder and depend on
the evidence reported by the provider. The check never contacts a provider
or reads file contents. **Share a redacted diagnosis** offers only category
codes. The displayed filename, pattern, addresses and raw errors stay out
of that text.

Choose **Syncs → Choose what to leave out**. Edit the rules and choose
**Preview** before **Save**. **Cancel** discards your edits. The preview
compares local paths the scan can inspect. A directory stands for its tree,
with up to 50 examples shown per list. Inaccessible entries are flagged.
The winning exclusion can come from an ancestor. A later exception cannot
reach into a directory the scanner already skipped.

The rules apply to this device only. Excluding a tree leaves history and
other devices' files intact. Re-including it can apply changes made elsewhere,
publish local edits or deletions, or create a conflict. Check the local
contents before saving. Selective downloads remain outside this feature.

Use a matching dashboard and daemon for the preview and diagnosis. Neither
changes the repository format. The published entrance cannot run the local
setup preview or file diagnosis.

## Working from a folder

```sh
cd ~/Documents/notes
syncr status
syncr sync
syncr history report.txt
syncr status --all
```

These commands also work from subdirectories. Syncr finds the closest enclosing folder with Syncr state. An explicit `--folder` selects the exact root and keeps repository paths relative to it. Otherwise a file argument is relative to the current directory. A bare `sync` outside a folder fails safely. One sync receives changes and publishes local edits.

The daemon runs sync, verification, repair, conflict, history, restore and repository report commands on roots it hosts. It uses its own registered credentials. A standalone command opens the folder directly and can prompt for credentials. If a daemon response is lost, check status before repeating a change. Older daemons need a restart with this version before using the new commands. Existing `daemon sync` and `daemon pause` commands still select every hosted folder unless you specify one.

Outside a folder, `status` shows all roots. Use `status --all` for the same overview from anywhere. Both text and JSON honor `--folder`. A stopped daemon returns a nonzero status and remote freshness is unknown. Use `syncr ui --open` to start the service and open the local page. An explicitly disabled UI stays disabled.

### When a sync is complete

A one-shot `syncr sync` returns **0** for a complete pass, including an idle
one. Exit **1** means the pass failed or work remains. Local publication
alone cannot confirm that another device has a copy. Check the report before
retrying. A partial pass can already have changed files.

- **PARTIAL** means a dependency, application or delivery still needs work.
  Restore connectivity or capacity, then retry. If a peer is configured, run
  the daemon on both computers to verify delivery.
- **BLOCKED** means a commit was refused or publication could not finish.
  Inspect the diagnostic and run `syncr verify` before attempting repair.
- **FAILED** indicates a failed operation. Check access and the reported
  reason. A multi-folder sync still attempts the other folders.

Use `syncr status --json` to read each hosted folder's `destinations`.
Each entry has a `name` (backend or peer), `state`, `pending`, `lastVerified`
and optional diagnostic `detail`. The same information is in text status and
the folder details on the dashboard. States are SYNCED, ACTIVE, PENDING,
NEEDS_ATTENTION, FAILED, OFFLINE, PAUSED and UNKNOWN. Pending counts are
work indicators (signals, commits or installations), not file counts.
The timestamp records the last successful check in this daemon session,
not a promise about later edits. After restart it is null until verified.
An offline peer can have zero known pending transfers and still be out of
date. A paused folder stays paused after a manual sync.

The daemon returns an ERROR header on incomplete batch sync. The web action
returns HTTP 200 for a processed request, with `ok: false`, an error and
per-folder results when any folder is incomplete.


## Before anything else

For a development checkout, use JDK 25 and run the following from the repository root. Start with disposable files outside your working tree.

```sh
./gradlew devInstall
export PATH="$HOME/.local/bin:$PATH"
syncr --version
```

On Windows use `gradlew.bat devInstall` and put `%USERPROFILE%\.local\bin` on PATH. The launcher is `syncr.cmd`. If that command already exists, [choose a separate bin directory](DISTRIBUTION.md#development-launchers). Run `devUninstall` to remove the development launcher.

On an Apple Silicon Mac, Homebrew installs the command or the menu bar app:

```sh
brew tap fg1nc/syncr https://github.com/fg1nc/syncr
brew install syncr              # the command
brew install --cask syncr-app   # the menu bar app, with the command inside
```

This works once the first public version is released. [More about Homebrew](DISTRIBUTION.md#homebrew-setup).

Every platform, and what an installation contains, is in
[DISTRIBUTION.md](DISTRIBUTION.md).

**Choose a passphrase and keep it somewhere else.** It is the only thing that
decrypts the repository; nobody, including whoever hosts the storage, can
recover it for you. Commands read it from a file so it never appears in your
shell history or in `ps`:

```sh
mkdir -p ~/.config/syncr
printf 'a strong passphrase\n' > ~/.config/syncr/notes.pass
chmod 600 ~/.config/syncr/notes.pass
```

Keep that file, and any credentials file or private key, out of every folder you
sync: whatever is in a synced folder is published and stays in its history. syncr
refuses to set up a folder when one of them is inside it or inside another synced
folder, and says which file to move.

Omit `--passphrase-file` anywhere below and you are prompted for it instead.

## 1. Sync a folder to a storage location, from the terminal

The storage location holds the repository: a directory of encrypted objects,
all of them exactly the same size (1 MiB by default), with no filenames in
them. It can be a disk you
mounted, an SSH server, a WebDAV share, an FTPS server or Dropbox. Nothing
there is readable without the passphrase, which is what makes an untrusted
location acceptable.

A location on this computer must be outside every folder you sync: a repository
inside one would be published into itself at every pass. syncr refuses such a
location, and a new folder that would contain an existing repository.

Create the repository for a folder:

```sh
syncr init ~/Documents/notes \
  --backend filesystem --location /Volumes/backup/syncr \
  --passphrase-file ~/.config/syncr/notes.pass
```

It prints the repository id. Write it down with the passphrase: a second device
joins with it, and a rebuild after a lost disk needs it.

It also prints what the folder will sync, and writes a `.syncrignore` beside it
holding syncr's defaults: version-control state (`.git/`), operating-system and
editor noise (`.DS_Store`, `.idea/`), and build or dependency output
(`node_modules/`, `build/`, `target/`, `dist/`, `.venv/`). Those are rebuilt from
what sits beside them and are usually the largest thing in a project folder. The
file is yours — delete a line to start syncing those paths, add your own, or
delete the file to sync everything. It is never itself synced, so each device
decides for its own copy. `syncr inspect <folder>` shows what the current rules
would leave out.

Publish what is in the folder, then check it:

```sh
syncr sync   --folder ~/Documents/notes --passphrase-file ~/.config/syncr/notes.pass
syncr verify --folder ~/Documents/notes --passphrase-file ~/.config/syncr/notes.pass
```

`sync` publishes one commit per run, so run it again after editing, adding or
deleting files. `verify` compares the local files against the checksums in the
published commit.

Prove the repository is worth something by restoring it somewhere empty. Do
this once now rather than the day you need it:

```sh
syncr restore --folder ~/Documents/notes \
  --passphrase-file ~/.config/syncr/notes.pass --into /tmp/notes-restored
```

### Another location instead of a local directory

Only `--backend` and `--location` change; everything above stays the same. A
provider password goes in a `--credentials-file` (a properties file with
`password=...`), never on the command line, and it is needed by `sync`,
`verify` and `restore` too:

```sh
--backend sftp   --location sftp://alice@host:22/home/alice/syncr
--backend webdav --location https://alice@cloud.example/remote.php/dav/files/alice/syncr
--backend ftps   --location ftps://alice@host/syncr
--backend dropbox --location /repositories      # after `syncr dropbox login`
```

SFTP will not sign in to a server it cannot recognise. The first time, it prints
the host key's fingerprint and asks whether to record it in `~/.ssh/known_hosts`
(the web UI asks in a dialog; `--trust-host-key` answers yes unattended). Compare
that fingerprint with the one the server's operator gives you — accepting it means
your password goes to whoever holds that key. A host already recorded with a
different key is refused and never overwritten. WebDAV and FTPS require TLS; a
private CA is trusted with `--known-hosts <trust store>`.
The per-provider details, including what each one needs set up on the account
first, are in [PROVIDER-QUICKSTART.md](PROVIDER-QUICKSTART.md).

### Keep it syncing without you

`init` registered the folder with your daemon. Start it once and it watches
every registered folder, publishes edits as they happen, and checks the
location for other devices' changes:

```sh
syncr daemon start
syncr status
```

To have it start at every login, `syncr daemon install` (macOS; `--now` starts it
immediately, `syncr daemon uninstall` undoes it). Other platforms, and the full picture,
are in [DISTRIBUTION.md](DISTRIBUTION.md#login-service).

`syncr daemon pause|resume|sync|verify|repair [--folder <f>]` drive it,
`syncr daemon stop` ends it and waits until it has closed every root, so the
next `syncr daemon start` does not begin beside the one still shutting down.
After an upgrade the daemon [restarts by itself](DISTRIBUTION.md#what-happens-to-a-running-daemon). The daemon needs each folder's passphrase: it has
the one you passed at `init`, and prompts for anything else when you run
`syncr daemon run` in the foreground.

### A second device on the same repository

The second device joins the repository that already exists, rather than making
its own. From the first device:

```sh
syncr share --folder ~/Documents/notes --qr
```

On the second device, with the same backend reachable and the passphrase you
transferred separately:

```sh
syncr connect ~/Documents/notes --invite syncr1:...
syncr daemon start
```

Both then publish and apply each other's commits. Concurrent edits of one file
keep both versions rather than losing one; `syncr conflicts list` shows them,
and [CONFLICTS.md](CONFLICTS.md) walks through settling one.
[SHARING.md](SHARING.md) covers what the invite carries and what it refuses to.

## 2. The same thing in the web interface

The daemon serves a small page on the loopback interface only. It is the same
daemon and the same verbs as the terminal, so anything below can be undone from
either side.

```sh
syncr daemon start
syncr ui --open        # or `syncr ui` to print the address
```

The page has five entries:

| Entry | What it holds |
| --- | --- |
| Files | the folders and their files, each with its state; a file opens on its versions |
| Syncs | the list of folders: where the copy is, the status, a switch to pause; a folder opens on its options |
| Needs you | what waits for an answer: a file changed in two places, a device that wants to join, a copy out of reach |
| Devices | the devices of each folder, and how to add one |
| Log | what happened, file by file: added, changed and deleted files, syncs added, paused or removed, problems. The last 10,000 entries stay, also after a restart |
| Settings | starting at sign-in, access from another device, the version that runs, stopping syncr |

Use the first link once within 60 seconds. Run `syncr ui` again for a fresh
link. Keep the link private. The local session lasts up to 12 hours in that
tab and ends on **Settings → Sign out** or a daemon restart. The
page never binds beyond `127.0.0.1` and never displays a secret back to you;
[from another device](#from-another-device-on-your-own-network) is a proxy in
front of it, not a different bind.

**To sync a folder**, choose **Add a folder → Sync a new folder**. The page asks
three things, one at a time:

| Step | What it wants |
| --- | --- |
| Folder | the folder on the computer that runs syncr, e.g. `/Users/me/Documents/notes` |
| Copy | a drive, a server (SFTP, WebDAV, FTPS or FTP), Dropbox, or another device; then what that place needs, such as a host and a password |
| Passphrase | the passphrase that will lock the files, typed twice |

**Start syncing** creates the repository, registers the folder and begins
watching it. The passphrase and any provider password are written to owner-only
files under `~/.config/syncr/secrets/`, exactly as `--passphrase-file` and
`--credentials-file` would be, so the daemon can reopen the folder after a
restart.

**To get that folder on a second device**, open it in **Syncs** and choose
**Share with another device**. On the second device choose **Add a folder →
Join a folder from another device** and paste the invite. It carries no secret:
the passphrase and the sign-in to the storage are typed there.

In **Syncs**, a folder opens on **Sync now**, **Choose what to leave out** and
the rest. The rules page shows what they leave out right now and previews an
edit before it is saved. Saving applies to the running daemon at once, watching
included. **Advanced** holds the checks, the repair, the save points and the
move to another repository.

**Use a folder already set up** is for a folder that is already a syncr folder,
the same as `syncr daemon add`. Left-over secret files for that path are reused;
otherwise the page asks. **Stop syncing** leaves the folder, its repository and
its `.syncr` untouched.

### From another device on your own network

The daemon still listens on `127.0.0.1` only. To open the page on a phone or a
second machine, run a reverse proxy beside the daemon, tell the daemon which
origin that proxy answers on, and give that address a password:

```sh
tailscale serve --bg --https=443 http://127.0.0.1:7777
printf 'a password you will type on the phone\n' > ~/.config/syncr/ui.pass
chmod 600 ~/.config/syncr/ui.pass
syncr daemon stop
syncr daemon start --ui-port 7777 \
    --ui-origin https://<this machine>.<your tailnet>.ts.net \
    --ui-password-file ~/.config/syncr/ui.pass
syncr ui                     # prints the loopback address, then the one for the phone
```

On the phone, open that second address — there is no token in it — and type the
password. The sign-in lasts a week, or until the daemon restarts; **Settings →
Sign out** ends it sooner.

Typing those three flags at every start is a way to forget one, so they have a
file. `daemon.properties`, beside the registry in the configuration directory,
holds what the command line does not say:

```properties
formatVersion=1
ui.enabled=true
ui.port=7777
ui.origin.0=https://this-machine.your-tailnet.ts.net
ui.passwordFile=/home/me/.config/syncr/ui.pass
```

With that in place, `syncr daemon start` on its own is the command above. An
option still wins over the file when you give it — `--ui-port 0` picks a free
port for one run, `--no-ui` serves nothing at all — and `syncr daemon start`
hands the detached daemon only what you typed, so the file keeps deciding the
rest. A value the file gets wrong (a port that is not a number, an origin a
browser would never send) is refused at startup, naming the file and the key.
The file holds no secret: like a folder's passphrase, the password is named by
the file that carries it.

**Settings → Open Syncr from another device** edits the same file, and says when
what it saved waits for the next start — a port or an address saved
there cannot move a socket that is already bound, and the page says so rather
than pretending. The one change that does take effect at once is a new
password: it is written to the password file, in force immediately, and every
other signed-in device is signed out.

Publish the interface with HTTPS. Configure the exact browser origin in
`--ui-origin` or `ui.origin.0`, including a nonstandard port and no path.
Change any saved HTTP origin before restarting the daemon. The proxy must
terminate TLS and preserve the original host. The local listener stays on
loopback. A published address requires its own password and refuses the
local link and native token. Anyone with access and the password can administer every folder.

## 3. Sync two folders directly, device to device

Direct peer-to-peer needs no storage location at all: the two devices hold the
history themselves and hand commits to each other over an authenticated TLS
connection. Know these four limits before you choose it.

- **Both devices must be online at the same time.** A direct link carries
  nothing while one end is asleep. For syncing while one is away, use a storage
  location (section 1), or give the same folder both with `syncr peer backend`.
- **It is two devices.** A third wants a repository on a backend instead.
- **macOS and Linux only.** Windows refuses `peer init` and `peer join`.
- **Every version is kept forever**, and space is never reclaimed. Plan for the
  folder's whole history, not its current size.

### Pair from two local dashboards

1. On the first device, choose **Add a folder → Sync a new folder**, then the
   folder, then **Another device** and a passphrase. Under **More options**, leave
   the address blank to let Syncr choose one on first use. Check that the second
   device can reach that address.
2. Choose **Share**, then **Wait for the device**. Copy the invite and the
   temporary pairing address. Send the passphrase separately.
3. On the second device, choose **Add a folder → Join a folder from another
   device**. Paste both values, choose an empty local folder, enter the
   passphrase and choose **Start syncing**. Keep this page open.
4. On the first device, open **Needs you** and choose **Check**. Compare the
   entire fingerprint on the two screens. If they match, choose **It is the same,
   let it in**, then **It is done, join** on the second. Check the first file on
   both devices.

If the pairing address expires, choose **Wait for the device** again and use the
new address. Changing the **Listening address** in **Advanced** affects all peer
folders on the device. Copy a fresh invite after changing it.

The following sections cover the equivalent commands and the details of
the invitation and approval steps.

### On the first device — create the folder and start listening

```sh
syncr peer init ~/notes --passphrase-file ~/.config/syncr/notes.pass
syncr peer listen --address 192.168.1.20:4242  # substitute this computer’s reachable LAN address
syncr daemon start
```

The order is a convenience, not a rule: `peer listen` moves the address of a
daemon that is already running, and the new port is the one it accepts on before
the command returns. What that costs is in
[P2P-CLI.md](P2P-CLI.md#changing-this-while-it-runs).

`peer init` prints this device's fingerprint. Keep it on screen; the other
device needs it in a moment. `syncr peer identity` prints it again at any time.

Only this device accepts connections. The other one dials out, so a laptop that
moves between networks never needs an address of its own. Pick the port
yourself when using the CLI, allow it inbound, and accept
the macOS firewall prompt for the syncr runtime the first time the daemon binds
it.

### On the first device — the invite and the pairing window

Open **Devices** in the web interface (`syncr ui --open`).

1. **Show invite** next to the folder draws a QR code and prints one
   `syncrp1:` value. Copy it to the other device, or scan it. It carries the
   repository, its object size, epoch and bootstrap hash, this device's
   fingerprint and actor, and the listening address. It carries **no
   passphrase**, which is why losing one costs nothing on its own.
2. **Open a pairing window** starts a short window and shows the address to
   introduce on, for example `127.0.0.1:63749`. Note it: it is *not* the
   listening port from `peer listen`. The window speaks its own protocol and
   reaches no repository. It closes when you approve or when it expires, not on
   the first arrival: a device that introduces itself does not use up a window
   somebody else was meant to walk through.

### On the second device — enroll and introduce

This device's daemon can stay up; none of these commands needs it stopped.

```sh
syncr peer enroll ~/notes --invite syncrp1:...
syncr peer introduce ~/notes \
  --address 127.0.0.1:63749 \
  --peer-device <first device's fingerprint>
```

`enroll` allocates this device's durable actor and prints its fingerprint.
`introduce` shows that fingerprint to the open window.

Pass `--address` and `--peer-device` here rather than `--invite`. The invite
points at the listening port, and while a daemon is running that port answers
only the peer protocol; introducing there fails with
`(no_application_protocol) Received fatal alert: no_application_protocol`.
`--invite` is for the other shape, where no daemon is running on the first
device and `syncr peer accept` holds the window on the listening port itself.

### On the first device — approve

The **Devices** section now shows **Waiting for you** with a fingerprint and an
**Approve** button. Compare that fingerprint with the one the other device
printed. That comparison *is* the approval: it is what says the device
introducing itself is the one in front of you and not something else on the
network. Approving lets it read and write the folder.

### On the second device — join and start

```sh
syncr peer join ~/notes --invite syncrp1:... \
  --passphrase-file ~/.config/syncr/notes.pass
```

The passphrase is given here, on purpose, because it never travelled in the
invite. With a daemon already running, that daemon does the join and hosts the
folder when it finishes — no `daemon add`, no restart. With no daemon running,
the join registers the folder and `syncr daemon start` picks it up.

The passphrase comes from a file rather than a prompt whenever a daemon does the
join: the daemon reopens this folder at every start, and a secret it cannot read
again would leave the folder stopped at the next restart. The first device must
be reachable at its listening address while this runs.

### Check it

```sh
syncr peer status
```

```text
/Users/me/notes  [connected via direct] peer 5772402e…
  address: 127.0.0.1:4242
  local recorded: 0, peer retained: 2, peer indexed: 2
  application: 2 applied, 0 pending (0 paths), pending transfers: 0
```

Both folders now converge in both directions, and each device's existing files
survive: joining does not blank a folder to make a replica.

Reading it: `waiting-for-peer` is normal while the other device is asleep. Only
the device that dialled names a route; the one that accepted says `connected`
alone. A peer that answers but refuses the session is reported separately from
an unreachable one, and means the approval is missing or withdrawn over there.
The four progress numbers stay separate on purpose, so a change recorded
locally is never shown as a change the other device has.

The full reference, including reapproval, retirement and recovery, is
[P2P-CLI.md](P2P-CLI.md).

## 4. Across networks, with a relay

Two devices behind different NATs can each reach the internet and still not
reach each other. A relay fixes that: both dial out to a server that copies
bytes between them. The peer session inside is unchanged, so whoever runs the
relay carries ciphertext they cannot read and never becomes a party to the
repository. What they can see is addresses, timing and volume —
[RELAY.md](RELAY.md) section 10 is exact about it.

A relay is a fallback, not a mode. The daemon tries the stored address first,
uses the relay only when that fails, and keeps probing direct while relayed.

Three things to settle before you start.

- **Someone has to run one.** There is no public pool. Deploying, securing and
  operating a relay is [RELAY-OPERATOR.md](RELAY-OPERATOR.md).
- **Pair the two devices first, over a path where they can reach each other**,
  as in section 3. `peer join` fetches the bootstrap from the other device
  directly; the relay carries sessions, not enrollment. Pair them on one
  network, then let them part.
- **It is still live.** A relay forwards a stream between two devices that are
  both online. It is not a mailbox, and it holds nothing for later.

### What the operator needs from you, and you from them

Give the operator the repository id and both device fingerprints:

```sh
syncr peer status --json     # "repository": …
syncr peer identity          # this device's fingerprint, on each device
```

They issue credentials in reciprocal pairs — one file per device, useless
without the other — and send you back three things: the relay's address, your
device's credential file, and the operator's public key in base64.

### On each device

Both devices need their own credential for the same repository. The daemon can
keep running; it imports the credential and starts using it as the command
returns, on the connection after the one in place:

```sh
syncr peer relay add \
  --folder ~/notes \
  --address relay.example.org:8443 \
  --credential ~/Downloads/laptop.credential \
  --issuer-key "MCowBQYDK2VwAyEA…"
syncr peer relay list
```

`add` refuses a credential the issuer key does not sign, one issued to another
device or repository, or one that has expired — while you are still looking at
it, rather than as an unexplained connection failure later. The credential is
stored owner-only beside the peer configuration. Each repository has at most
one relay.

`syncr peer relay disable --folder ~/notes` keeps it but stops using it;
`remove` forgets it and deletes the credential.

### Check it

```sh
syncr peer status
```

```text
/Users/me/notes  connected via relay   peer 5772402e…
```

`connected via direct` means the two found each other without the relay, which
is the preferred outcome and not a failure. Two cautions on reading that line:
only the device that dialled names a route, and a pair that has settled on the
relay does not leave it just because the direct path came back. To move them
back, restart the listening device, wait for its port to answer, then restart
the other.

Credentials expire — a day by default — and renewing is the same
`peer relay add` with the new file. An expired one is reported locally as a
configuration error, not as a refusal from the operator.

## If something is wrong

- **`waiting-for-peer` with a growing backoff.** The address is not answering:
  the other daemon is down, the port is closed, or the address is wrong.
- **A peer answers but refuses the session.** An approval problem on that
  device, not a network one. It sends no reason on purpose.
- **`peer-enrolling`.** The other device has connected but has not unlocked its
  repository yet. It can fetch only the approved bootstrap until it does.
- **A pairing command refuses to run.** Most of them no longer ask for a
  stopped daemon: `peer init`, `enroll`, `introduce`, `join`, `listen` and the
  relay verbs all run while it does, and go through it, so the change is live
  when the command returns. The one that still refuses is `peer add`: it opens
  the folder's state and its approval store directly, and a running daemon is
  already holding them. The refusal names whichever it reached first — `cannot
  open state at …/.syncr`, or `peer trust store is already open`. Approve from
  the web interface instead, which asks the daemon to do it, or stop the daemon
  for that one command. One writer is the rule and the database enforces it
  ([ADR-062](DECISIONS.md)); "stop the daemon" never was.
- **`.syncr` is lost or the disk is new.** Rebuild from the passphrase, the
  provider credentials and a recovery kit; [RECOVERY.md](RECOVERY.md) is the
  walkthrough, and its first section is worth doing today rather than then.

## macOS Keychain

For a CLI-managed folder, create a generic password in Keychain Access with
item name (service) `io.fginc.syncr` and an account such as `notes`.
Use the repository passphrase as its password. Use a single line of UTF-8 text
under 4096 bytes. Store the recovery secret separately as well.

Create a new reference outside synced directories. The account name is a
local label and can use ASCII letters, numbers, dots, underscores and hyphens,
starting with a letter or number. This command writes only the reference.

```sh
mkdir -p ~/.config/syncr
(umask 077; set -C; printf '%s\n' 'syncr-keychain-v1 notes' > ~/.config/syncr/notes.syncr-keychain)
syncr verify --folder ~/Notes --passphrase-file ~/.config/syncr/notes.syncr-keychain
```

With the folder released by its daemon, test lookup in an interactive session.
Use this reference as `--passphrase-file` for init, connect, or to register an
existing folder via `syncr repo passphrase`. Include its provider credentials
file where required. The daemon reads the same reference on restart. A locked
keychain or denied prompt leaves the folder stopped. A lookup can take up to 30 s.

Use a separate item and reference when rotating. Do not pass reference files
to older clients, move them into synced folders, use them as UI passwords or
embed the passphrase in an invitation. This opt-in leaves existing passphrase
files and the provider credentials unchanged. Verify the registration and a
restart before deciding what to do with old local copies.
