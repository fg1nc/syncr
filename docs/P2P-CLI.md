# Direct P2P setup and status

Direct synchronization is opt-in. It uses a separate TLS 1.3 listener and the
owner-only Unix control socket; the peer port never serves the administration
API. Addresses select a route, while device fingerprints, repository IDs and
actor IDs are the explicit approval material.

## First device

Create the retained local repository and device identity:

```text
syncr peer init ~/notes --passphrase-file ~/.config/syncr/notes.pass
syncr peer listen --address 0.0.0.0:4242
```

The command prints the repository ID, fixed object size, epoch, local actor,
bootstrap hash and device fingerprint. Transfer those values to the operator
of the second device through a trusted channel. The passphrase is never part
of that descriptor or of a peer message.

After the second device prepares its local actor, approve its fingerprint and
actor on this device:

```text
syncr peer add --folder ~/notes --device <second-device> \
  --peer-actor <second-actor> --passphrase-file ~/.config/syncr/notes.pass
```

## One value instead of six

`syncr peer share` prints everything the second device needs to prepare its
enrollment, as one string, and `--qr` draws it for a camera:

```text
syncr peer listen --address 0.0.0.0:4242
syncr peer share ~/notes --address mac-mini.local:4242 --qr
```

Pass `--address` with a name the other device can dial. A listener bound to
`0.0.0.0` says where to accept connections, never where to reach this machine,
so an invite is refused rather than carrying it.

The second device then needs no transcribed values:

```text
syncr peer enroll ~/notes --invite syncrp1:...
syncr peer join  ~/notes --invite syncrp1:...
```

The invite carries the repository, object size, epoch, bootstrap hash, this
device's fingerprint, its actor and the address. It carries no passphrase, so
the joining device asks for one and you supply it by another route. Losing an
invite therefore costs nothing on its own: without the passphrase its holder
cannot read the repository, and without an approval on the first device they
cannot open a session at all.

The second device still has to be approved, but nothing is transcribed. Open a
short window on the first device and let the joining one introduce itself:

```text
# first device
syncr peer accept --folder ~/notes --for 120

# second device, after `peer enroll`
syncr peer introduce ~/notes --address <the pairing address> --peer-device <first-device>

# first device
syncr peer pending
syncr peer confirm <fingerprint>
```

With the daemon running, the daemon holds the window itself and prints the
address to introduce on. `peer pending` lists who has introduced themselves and
`peer confirm` approves one, without a passphrase: the daemon already has the
repository open, so it knows the identity and actor rather than re-deriving
them. Nothing has to be restarted.

With no daemon running, `peer accept --approve --passphrase-file ...` does the
same thing in one foreground command.

Both screens print the same fingerprint. Compare them, which is the approval:
what you are confirming is that the device introducing itself is the one in
front of you and not something else on the network.

The window is deliberately short and explicit. While it is open, this device
accepts one introduction on the address its listener uses, and that channel can
do nothing else: it speaks its own protocol, reaches no repository, and closes
after one introduction or when the window expires. Outside the window an
unapproved device is refused exactly as before and learns nothing, not even
that the repository exists. Run `peer accept` without `--approve` to see the
fingerprint and approve separately with `syncr peer add`.

The invite does not have to be carried by hand. With [discovery](P2P-DISCOVERY.md)
turned on, `syncr peer offer` publishes it for as long as the offer lasts and
`syncr peer browse` reads it off the network, along with the address to
introduce on:

```text
# computer A
syncr peer discover on
syncr peer offer ~/notes --label Notes --for 300

# computer B
syncr peer browse --passphrase-file ~/notes.pass
#   device=<fingerprint> label=mini address=100.x.y.z:4242 via=tailnet pairing=100.x.y.z:51393
#     offer=Notes invite=syncrp1:...
```

Everything `peer enroll`, `peer introduce` and `peer join` need is in those two
lines. The invite travels sealed under the repository's passphrase, so without
`--passphrase-file` the offer lists as `sealed` and a stranger on the network
reads only its label. Discovery grants nothing this page does not already
require: the fingerprint is still pinned, the owner still confirms, and the
passphrase still travels by another route.


Peer invites start with `syncrp1:` and backend invites with `syncr1:`
([sharing a repository](SHARING.md)). They carry different material, so each is
refused by name if given to the wrong command.

## Joining device

Allocate a fresh actor before asking the first device to approve it:

```text
syncr peer enroll ~/notes --repository <repo> --object-size <B> \
  --epoch <epoch> --bootstrap-hash <bootstrap>
```

The printed actor is this root's durable actor, not a placeholder: the
repository publishes under exactly that actor once the join completes. That is
why approving it on the first device is meaningful, and why a device that needs
a different actor has to be approved again.

Approve the printed device and actor on the first device, then finish the
join. The first device must be reachable at its listener while this runs. This
device's daemon can keep running: joining opens the repository, and one writer
per root is the rule, so the daemon does the join itself and hosts the folder
when it finishes. That needs `--passphrase-file` rather than a prompt, because
the daemon reopens this folder every time it starts. The current bootstrap and
backward membership controls are fetched over the restricted, authenticated
session and are staged locally before unlock:

```text
syncr peer join ~/notes --address first-device:4242 \
  --peer-device <first-device> --peer-actor <first-actor> \
  --passphrase-file ~/.config/syncr/notes.pass
```

A join through a running daemon ends hosted and syncing; with no daemon running
it ends registered, and `syncr daemon start` picks it up. Both daemons then use
the saved root/peer mapping. The joiner preserves local files; it does not erase
a folder to make a blank replica.

Start the per-user daemon, and read what it is doing:

```text
syncr daemon start
syncr status
syncr peer status
```

Status keeps four facts separate: locally recorded commits, exact peer bytes
retained, peer commits indexed, and the current inbound projection's pending
or applied state. `syncr peer status --json` exposes the same dimensions for
automation. `waiting-for-peer` and retry/backoff are normal while the
other daemon is offline. Authentication, epoch/fork, disk and application
errors remain visible and do not turn missing data into deletion.

`peer-enrolling` means the other device has connected but has not unlocked its
repository yet; it may only fetch the approved bootstrap and membership chain
until it does. A peer that answers but refuses the authenticated session is
reported separately from an unreachable one: the refusing device sends no
reason on purpose, so check there that this device is still approved.

## Reapproval and retirement

`syncr peer add` is also the explicit reapproval command after a fresh local
actor or a renewed peer binding; it opens the repository, so it is the one peer
command that needs the folder to itself (see "Changing this while it runs").
`syncr peer remove` disables the local grant and, with the daemon running,
closes the session that peer holds there and then. Repository-wide retirement
still uses `syncr repo retire`, which rotates the repository epoch and passphrase;
the retained device must update its local passphrase and then reconnect. A
retired device that returns must use a fresh actor and explicit approval.

## Changing this while it runs

The peer configuration belongs to the daemon that uses it, so with one running
these commands go through it and take effect as they return. None of them asks
for a restart, and none of them writes a file the daemon will not read:

```text
syncr peer listen  --address 0.0.0.0:4243          # move the listener
syncr peer relay   add|remove|enable|disable ...   # change the fallback route
syncr peer backend --folder ~/notes ...            # add a storage destination
syncr peer remove  --folder ~/notes                # withdraw an approval
syncr peer discover on|off                         # answer, or stop answering
```

With no daemon running every one of them writes the same configuration for the
next start, so neither path is the special case.

Applying a change live is not free, and what it costs is worth knowing:

- **A listener that moves closes the sessions this device holds.** The runtime
  owns the listener and every session, so it is rebuilt: the port it left stops
  answering at once, the peer sessions it dialled and the ones it accepted are
  closed, and the dialer opens them again about a second later. Nothing durable
  is lost; the object in flight is fetched again. The other device keeps dialling
  the address it was given, so tell it the new one with
  `syncr peer add --address` or it waits at the old one.
- **A relay credential decides the next connection, not the one in place.** The
  same rebuild ends the current link, and the dial that follows is the first to
  present the new credential. Disabling a relay is not a polite hand-off either:
  the relayed link ends with the runtime and does not come back on that route.
- **`peer backend` hands the root over and takes it back.** Attaching opens the
  repository, so the daemon stops hosting the folder for the length of the attach
  and hosts it again, with the new destination, when it finishes. It records the
  passphrase file with the folder because it has to reopen it at every start; on
  a folder it already hosts, the file it already has is used.
- **`peer add` still wants the folder to itself.** It reads the repository to
  learn its actor and writes the trust store, and a daemon with P2P up holds both,
  so it is refused by whichever lock answers — usually the trust store's ("peer
  trust store is already open"). With a daemon up, pair through it instead:
  `peer accept`, `peer pending` and `peer confirm` make the same approval with the
  fingerprint in front of you, out of what the daemon already has open.

## Supported platforms

Retained P2P history needs the POSIX durability profile
([local storage](P2P-LOCAL-STORAGE.md)), so direct synchronization runs on
macOS and Linux. On Windows `syncr peer init` and
`syncr peer join` are refused as unsupported and say so; backend
synchronization over SFTP, WebDAV, FTP/FTPS and Dropbox is unaffected on every
platform. A repository already created on macOS or Linux cannot be served from
a Windows device.

Configuration lives in `$SYNCR_CONFIG` when that variable is set, in
`$XDG_CONFIG_HOME/syncr` when that one is, and in the platform default
otherwise; every command has to be given the same one, since the directory is
how a command finds the daemon it means. The daemon control socket is a Unix-domain
path inside that directory, so a very deep configuration directory is refused
at startup with the offending path and the remedy rather than a socket error.

## Reachability and firewalls

The address passed to `syncr peer listen` is the only thing that decides where
this device accepts peer sessions. There is no discovery, no NAT traversal and
no default port: pick one, open it, and use the same value on both sides.

- Bind to a specific interface rather than `0.0.0.0` when the device is on an
  untrusted network. The peer port serves only the peer protocol, never the
  administration API, but a narrower bind is still the smaller target.
- Allow the chosen TCP port inbound on the listening device. On macOS the
  application firewall prompts the first time the daemon binds; accept it for
  the syncr runtime, not for a shell.
- Over an existing VPN, use the VPN address. Peer identity is the device
  fingerprint and the approved actor, never the address, so a device that
  changes address only needs `syncr peer add` again if you want the new address
  saved for dialling.
- `waiting-for-peer` with a growing backoff means the address is not answering.
  A peer that answers but refuses the session is reported separately; that is an
  approval problem on the other device, not a network one.

## When neither device can dial the other

Two devices behind different NATs can each reach the internet and still not
reach each other. A relay fixes that by having both dial out to a server that
copies bytes between them. The peer session inside is unchanged: the devices
authenticate each other end to end, so the operator carries ciphertext it
cannot read and never becomes a party to the repository.

A relay is a fallback, not a mode. The daemon tries the stored address first,
uses the relay only when that fails, and keeps probing direct while relayed,
switching back as soon as the address answers. `syncr peer status` names the
route in use:

```
/Users/me/Notes  connected via direct  peer 9f3c…  local recorded: 128
/Users/me/Notes  connected via relay   peer 9f3c…  local recorded: 128
```

That line is written by the device that dialled. A device that accepted the
connection reports `connected` with no route, and one whose relayed link was
replaced by an inbound direct connection keeps reporting `connected via relay`;
neither means the relay is carrying anything.

The probe back to direct belongs to the device that holds an address, so a pair
where only one side has one — the usual shape, since only the listening device
needs to be reachable — does not leave the relay on its own once it has settled
there: the listening device has no address to probe, and the live link it holds
on the relay is not replaced by an incoming direct session. After fixing the
direct path, restart the listening device, wait for its port to answer, and then
restart the other one. The dialling device tries the address before the relay, so
the pair comes back direct.

Configuring one needs two things from the operator: an admission credential
issued to this device, and the operator's public key that signs it.

```bash
syncr peer relay add \
  --folder ~/Notes \
  --address relay.example.org:8443 \
  --credential ~/Downloads/air.credential \
  --issuer-key "MCowBQYDK2VwAyEA…"
syncr peer relay list
syncr peer relay disable --folder ~/Notes   # keep it, stop using it
syncr peer relay remove  --folder ~/Notes   # forget it and delete the credential
```

`add` refuses a credential that the issuer key does not sign, that names
another device or repository, or that has expired, so a bad one fails while you
are still looking at it rather than as an unexplained connection error later.
Each repository has at most one relay, and the credential is stored with owner
only permissions alongside the peer configuration.

Both devices need their own credential for the same repository, and both must
be online at the same time: a relay forwards a live stream, it does not hold
anything for later. Minting credentials is the operator's side of this and is
described in [RELAY-OPERATOR.md](RELAY-OPERATOR.md); the protocol they follow is
[RELAY.md](RELAY.md).

## Retained disk use

Direct P2P keeps committed history, its ancestry, and the bootstrap and
membership records on disk indefinitely, under `retained` inside the root's
state directory. Physical garbage collection is refused in P2P mode, including
after every peer has acknowledged, because distributed retention rules are not
proved yet. Plan for the folder's whole history rather than its current size.

A full disk is a visible error. The receiving device sends no successful
receipt for an object it could not store, and it evicts no history to make
room, so a failed transfer retries rather than silently losing data.

## Restart and recovery

The daemon is restartable at any point. Interrupted transfers resume with the
original object identifiers and ciphertext, and a peer that reconnects after
missing history catches up without needing a fresh local edit to trigger it.

- **After changing the listener, a relay or an approval**, nothing: the daemon
  applies it as the command runs (see "Changing this while it runs").
- **After a crash**, start the daemon and read `syncr peer status`. Locally
  recorded commits, bytes the peer retained, commits the peer indexed and the
  inbound projection's pending or applied state are four separate facts; a
  local capture is never reported as a delivery.
- **After restoring a machine from backup**, treat the restored device as a new
  one: allocate a fresh actor with `syncr peer enroll` and have the other device
  approve it. Reusing the old actor with rewound durable state is refused.
- **After `syncr repo retire`**, the repository epoch and passphrase rotate. The
  retained device updates its local passphrase and reconnects; a retired device
  that returns needs a fresh actor and an explicit approval.

## Why both devices must be online together

Direct P2P is a live connection between two endpoints. Nothing moves while
either one is offline, and the changes waiting on each side stay durable until
both are up. This is a property of the route, not a limitation of the retained
store.

A connection relay does not change that. A relay forwards an end-to-end
encrypted stream between two endpoints that are both online; it is a way past a
firewall, not a mailbox.

Asynchronous delivery, where one device publishes and the other collects later,
requires persistent storage in between. That is what a storage backend already
provides, and one folder can use both routes:

```bash
syncr peer backend --folder ~/notes --backend sftp \
  --location user@host:/srv/syncr --identity ~/.ssh/id_ed25519
```

The daemon can be running: it hands the folder over for the length of the attach
and hosts it again with the new destination, as described in "Changing this while
it runs".

The folder keeps its repository, its actor and its history. The backend becomes
a second destination for the same commits, so nothing is captured twice and no
version changes identity. Publication retains first and delivers to the backend
right afterwards, without waiting for the next poll, which is what keeps the two independent: a server that is down
leaves commits owed while the peer keeps receiving them, and a peer that is
asleep does not delay the server copy. `syncr status` reports them separately,
and a peer transfer is never counted as a published server copy.

```
/Users/me/notes  [sftp 3f2a…]
  local:  watching 12 directories
  remote: polling every 60 s
  backend: 2 commits not yet on the backend
  peer: connected via direct at mac-mini.local:4242
```

A server that is unreachable does not stop the folder. It opens, captures,
verifies, serves its peer and reports what it owes; the backend is contacted
when something needs it rather than when the folder is opened, so a dead server
costs delivery and nothing else. `syncr sync` says `provider unavailable, will
retry` and commits anyway, and when the server returns the owed commits go up
with no new edit. The one command that does need it is `syncr repo checkpoint`,
which exists to write to the server, and it says so.

Commits that arrive from the backend are forwarded to the peer as well, so a
third device that publishes only to the server reaches a device that has no
backend of its own. A hybrid root that was attached part-way through a history
cannot vouch for what came before it started retaining, and says so in the
status notes rather than offering a partial history to a peer.
