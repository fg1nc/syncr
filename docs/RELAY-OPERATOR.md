# Running a relay

Two devices that can each reach the internet still cannot always reach each other. A
relay fixes that by having both dial out to a server that copies bytes between them.
This is how to run one.

The contract the relay implements is [RELAY.md](RELAY.md); this is the operational
half. Setting one up on the client is
[P2P-CLI.md](P2P-CLI.md#when-neither-device-can-dial-the-other).

## What you are taking on, and what you are not

The relay carries a peer session it cannot read. The two devices authenticate each
other end to end inside the tunnel and everything within it stays encrypted, so
running a relay does not make you a member of anyone's repository and does not give
you access to a single file. You cannot read the contents, and you cannot join.

What you can do is see who talks to whom and when. The relay necessarily observes
source and destination addresses, the repository and pair identifiers, connection
times and byte volumes. It is live-only: nothing is stored, so it cannot hold a
change for a device that is offline, and a relay outage stops new routes rather than
losing data. Say this plainly to anyone you relay for.

You can also deny service, by stopping, by refusing to issue, or by revoking. That is
the whole of the power the role carries.

## What a relay does not do

Read this before promising anything, because each of these is a question operators
get asked and the answer is no.

- **It does not store and forward.** Both devices must be online at the same time.
  There is no queue, no spool and no mailbox: a change waits on the device that made
  it, not on the relay. Two devices that are never awake together never sync, with or
  without a relay.
- **It does not find devices for you.** There is no directory and no discovery. A
  device reaches exactly the one partner its credential names, for the one repository
  it names.
- **It does not pair devices.** Joining a repository (`syncr peer join`) fetches the
  approved bootstrap from the other device directly, so the two have to meet once
  without the relay — on a LAN, over a VPN, or with a temporary port forward. After
  that the relay carries the ongoing sync.
- **It does not survive its own restart.** Registrations, route tokens and forwarding
  buffers are in memory. A restart ends every live route and the devices reconnect;
  nothing is recovered, because nothing was kept.
- **It does not hold a route open for a device whose partner is absent.** A device
  admitted alone waits, and its registration expires after 30 seconds; the client
  retries until the other arrives.

## License

The relay is free of charge but not open source. You may run it for yourself, inside
your organization, including for commercial work, and for people you know. You may not
sell it, pass it on or offer it as a paid service: whoever wants one downloads it from
the syncr releases. The full terms are in `LICENSE` in the archive. The
[protocol](RELAY.md) is public, and you may write your own relay.

## Install

Take the release tarball for the host's architecture and its checksum, verify it, and
run the installer inside it. The archive carries its own Java runtime, so the host
needs no JDK.

```sh
sha256sum -c syncr-relay-0.1.0-linux-x86_64.tar.gz.sha256
tar xzf syncr-relay-0.1.0-linux-x86_64.tar.gz
sudo sh syncr-relay-0.1.0/install.sh
```

That installs into `/opt/syncr-relay`, creates `/etc/syncr-relay` and the
`syncr-relay` system user, writes `/etc/systemd/system/syncr-relay.service`, and
copies `relay.conf` and `relay.env` from the shipped examples without overwriting
either. `--home`, `--config` and `--user` move those; `--no-service` skips the unit.

The service does not start yet: it has no certificate and no operator key. The next
three sections make them.

## Ports, DNS and the firewall

- **One inbound TCP port**, the one in `listen`. Both devices dial out to it, so it
  has to be reachable from the internet. 8443 is the example throughout; any port
  works, because the client is told the port along with the address.
- **A name, or not.** Clients pin the certificate's public key, not a hostname and not
  a public authority, so a bare IP address in `syncr peer relay add --address` is
  fine. A name is worth having anyway: it is what lets you move the relay to another
  host without reissuing every credential.
- **TLS terminates in the relay.** Do not put a proxy in front of it. The relay serves
  TLS 1.3 with ALPN `syncr-relay/1` and the client checks the certificate's
  SubjectPublicKeyInfo hash against the `relayId` in its credential; anything that
  re-terminates TLS presents a different key and every device refuses it. A layer-4
  forward (DNAT, or a TCP load balancer that does not terminate) is fine.
- **The health port stays private.** Bind `health` to `127.0.0.1` and scrape it from
  the host. It serves no secrets, but it is an operational surface with no
  authentication.
- **Firewall**, with the two common front-ends:

```sh
# nftables
nft add rule inet filter input tcp dport 8443 ct state new accept
# ufw
ufw allow 8443/tcp
```

A port below 1024 needs a capability the unit deliberately does not grant. Either
listen high and redirect (`nft add rule inet nat prerouting tcp dport 443 redirect to
:8443`), or add a drop-in that grants it:

```sh
systemctl edit syncr-relay     # [Service] / CapabilityBoundingSet=CAP_NET_BIND_SERVICE
                               #            AmbientCapabilities=CAP_NET_BIND_SERVICE
```

## The TLS certificate

The relay needs a TLS key and certificate under the alias `relay`. Because clients pin
the public key rather than an issuer, a self-signed certificate is exactly as good as
a bought one, and renewing with the same key changes nothing for any device.

```sh
sudo /opt/syncr-relay/versions/0.1.0/runtime/bin/keytool \
  -genkeypair -alias relay -keyalg EC -groupname secp256r1 -sigalg SHA256withECDSA \
  -dname "CN=relay.example.org" -validity 3650 \
  -storetype PKCS12 -keystore /etc/syncr-relay/relay.p12
sudo chgrp syncr-relay /etc/syncr-relay/relay.p12 && sudo chmod 640 /etc/syncr-relay/relay.p12
```

`keytool` comes from the runtime in the release, so this needs no JDK either. Put the
password you chose in `/etc/syncr-relay/relay.env`, which is the only place it belongs:

```sh
printf 'SYNCR_RELAY_KEYSTORE_PASSWORD=%s\n' "$password" | sudo tee /etc/syncr-relay/relay.env
sudo chmod 640 /etc/syncr-relay/relay.env && sudo chgrp syncr-relay /etc/syncr-relay/relay.env
```

**Replacing the key replaces the relay's identity.** The `relayId` devices pin is the
hash of this certificate's public key, so a new key means reissuing every credential.
Keep the key when you renew.

## The operator key

Admission is a signature. The relay admits a device because a credential says so and
the signature on it verifies under a key the relay pins, so that key is the whole of
your authority as an operator.

```sh
sudo /opt/syncr-relay/bin/syncr-relay keygen --out /etc/syncr-relay
```

It writes `issuer.key`, owner-only, and `issuer.pub`, and prints the two things you
need afterwards: the `issuer-key-id` for the configuration, and the base64 public key
each device passes to `syncr peer relay add`.

Keep `issuer.key` on the relay host and nowhere else. Anyone holding it can admit any
device to your relay. Replacing it invalidates every credential issued from it, which
is the recovery path if it leaks and the reason `keygen` refuses to overwrite one.

## Configuration

Everything except the password lives in `/etc/syncr-relay/relay.conf`. The names are
the `serve` options without their dashes, so `syncr-relay --help` is the reference, and
`relay.conf.example` in the release is the annotated version of this:

```text
version = 1
listen = 0.0.0.0:8443
health = 127.0.0.1:8444
keystore = /etc/syncr-relay/relay.p12
issuer-key = /etc/syncr-relay/issuer.pub
issuer-key-id = <the 32 hex characters keygen printed>
```

`version` says which shape the file is written in; a relay refuses a version it does
not read rather than guessing. An unknown name is refused with its line number, and so
is a name with no value: a setting that silently did nothing is the failure this
avoids. The file is read once, at startup, so every change needs a restart.

A command-line option still works and wins over the file for that one name, which is
how to try a limit without editing the deployed file.

## Running it under systemd

```sh
sudo systemctl enable --now syncr-relay
systemctl status syncr-relay
journalctl -u syncr-relay -f
```

The unit runs as `syncr-relay`, reads the configuration and the keys, and writes
nothing: `ProtectSystem=strict`, `ProtectHome`, `PrivateTmp`, an empty capability set
and no write access to its own installation. If it refuses to start, the reason is on
its first line of output — every refusal names the option or file at fault.

By hand, for a host without systemd or while trying something out:

```sh
export SYNCR_RELAY_KEYSTORE_PASSWORD=...
/opt/syncr-relay/bin/syncr-relay serve --config /etc/syncr-relay/relay.conf
```

`syncr-relay --help` lists the daemon's options with their defaults, and
`syncr-relay serve|keygen|issue --help` does the same per command.

## Issuing a credential

A device is admitted for one repository, with one partner, for a bounded time.
Credentials are issued in reciprocal pairs, because the relay joins two channels by
the pair identifier they both carry: halves minted separately could never meet.

Collect three values first. Each device's fingerprint comes from `syncr peer
identity` on that device, and the repository id from `syncr peer status`.

```sh
sudo /opt/syncr-relay/bin/syncr-relay issue \
  --issuer-key /etc/syncr-relay/issuer.key \
  --issuer-pub /etc/syncr-relay/issuer.pub \
  --key-id <the same 32 hex characters> \
  --keystore /etc/syncr-relay/relay.p12 \
  --repository <32 hex characters> \
  --device <64 hex characters> \
  --peer-device <64 hex characters> \
  --valid-for PT24H \
  --out ./credentials
```

It writes two files, one per device, each named after the device it belongs to. Give
each to its own device over a channel you trust, and have the owner add it with
`syncr peer relay add`. Both need theirs before either can reach the other.

`--keystore` is read only to derive the relay identity the clients pin, so that the
value in the credential cannot drift from the certificate the device will actually
meet. Pass `--relay-id` instead if you are issuing somewhere the keystore is not.

## Expiry, renewal and revocation

A credential cannot be recalled once handed over. Only its expiry bounds the damage
if it leaks, which is why the default is a day and why more than ninety is refused.
Issue short ones and issue them again; renewal is the same command, and a device
picks up the new file with `syncr peer relay add`, replacing what was there. Its
daemon can stay up: the new credential is imported and used on the next connection
it makes, not on the link it already holds.

Before the expiry matters to anyone: a credential that runs out mid-session does not
interrupt it, and the next route needs a current one. A device whose credential has
expired reports it locally as a configuration error rather than as a refusal from
you.

To cut off a device before its credential expires, add its credential id to
`relay.conf` and restart. The id is in the credential file.

```text
revoked-credential-id = 0123456789abcdef0123456789abcdef
```

Revoking stops new routes; it does not end a live one, does not retire the device from
the repository, does not remove its approval on the other device, and touches no
history. Those are the repository owner's to do, and they are described in
[P2P-CLI.md](P2P-CLI.md).

## Limits, and what they cost

Every limit is a ceiling on what one pair of devices can take from the others. The
defaults are deliberately low; raise one when you know which one is biting.

| Setting | Default | What happens at the ceiling |
| --- | --- | --- |
| `max-channels` | 1024 | A further connection is closed before registration, counted as `RESOURCE_LIMIT`. Two channels make one route, so this is 512 pairs. |
| `max-buffer` | 262144 | Per direction. A reader slower than its writer stalls rather than making the relay hold more; the route then ends on the idle bound. |
| `registration-ttl-seconds` | 30 | A device waiting alone is refused `SESSION_EXPIRED` and retries. It does not affect a route that has formed. |
| `idle-timeout-seconds` | 90 | A route with no bytes either way closes. Raise it if devices with long pauses between edits keep reconnecting. |
| `route-lifetime-seconds` | 3600 | Every route closes at this age even while busy, and the devices reconnect. |
| `registration-attempts-per-minute` | 3 | Per credential, so a device with credentials for two repositories gets one allowance each. Retrying faster is refused; this is what stops a misconfigured client from becoming a flood. |
| `max-bandwidth-bytes-per-second` | 16777216 | Per route, both directions together. The relay reads more slowly, so the devices slow down and the route stays open; no byte is lost. It bounds a route's speed, not its monthly volume. The minimum is 65536. |

`control-bytes` is fixed at 16 KiB and is not configurable: it is a protocol ceiling,
not a policy. The refusal codes and the counter each limit moves are recorded in
[security/SYN-055.md](security/SYN-055.md).

## Bandwidth, and what it costs you

Everything two devices sync crosses the relay twice — in from one, out to the other —
so your egress is roughly the volume they exchange. The relay adds no compression and
no deduplication of its own; what it carries is what the peer session sends, which is
already compressed and encrypted.

Plan from the folders, not from the relay: a pair that syncs 1 GB a month costs you
about 1 GB in and 1 GB out, plus whatever they re-send after a route ends. On a metered
host that is the number to put in front of yourself before agreeing to relay for
anybody. `syncr_relay_bytes_in_total` and `syncr_relay_bytes_out_total` are the
measured version once it is running, and they reset when the process does.

The relay holds no repository, so its disk stays flat. Its memory is bounded by
`max-channels` × `max-buffer` in the worst case; with the defaults that is a few
hundred megabytes of forwarding buffers at full occupancy.

## Logs and metrics

```sh
curl -fsS http://127.0.0.1:8444/healthz    # the process is up
curl -fsS http://127.0.0.1:8444/readyz     # it is serving
curl -fsS http://127.0.0.1:8444/metrics | grep syncr_relay_
journalctl -u syncr-relay --since -1h
```

Neither the logs nor the metrics contain credentials, keys, filenames or any tunnel
byte; refusals appear as protocol result codes. That is a property the relay is tested
for, not a convention.

- `syncr_relay_routes_active` — pairs currently joined.
- `syncr_relay_rejected_code_total{code=...}` — refusals by reason. **Look here first
  when someone says they cannot connect**: it distinguishes an expired credential from
  a revoked one from a device that is dialling the wrong relay.
- `syncr_relay_channels_expired_total{state="pending"}` — devices that waited for a
  partner who never came. Not an error: the relay needs both at once.
- `syncr_relay_channels_expired_total{state="streaming"}` — routes ended by the idle or
  lifetime bound. Rising with nobody complaining usually means the idle bound is
  shorter than the pauses between the folders' edits.
- `syncr_relay_bytes_in_total`, `syncr_relay_bytes_out_total` — what you are paying for.
- `syncr_relay_throttled_seconds_total` — time spent holding routes at
  `max-bandwidth-bytes-per-second`, summed over channels. Rising while someone reports a
  slow sync means that limit is what slows it.

## Restart, upgrade and rollback

Restarting is safe and cheap. The relay keeps nothing on disk, so a restart ends live
routes and the clients reconnect with fresh tokens; no payload is lost, because none
was ever held.

```sh
sudo systemctl restart syncr-relay
```

An upgrade is two steps, and the first one is safe to run while the relay serves:

```sh
tar xzf syncr-relay-0.2.0-linux-x86_64.tar.gz
sudo sh syncr-relay-0.2.0/install.sh          # installs beside the running version
sudo systemctl restart syncr-relay            # the cutover
```

The installer keeps each release in `versions/<version>` and points a shim at the
current one, so the unit never names a version. It never touches `relay.conf`,
`relay.env`, the keystore or the issuer key, and it tells you when a release reads a
setting your file does not have — or stops reading one it does.

Going back is the same shim:

```sh
sudo sh syncr-relay-0.2.0/install.sh --rollback 0.1.0
sudo systemctl restart syncr-relay
```

## Checking it works

```sh
curl -fsS http://127.0.0.1:8444/healthz
curl -fsS http://127.0.0.1:8444/metrics | grep syncr_relay_
```

On the devices, `syncr peer status` names the route in use, so `connected via relay`
is the confirmation you are looking for. `connected via direct` means the two found
each other without you, which is the preferred outcome and not a failure of anything
here.

Two things about that line are worth knowing before you read it as gospel. Only the
device that dialled names a route: the one that accepted the connection says `connected`
alone, and a device whose relayed link was replaced by an inbound direct one goes on
saying `connected via relay`. And when a pair has settled on the relay, fixing the
direct path does not by itself move them off it — a device with no address of its own
keeps the relay as its only way out, and the live link it holds there is not replaced by
an incoming direct connection. Restart the listening device first, wait until its port
answers, then restart the other: the dialling device tries the address before the relay,
so the pair comes back direct. `syncr_relay_routes_active` dropping to zero is how you
confirm it from your side.

Every published archive was installed and tested before its release: two devices synced
through it with direct connectivity taken away, returned to a direct route, and recovered
after the relay was killed. The first recorded run is in [probes/SYN-056.md](probes/SYN-056.md).
