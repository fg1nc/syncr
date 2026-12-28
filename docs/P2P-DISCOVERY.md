# Finding a device and its offers

Direct synchronization works today once two devices know each other's address
and fingerprint ([direct P2P setup](P2P-CLI.md)). `syncr peer share` already
puts everything the second device needs into one `syncrp1:` string. What is
missing is the transport for that string: today it travels by QR code, chat
message or transcription.

Discovery replaces that carriage and nothing else. It is implemented as described here
(SYN-059 / SYN-060), and the web interface drives it
(SYN-061). It answers "which syncr
devices are on this network, and what are they offering right now", so a folder
shared on one computer appears on another as something to click. Every check
that decides whether a device may read a repository is unchanged: certificate
pinning, the owner's approval, the epoch proof and the passphrase.

## What discovery is not

An announcement is a **hint about a route**, never a grant. A device that
learns an address from a datagram still has to be approved on the offering
device, and still has to supply the passphrase locally to unlock anything.
Nothing in this document relaxes `PeerTls` pinning or the "no first-use
autoaccept" rule of ADR-023; the pairing channel of
[`PeerPairing`](../syncr-engine/src/main/java/io/fginc/syncr/engine/peer/PeerPairing.java)
remains the only way an unknown certificate is ever learned.

This matters because a datagram on a shared network is unauthenticated by
construction. Treating it as a hint means a forged one costs nothing: it can
point a device at an address, and the address either presents the expected
fingerprint or is refused.

## Presence and offers

A responding daemon publishes two different things, and the difference is the
whole privacy design.

**Presence** is continuous while discovery is enabled: a device label, a device
fingerprint and the peer port. Someone on the link learns that a syncr device
exists here and how to reach its endpoint, which is what any port scan would
tell them anyway.

**Offers** exist only while their owner arms one, per folder, with a stated
lifetime. An offer carries a user-chosen label in the clear and the folder's
`syncrp1:` invite **sealed under the repository's passphrase**, with the salt
beside it. Nothing about a folder is published unless someone has just asked
for it to be, and what a stranger can read when they do is the label.

Sealing the invite is [Syncany's answer](https://syncany.readthedocs.io/en/latest/security.html)
to the same problem — it encrypts its `syncany://` links with the repository
password precisely so they can travel over a channel nobody trusts — and
discovery is such a channel by construction. The device that is meant to join
already needs the passphrase to unlock anything, so requiring it here costs the
right person nothing.

The local path is never published. The label defaults to the folder's name and
is editable, so a folder that should appear as *Notes* rather than
`/Users/me/work/clients/acme/notes` can.

## Two networks, two mechanisms

Multicast does not cross a Tailscale tailnet: the tailnet is a routed mesh of
unicast addresses with no broadcast domain. One announcer cannot serve both, so
there are two send paths over one datagram format.

**On the local network**, a browsing device sends a probe to an
administratively scoped multicast group with TTL 1, and each responder answers
by **unicast** to the probe's source. Replies are never multicast, so an
offer's label reaches the device that asked and not the whole link.

**On a tailnet**, a browsing device enumerates the nodes from the local
Tailscale state (`tailscale status --json`) and sends the same probe by unicast
to each online node at the discovery port. A peer the daemon reports as offline
cannot answer, so a tailnet of thirty machines with three awake costs six
datagrams rather than sixty; when no peer claims to be online, every one of them
is asked, because a browse that trusted a missing field would find nobody. A personal
tailnet is small enough that this costs one datagram per node. Where the CLI is
absent, or for any other VPN, a configured host list does the same job:
discovery over a VPN is enumerate-and-ask, not listen-and-wait.

A responder needs no knowledge of either case. It binds the discovery port on
all interfaces, joins the multicast group where one exists, and answers
whatever arrives.

A device on both networks therefore answers twice, from two addresses. It is
one machine: a browse merges its answers, prefers the local link — the shorter
path, and the one that survives the tunnel being down — and names every route
it answered on, so `via=lan+tailnet` says both are open. Taking whichever
datagram arrived first would make the address in an invite depend on the
weather.

## The datagram

One fixed magic, one type byte, and bounded fields; a responder that cannot
parse a datagram drops it without a reply.

```text
PROBE     magic "syncrdisc1" | type=1 | deviceId[32] | nonce[16]
ANNOUNCE  magic "syncrdisc1" | type=2 | deviceId[32] | nonce[16] | port u16
          | pairing u16 (0 when no window is open)
          | label (u8 length, <= 64 bytes UTF-8)
          | offers (u8 count, <= 8)
              label  (u8 length, <= 64 bytes UTF-8)
              salt[16]
              sealed (u16 length, <= 540: nonce[12] | AES-256-GCM of the invite)
```

The nonce is echoed from the probe so a reply cannot be replayed from an
earlier exchange into a later browse; an unsolicited announce carries zeroes.
The pairing port is where an introduction goes while its owner holds a window
open. Without it a joining device would still be reading a number off the other
screen, which is the transcription discovery exists to end.
A datagram is capped at 1200 bytes to stay inside an ordinary path MTU, and a
responder with more offers than fit sends what fits and says so in its status
rather than fragmenting.

An unsolicited announce is multicast when an offer is armed, so a browsing
screen fills without polling. It carries **no offer entries** — a listener that
is interested probes and gets the detail by unicast.

The key is Argon2id over the passphrase and the published salt, then HKDF for
domain separation. It is derived **when the offer is armed**, never when a
datagram arrives: 64 MiB of key derivation per probe would make every responder
a CPU amplifier for anyone able to send one. Each reply is then an AES-GCM seal,
which matters because the invite differs per asker. The device id and the label
are authenticated but not encrypted, so a sealed offer cannot be replayed under
another device's announcement or relabelled to look like a folder it is not.

A 59-byte probe must not buy a 1200-byte reply from a spoofed source either. A
responder answers a given source address at most once per second, and a reply
without armed offers is around a hundred bytes; the amplification window is
open only while a window is armed, which is minutes at a time and deliberate.

## Sharing and joining

The armed offer and the pairing window are the same window. Arming an offer is
what the owner does; everything after it happens on the other device.

```text
# computer A
syncr peer discover on
syncr peer offer ~/notes --label Notes --for 300

# computer B
syncr peer browse
#   device=<fingerprint> label=mini address=100.x.y.z:4242 via=tailnet pairing=100.x.y.z:51393
#     offer=Notes sealed
syncr peer browse --passphrase-file ~/notes.pass
#     offer=Notes invite=syncrp1:...
syncr peer enroll ~/notes --invite syncrp1:...
syncr peer introduce ~/notes --address 100.x.y.z:51393 --peer-device <fingerprint>

# computer A
syncr peer pending                     # the fingerprint B is showing
syncr peer confirm <fingerprint>

# computer B
syncr peer join ~/notes --invite syncrp1:...
```

Every value in those commands was read out of one browse. The terminal keeps them
apart, because each is resumable by hand and two of them need no daemon at all.

The web interface folds the first two into one act, and stops there. Its nearby
panel browses, its share control arms an offer per folder with a label and a
lifetime, and its adopt form takes a local folder and the passphrase, enrols,
introduces, and then prints the fingerprint it introduced as. What happens next
is the same `peer confirm` the terminal does, on the same pending list — the
interface adds no approval of its own, and every adoption it starts is visible
and revocable from the CLI. The join is a second, deliberate click after the
approval lands, because a form that waited on it would turn the one act a person
has to perform into a spinner.

Two things the interface needs are not things a control verb can carry. An offer
is sealed under the repository's passphrase and the verbs name a passphrase
*file*, since a path is the only thing that crosses a control socket; a browser
form has characters instead. And `peer enroll` and `peer introduce` have no
control verb at all. Both are answered the same way: the interface runs inside
the daemon's own process, so it calls in (ADR-080, ADR-081) rather than writing a
secret out to a temporary file or widening the control vocabulary for a CLI that
does not need it.

B's passphrase never leaves B. It unlocks the bootstrap A serves over the
restricted, authenticated session, which is why an offer pointed at a hostile
device fails to unlock rather than leaking anything.

A's confirmation stays. It is one click, it is where the fingerprint on the two
screens is compared, and it is the difference between "a folder was offered on
this network" and "this device may read it". An unattended variant — a short
code shown on A and typed on B, proved in the introduction — would remove it,
and is deliberately left for later rather than made the default.

**A window must survive a stranger.** While the address travelled by hand, only
the intended device knew where to introduce itself. Once an armed offer says so
on the network, the first introduction is no longer necessarily the right one,
and a stranger who introduced first must not consume the window. The runtime
already accepts on the same socket until the window expires or an approval
closes it, keeping up to sixteen introductions, so this is a property to hold
rather than a change to make: it now has a test of its own, because discovery is
what makes it load-bearing.

## What an observer learns

With discovery enabled and nothing offered: that a syncr device is here, its
label, its device fingerprint and its peer port.

While an offer is armed, anyone who asks additionally learns its label, its
salt and the sealed bytes. The repository id, the object size, the epoch, the
bootstrap hash and the address are inside the seal, and the passphrase is what
opens it. A stranger therefore learns that this device offers something called
Notes.

Offers stay armed, short and per-folder even so. Sealing protects what the
offer says; it does not make a standing directory of every folder a device
syncs into a good idea, because the labels would still be there for anyone who
asks and an armed window is also an open pairing window.

With discovery disabled, which is the default, the daemon does not answer.

## Configuration

`peers.properties` gains a discovery section, owner-only like the rest of it:

```properties
discover.mode=false        # false until 'syncr peer discover on'
discover.port=4243
discover.group=239.255.42.43
discover.group6=ff02::42:43
discover.label=            # defaults to this host's name
discover.tailscale=true    # ask the local Tailscale daemon which nodes exist
discover.hosts=            # comma-separated, for any VPN or a fixed list
```

An offer is never persisted as configuration: it lives for its stated duration
and dies with it, including across a daemon restart.

The commands are thin: `syncr peer discover on|off`,
`syncr peer browse --for --passphrase-file`,
`syncr peer offer <folder> --label --for --passphrase-file`,
`syncr peer offers` and `syncr peer revoke <folder>`. Both passphrase options
name a file: the path crosses the control socket, as it already does for every
root the daemon opens, and the secret is read by the side that needs it.
`peer offer` falls back to the passphrase file its root was registered with, so
the usual case stays one command. Each is one daemon control command —
`peer-discover`, `peer-browse`, `peer-offer`, `peer-offers`, `peer-revoke` — so
the web interface will drive the same path as the terminal and add no approval
of its own. `syncr peer status` reports whether discovery is answering and what
is currently offered.

Turning discovery on or off updates the UDP responder while the TCP listener
and active peer transfers keep running. Turning it off withdraws the offers
and closes the pairing window.

Browsing does not require answering. A device can look without announcing
itself, which is why `peer browse` works with discovery off.

## Deliberately out of scope

- **The relay is not a directory.** Publishing offers through it would put
  labels and repository ids in front of an operator who [by
  contract](RELAY.md) sees neither.
- **No third-party discovery dependency.** Only syncr speaks this protocol, so
  browser-visible service records buy nothing, and a hand-written responder
  keeps the native image free of reflection configuration.
- **No NAT traversal and no internet-wide discovery.** A device that is not on
  the link or the tailnet is reached by relay or by an address, as today.
