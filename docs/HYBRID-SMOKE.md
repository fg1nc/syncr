# Two-computer hybrid smoke procedure

The JUnit suites drive both destinations inside one process, against a
filesystem backend, with both devices started by the same test. That proves the
delivery rules and nothing about two operating systems, a real SSH server, a
network that drops, or a person following the guide. This is the manual run for
SYN-050, and it is deliberately the P2P procedure plus a server.

Do [P2P-SMOKE.md](P2P-SMOKE.md) first, or at least know it: everything there
still applies, because a hybrid folder is a P2P folder that also publishes. This
document only adds what the second destination changes.

Record the result in [`probes/SYN-050.md`](probes/SYN-050.md), including what
did not work.

**Before the two machines, run it on one.**
[`tools/hybrid_smoke.py`](../tools/hybrid_smoke.py) drives all four scenarios
below against the real sshd in [`docker/compose.yaml`](../docker/compose.yaml),
with two daemons on one host, in about a minute:

```sh
docker compose -f docker/compose.yaml up -d ssh
python3 tools/hybrid_smoke.py \
    --syncr syncr-cli/build/install/syncr/bin/syncr \
    --evidence docs/evidence/hybrid-smoke.json
```

It is not a substitute for what follows — one host has one clock, one operating
system and no firewall between the devices — but everything it catches is
something you would otherwise find by hand, halfway through a two-machine run,
with the other machine's owner waiting. It found the SFTP session that never
reconnected; see [`probes/SYN-050.md`](probes/SYN-050.md). Point `--location`
and `--credentials-file` at the server you are about to use for the real run,
and it exercises that server instead of the container.

**The run itself is scripted too.**
[`tools/hybrid_two_computer.py`](../tools/hybrid_two_computer.py) is one process
per machine — `server`, `first`, `second` — meeting through the rendezvous the
P2P run uses. Each role does its own half of every scenario below and waits at
the barriers between them, so a machine that never got there fails as a timeout
naming what it waited for:

```sh
# on the server's machine
python3 tools/hybrid_two_computer.py server --bind <its tailnet address> --evidence server.json

# on the first device, which is the side that accepts the peer connection
python3 tools/hybrid_two_computer.py first --syncr <launcher> \
    --rendezvous <server>:45994 --address <its tailnet address> --evidence first.json

# on the second device
python3 tools/hybrid_two_computer.py second --syncr <launcher> \
    --rendezvous <server>:45994 --evidence second.json
```

Both devices refuse to start when the server, or the other device, turns out to
be this machine; `--allow-one-machine` downgrades that to a warning for
rehearsing the choreography, and a recorded result must not use it.
The maintainers also run it with a workflow on machines of their own, kept outside the
application.

Driving it by hand instead is still worth doing once, and the rest of this
document is that: the script cannot tell you that a step was ambiguous to read.

## What you need beyond the P2P run

An SSH server both machines can reach, with an account whose home directory has
room for the whole history of the folder under test. It does not need to be
fast, and it must not be either of the two devices: a server that dies with one
of them tests nothing that P2P alone does not already cover.

Record its operating system, its sshd version, the authentication method, and
whether the two devices reach it over the same path they reach each other. A
server on the same LAN as both machines and a server across the internet fail
differently, and only the second exercises latency against the direct route.

## Setup

On A, with the pair already synchronizing directly:

```text
syncr peer backend --folder ~/notes --backend sftp \
  --location user@server:/home/user/syncr --identity ~/.ssh/id_ed25519 \
  --known-hosts ~/.ssh/known_hosts --passphrase-file ~/.config/syncr/notes.pass
syncr status --folder ~/notes
```

The backend line reports how many commits it owes. Wait for it to reach zero
before touching B: what you want to test afterwards is delivery, not the
backfill.

Then the same command on B, pointing at the same location. B finds its own
repository already there and joins it as a second publisher. A location holding
a *different* repository is refused by name, which is worth provoking once, by
pointing B at a location you used for another folder.

## Scenarios

The P2P scenarios all still have to pass. These are the ones the server adds.

### 1. Asynchronous catch-up

Shut B down entirely, not just its daemon. On A, make three changes, and wait
for `syncr status` to report the backend owing nothing. Now shut A down too.

Start B. Make no edit anywhere.

Label: `hybrid-catch-up`.

Expected: B converges to A's state with A switched off for the whole of it.
This is the property that does not exist without a server, so a pass here is
the point of the whole work package. Check `syncr peer status` on B as well:
the peer route must be reported as unreachable rather than quietly pretending
it delivered.

### 2. Server outage

Stop sshd, or block its port on both devices. Edit on A and on B, with both
daemons running.

Label: `hybrid-server-down`.

Expected: the two devices converge with each other over the direct route while
the server owes work, `syncr status` names the reason on both, and `syncr
verify` reports the folder healthy rather than missing objects. Start sshd
again, make no edit, and the owed commits arrive. The count before you restore
the server must equal what arrives afterwards.

### 3. Recovery from the server alone

On a third machine, or on A after moving `~/notes` aside, rebuild from the
recovery kit:

```text
syncr repo rebuild ~/notes --kit kit.properties \
  --passphrase-file pass --credentials-file creds
```

Label: `hybrid-rebuild`.

Expected: the folder comes back as a hybrid root with a fresh actor, its
content matches what the server had, and it serves its peer again rather than
only the server. Anything captured while the server was unreachable is not
recovered, which is why scenario 2 ends by letting the server catch up.

### 4. A full server

Fill the server's filesystem, or set a quota below what the next commit needs.
Edit on A.

Label: `hybrid-full-server`.

Expected: the edit is captured and retained, the peer receives it, `syncr
status` names the quota, and `syncr verify` reports the folder healthy. Free
the space and the owed commits arrive with no new edit.

## What a pass does not cover

Two devices and one server on one tailnet is not a proof about a server run by
somebody else, about an SFTP implementation other than the one you used, or
about a history large enough to make the backfill interesting. Record which of
those your run did not exercise.
