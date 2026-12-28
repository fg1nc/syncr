# Sharing a repository with a second device

A repository already on a backend can be joined from another device with one
string instead of four values read aloud. `syncr share` prints it, and
`syncr connect --invite` consumes it.

This is about the backend you already have. It is not peer-to-peer: both
devices still reach each other through the repository on SFTP, WebDAV,
FTP/FTPS, Dropbox or a filesystem path. Direct device-to-device synchronization
is [P2P-CLI.md](P2P-CLI.md), and it is a separate kind of repository today.

## Sharing

```text
syncr share --folder ~/notes
```

It prints one line beginning `syncr1:` and a reminder of what that line does
and does not contain. The value is a single token of URL-safe characters, so it
survives a chat message, a note, or a QR code without escaping.

Add `--qr` to draw it as a QR code in the terminal:

```text
syncr share --folder ~/notes --qr
```

Scan it from a light background. The symbol is drawn with dark modules dark, so
a dark terminal theme shows it inverted and most readers refuse that. The
printed string is always there as well, and pasting it is the fallback whenever
a camera will not settle: readers differ in how forgiving they are, and a small
fraction of symbols that are perfectly valid still defeat a weak one.

By default it does not carry the passphrase. The second device asks for it, and
you tell the person by some other means. That keeps the code useless on its own
to anyone who photographs a screen.

```text
syncr share --folder ~/notes --with-passphrase --passphrase-file ~/.config/syncr/notes.pass
```

With `--with-passphrase` the code is sufficient on its own. It is then
equivalent to handing over the repository: anyone who reads it can decrypt
everything, it cannot be revoked, and it does not expire. Send it the way you
would send the passphrase, and prefer the default when the screen is visible to
anyone else.

## Joining

```text
syncr connect ~/notes --invite syncr1:...
```

The invite supplies the backend, where the repository sits, and the repository
id, so `--backend`, `--location` and `--repository` are refused alongside it.
Everything else still applies: `--identity` and `--known-hosts` for SFTP,
`--credentials-file` for a provider password, and `--passphrase-file` if the
invite does not carry the passphrase or you would rather not paste it.

## What an invite never carries

Only the fields that locate the repository travel. Never your SSH private key
path, your known-hosts file, a trust store, or provider credentials. Those
belong to the machine holding them and would be meaningless, or dangerous,
somewhere else. The joining device authenticates to the backend itself: it signs
in to Dropbox itself, and presents its own SSH key. A Dropbox app key does travel:
it is public, and an app limited to its own folder is the only one that sees the
repository in it.

The list of shareable fields is an allowlist per backend, so a provider setting
added later stays out of invites until someone decides it belongs there. That is
the safe direction for a value that might turn out to be a credential.

## If an invite does not work

- **"invite is damaged; copy the whole value."** The code carries a checksum, so
  a truncated or altered value is refused outright rather than decoded into
  something subtly wrong. Copy the whole line, including the `syncr1:` prefix.
  Without that check a cut-off code would decode into a shorter passphrase and
  fail later as a wrong passphrase, which sends you looking in the wrong place.
- **"not a syncr invite."** The value does not start with `syncr1:`. A future
  format will use a different prefix and be refused by name rather than
  misread.
- **The repository is not found.** The invite locates it correctly, but this
  device may not be able to reach or sign in to the backend yet. Check the
  provider credentials on this device first.
