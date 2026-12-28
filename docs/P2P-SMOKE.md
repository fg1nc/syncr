# Two-computer P2P smoke procedure

Every automated P2P scenario in the JUnit suites runs inside one machine, on
loopback, with both sides started by the same test. That is deliberate and it is
not sufficient: it cannot observe a real network interface, a firewall, two
operating system installations, two clocks, or the mistakes a person makes
typing the pairing values into a second terminal.

**The maintainers run this with a workflow** kept with the relay, outside the
application. It pairs a Linux machine with a macOS machine and drives every
scenario below, including the relay one, for which it deploys a relay on the
Linux machine and issues the credentials itself. The results of the run that closed
the P2P gate are in [`probes/SYN-049.md`](probes/SYN-049.md), and the relay run
that closed [SYN-043](probes/SYN-043.md)'s is recorded with it.

This document is the manual version, for two machines that are not in the runner
fleet. [`tools/p2p_smoke.py`](../tools/p2p_smoke.py) does the capture and the
comparison either way, so nobody has to eyeball a directory listing.

Record a manual result in [`probes/SYN-049.md`](probes/SYN-049.md) under "Real
two-computer evidence", including the gaps.

## What to record before starting

For each device: operating system and version, architecture, syncr version,
the address used for the peer listener, and how the two machines reach each
other (same LAN segment, or which VPN). `p2p_smoke.py record` captures the
first three automatically; the topology is the part only you know.

Direct P2P needs the POSIX durability profile, so both devices must be macOS or
Linux. A Windows device cannot host a retained P2P repository.

## Setup

Follow [P2P-CLI.md](P2P-CLI.md) once, on the two machines, to reach a paired
pair of daemons synchronizing one folder. Do not script it. Typing the
fingerprints and actors by hand is part of what this run is testing: if the
guide is wrong or ambiguous, this is where it shows.

Call the machines A and B below. Use a folder with at least one nested
directory and one file large enough to take more than one object.

## Scenarios

Each scenario ends with a capture on both devices and one `compare`. Use the
same `--label` on both sides; `compare` refuses two different labels, and it
refuses two captures from the same host, so a copy-paste slip cannot look like
a pass.

### 1. Initial bidirectional sync

Create files on A and different files on B before connecting them. Start both
daemons and wait for `syncr peer status` to stop reporting pending work.

```text
# on each device
python3 tools/p2p_smoke.py record --folder ~/notes --label initial-sync \
    --out evidence/<hostname>-initial-sync.json
# on either device, with both files present
python3 tools/p2p_smoke.py compare evidence/*-initial-sync.json
```

Expected: both devices hold the union of the two file sets, and neither
device's pre-existing files were removed to make the other's fit.

### 2. Offline edits

Stop the daemon on B. Make at least three successive changes on A, including
one overwrite of a file B already has and one deletion. Restart A's daemon
between two of them, so the changes have to survive a restart rather than
living in memory.

Start B's daemon and wait. Make no new edit on either side: the catch-up must
happen because B reconnected, not because something new was written.

Label: `offline-edits`.

Expected: B converges to A's current state, the deleted file is gone on B, and
the intermediate versions are still retrievable in history on both sides.

### 3. Concurrent conflict

Stop both daemons. On A, edit a shared file. On B, edit the same file
differently. For the edit/delete case, delete it on B instead. Start both.

Label: `conflict-edit-edit` and `conflict-edit-delete`.

Expected: both versions survive on both devices under the existing conflict
rules. `compare` is still the right check: the two devices must agree on the
same set of preserved versions. A scenario where one side silently keeps only
its own version is the failure this is looking for.

### 4. Restart recovery

While a large file is transferring, stop the receiving daemon hard, for
example with `kill -9`. Start it again and wait.

Label: `restart-recovery`.

Expected: the transfer resumes rather than restarting from zero, the file
arrives intact, and `syncr peer status` never reported the file as delivered
while it was still in flight.

### 5. Relay only, then back to direct

The scenarios above all use the direct route. This one takes it away: the two
devices reach each other through a relay neither of them runs, and then come
back off it. It needs a third thing, a relay one of you deploys following
[RELAY-OPERATOR.md](RELAY-OPERATOR.md), and the devices need their credentials
from whoever runs it.

Take the direct path away by moving A's listener rather than by pointing B at an
address that never existed: `syncr peer listen --address 127.0.0.1:<port>` on A
leaves the daemon running and the port it used answering nothing from outside.
Neither device forwards a port and B's stored address is left exactly as it was,
so the daemon still tries direct first every time and the relay is what makes
the link.

```bash
# on each device, once the operator has handed over its credential
syncr peer relay add --folder ~/notes --address <relay host:port> \
    --credential ~/Downloads/<device>.credential --issuer-key "MCowBQ…"
syncr peer relay list
```

Write a file on each device, restart both daemons, and wait for both to report
`connected via relay`. On a relay both devices dial out, so both name the route;
if either says `connected via direct`, the direct path is not actually closed and
the scenario is not testing anything.

Label: `relay-only`, then `relay-incremental` after an edit, a nested addition
and a deletion on each side.

```text
python3 tools/p2p_smoke.py record --folder ~/notes --label relay-only \
    --expect-route relay --out evidence/<hostname>-relay-only.json
```

`--expect-route` is the part that matters here: two folders converge the same way
whichever route carried them, so the capture is the only place that can tell a
relayed run from a direct one, and it fails rather than recording a pass.

The relay's own checks run the same shape on container networks that cannot route
to each other. That is the stronger test of "neither
device can dial the other" and the weaker test of everything else: one host, one
kernel, one clock.

Then put A's listener back on its real address, restart A first and B second, and
wait for B to report `connected via direct` — only the device that dials probes
back, and A, which has no address for B, stays where it is until B comes to it.
Label `relay-to-direct`, with `--expect-route direct` on B. A keeps reporting
`connected via relay`, because the route is named by the side that dialled and A
dialled the relay; that is not a failure and not the thing to check. Ask the relay
instead whether it is still carrying anything: `syncr_relay_bytes_in_total` on its
`/metrics` must stop growing once B is direct. Its channel count is the wrong
question — A's link is still one of them, and every restart adds another.

Expected: the folders converge over the relay in both directions, the relay's
operator sees byte counters and route counts but the devices' own content never
appears in them, and the pair leaves the relay on its own once the address
answers again.

### 6. Pairing without transcribing anything

The scenarios above assume the invite arrived by some other route. This one
tests [discovery](P2P-DISCOVERY.md): B learns everything it needs by asking the
network, and the only human act left is comparing a fingerprint.

```bash
# on A
syncr peer discover on
syncr peer offer ~/notes --label Notes --for 900

# on B, which may not have a daemon or even an identity yet
syncr peer browse
#   device=<fingerprint> label=mini address=100.x.y.z:4242 via=tailnet pairing=100.x.y.z:51393
#     offer=Notes sealed
syncr peer browse --passphrase-file ~/notes.pass
#     offer=Notes invite=syncrp1:...
syncr peer enroll ~/notes --invite syncrp1:...
syncr peer introduce ~/notes --address 100.x.y.z:51393 --peer-device <fingerprint>

# on A
syncr peer pending && syncr peer confirm <fingerprint>

# on B
syncr peer join ~/notes --invite syncrp1:... --passphrase-file ~/notes.pass
syncr daemon add ~/notes --passphrase-file ~/notes.pass && syncr daemon start
```

`via=` is the part a second machine tests and one machine cannot. Two daemons on
one host always answer over whichever interface the kernel picks to reach
themselves, so a single-host run proves the offer, the invite and the pairing
address but always reads `via=lan`. On two computers on a tailnet it must read
`via=tailnet`, and the address in the invite must be the `100.x` one: the
responder chooses it from the route back to whoever asked, which is what lets
the listener stay bound to a wildcard.

Then check what an unasked device sees. On a third machine, or on B before it
enrolls, `syncr peer browse` with A offering nothing must list A with no offer
line at all; with an offer armed it must show the label and `sealed`, and the
wrong passphrase must say so rather than producing an invite. With
`syncr peer discover off` on A it must not list A at all. Label
`discovered-pair` and record it as scenario 1 above, plus the `via=` each device
reported.

Expected: nothing is typed except the passphrase and the fingerprint comparison;
an offer disappears at its expiry and after `syncr peer revoke`; a device that
never armed an offer is discoverable but silent about its folders.

## Reading a failure

`compare` exits non-zero and names the differing paths. Three shapes are worth
separating:

- **Only on one device.** Something was not delivered, or was deleted on one
  side. Check `syncr peer status` on both for a pending or errored state before
  assuming loss.
- **Differs.** The same path holds different content. For a conflict scenario
  that may be correct, and the rules in [P2P.md](P2P.md) decide. For any other
  scenario it is a real divergence.
- **Converged but wrong.** Both devices agree on content you did not expect.
  `compare` passes and the scenario still failed. This is why each scenario
  above states what to expect rather than only "run compare".

## Known limits of this procedure

It is a smoke procedure, not a soak. It does not cover slow or lossy links,
clock skew, a third device, disk exhaustion on real hardware, or long-running
stability. The relay scenario closes the direct path by moving a listener, which
is a real refusal across a real network but not a middlebox dropping packets: a
link that fails slowly rather than at once is not covered here either. Disk exhaustion and fault injection are covered by the automated
suites instead, where the failure can be produced exactly.
