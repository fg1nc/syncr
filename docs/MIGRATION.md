# Changing repositories

Back up the recovery kit, passphrase and provider credentials separately before changing membership or keys. See [Recovery](RECOVERY.md) for a lost device.

## Members and retirement

Every device that knows the passphrase is a member; `syncr repo members` lists them with the epoch each last published in. To exclude a lost or stolen device, run on any other one:

```text
syncr repo retire <actor> --folder ~/notes --passphrase-file pass --new-passphrase-file new
```

The repository moves to a new epoch: a fresh random key, a new passphrase, and a membership record that fixes where the retired device's accepted history ends. Anything it publishes afterwards is rejected by everyone, and it cannot read anything published from then on. Each device you keep needs the new passphrase once, `syncr repo passphrase --folder ~/notes --passphrase-file new`; until then it keeps reading but stops publishing. A retired device that should come back joins again under a fresh identity with `syncr repo rebuild ~/notes --force`; its local files, including unsynced edits, are kept. What a retired device already downloaded stays with it, and its backend credentials are yours to rotate with the provider.

## Re-creation and migration

To reclaim everything a repository no longer needs, or to change its object size or its keys wholesale:

```text
syncr repo recreate --folder ~/notes --passphrase-file pass --new-passphrase-file new [--object-size 4194304] [--heads-only]
```

A fresh repository appears next to the old one, with every version, conflict and tombstone exported into it (`--heads-only` keeps only the current files) and every object re-uploaded under the new keys and size. This folder switches to it at once; every other device sees the pointer on its next sync, stops publishing, and switches with `syncr repo switch --folder ~/notes --passphrase-file old --new-passphrase-file new`, keeping whatever it had not published yet. `syncr repo recreate --finish` refuses automatic removal of the old namespace because the current protocol cannot prove that every retained client has switched. Retain the old repository and its recovery material. `--dry-run` shows what would be exported.
