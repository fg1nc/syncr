# Provider setup and quick-start

All providers use the same `init`, `connect`, `sync` and `verify` commands. Each new repository receives its own random directory beneath the configured location. Keep the repository location, local `.syncr` state, credentials and passphrase files outside the synchronized tree.

Install with `./gradlew :syncr-cli:installDist` and use `syncr-cli/build/install/syncr/bin/syncr` with Java 25, or use the installation instructions in [README.md](../README.md). Examples below assume the installed `syncr` command. Prepare an owner-only passphrase file at `/secure/repository-passphrase.txt`. Prepare provider credentials in a separate owner-only properties file; use a text editor or your credential-management tooling rather than placing passwords in shell arguments.

## Filesystem

Create a repository parent directory that every participating client can read and write. Use a local disk for the reference setup; a network mount has its own availability and flush semantics. A drive formatted as exFAT or FAT works too, a little slower because it has no hard links. Do not select a path inside the watched folder.

```sh
syncr init /work/client-a --backend filesystem --location /srv/syncr-repositories --passphrase-file /secure/repository-passphrase.txt
syncr sync --folder /work/client-a --passphrase-file /secure/repository-passphrase.txt
```

## SFTP

Provision an SSH account with SFTP access and a writable remote directory. Verify the server host-key fingerprint through a trusted channel and place the verified key in a known-hosts file. Unknown host keys are refused; do not bypass the check to make setup pass. Authenticate with a private key (`--identity`) or put `password=...` in the credentials file. An encrypted private key uses `keyPassphrase=...` there.

```sh
syncr init /work/client-a --backend sftp --location sftp://syncr@server.example/srv/syncr --known-hosts /secure/known_hosts --identity /secure/id_ed25519 --credentials-file /secure/sftp.properties --passphrase-file /secure/repository-passphrase.txt
```

The repository's `docker/compose.yaml` includes a disposable OpenSSH service on loopback port 2222 for testing. Its public test password is not a production credential.

## WebDAV

Provision a writable DAV collection and an account permitted to list, read, create and update resources. For Nextcloud, use the user's DAV files URL and an app password when account policy requires one. Use HTTPS; plain HTTP is accepted only on loopback for controlled tests. A private CA can be supplied as a PKCS12/JKS trust store with `--known-hosts`; the flag currently serves as the TLS trust-store option for WebDAV/FTPS. Put `password=...` and, if required, `trustStorePassword=...` in the credentials file.

```sh
syncr init /work/client-a --backend webdav --location https://syncr@cloud.example/remote.php/dav/files/syncr/repositories --credentials-file /secure/webdav.properties --passphrase-file /secure/repository-passphrase.txt
```

Redirects are reported so you can configure the final DAV URL. A browser's folder-view URL is not necessarily a DAV endpoint. The controlled Nextcloud and Apache `mod_dav` setup is described in [STORAGE-PLUGINS.md](STORAGE-PLUGINS.md).

## FTPS

Provision an account and writable directory on a server supporting explicit `AUTH TLS` and protected data transfers (`PROT P`). Permit the server's passive data-port range through the firewall. The certificate must be trusted and match the hostname used in the location. Put `password=...` in the credentials file, and optionally `trustStorePassword=...` for a private trust store passed with `--known-hosts`.

```sh
syncr init /work/client-a --backend ftps --location ftps://syncr@ftp.example/repositories --credentials-file /secure/ftps.properties --passphrase-file /secure/repository-passphrase.txt
```

The server must not require TLS session reuse on data connections, which syncr does not support. A server that requires it accepts the login, then refuses the first listing or transfer, often with reply 522. In vsftpd, where it is the default, set `require_ssl_reuse=NO`; in ProFTPD, set `TLSOptions NoSessionReuseRequired`.

The client will not downgrade to plaintext if TLS or the protected data channel fails. A connection that authenticates but hangs on listing or transfer commonly needs passive-port/firewall configuration checked.

## FTP

Plain FTP is an explicit legacy choice: the login password travels unencrypted even though repository objects are encrypted. Provision the same directory/account/passive-port access as above. For a new CLI connection, including one made from an invite, pass `--allow-insecure-ftp` on this device. Existing profiles keep their original choice.

```sh
syncr init /work/client-a --backend ftp --allow-insecure-ftp --location ftp://syncr@legacy.example/repositories --credentials-file /secure/ftp.properties --passphrase-file /secure/repository-passphrase.txt
```

Servers may use reply 550 for both absence and denial. Syncr must never interpret that response as a file-deletion instruction; check account and directory permissions if expected objects remain unavailable.

## Dropbox

In the web UI choose **Dropbox**, then **Connect to Dropbox**. A tab opens on Dropbox, which calls syncr **YourSyncr**; allow access and come back. On the command line:

```sh
syncr dropbox login --credentials-file /secure/dropbox.properties
syncr init /work/client-a --backend dropbox --location /repositories --credentials-file /secure/dropbox.properties --passphrase-file /secure/repository-passphrase.txt
```

The login writes `appKey` and `refreshToken` to the owner-only file. Keep it out of issue reports. syncr's Dropbox app is limited to a folder of its own, inside `Apps` in the account, and the location is a path in that folder. Every device signs in to the **same** Dropbox account: the folder of another account is another folder.

While it waits, syncr listens on this computer only, on port 28417, 28418 or 28419, for at most ten minutes. If the three are taken, or with `--paste-code` for a computer without a browser, Dropbox shows a code to paste instead.

A revoked grant requires signing in again. A 429 upload response leaves the publication pending; wait for the reported delay before retrying.

### A Dropbox app of your own

Use one to reach a folder shared between accounts, or to keep syncr's app out. Create a scoped app in the [App Console](https://www.dropbox.com/developers/apps) with the permissions `files.metadata.read`, `files.content.read` and `files.content.write`. Prefer App Folder access; choose Full Dropbox only when a shared folder needs it. Then give its public app key, never its secret, with `--app-key` or under **More options** in the web UI. Dropbox shows a code to paste. An invite carries the app key, because another app does not see the same folder. See the [official OAuth guide](https://developers.dropbox.com/oauth-guide).

## Connect a second client and verify

Use the repository identifier printed by `init`, the same backend and **parent** location, and the same repository passphrase. Supply the provider options/credentials appropriate to the chosen backend. For example:

```sh
syncr connect /work/client-b --backend webdav --location https://syncr@cloud.example/remote.php/dav/files/syncr/repositories --repository REPOSITORY_ID --credentials-file /secure/webdav.properties --passphrase-file /secure/repository-passphrase.txt
syncr sync --folder /work/client-b --credentials-file /secure/webdav.properties --passphrase-file /secure/repository-passphrase.txt
syncr verify --folder /work/client-b --credentials-file /secure/webdav.properties --passphrase-file /secure/repository-passphrase.txt
```

Keep each client's `.syncr` state private to that client. Copying a live state database is not how to add another device. First verify a disposable two-client repository before selecting a production location.

## Act on errors

| Failure | Next step |
|---|---|
| `AUTH_REQUIRED` | Refresh the password/token or repeat Dropbox login; retry with the updated credentials file. |
| `FORBIDDEN` | Grant the configured account access to the repository directory/collection. |
| `QUOTA_EXCEEDED` | Free provider space or raise its quota; retry the pending publication. |
| `RATE_LIMITED` | Wait at least the reported `retryAfter` delay, and reduce concurrent writers if repeated. |
| `RETRYABLE_TRANSPORT` | Check connectivity, server health, SSH/TLS trust and passive data ports; retry. |
| `NOT_FOUND` | Allow eventual visibility; check location/permissions if it persists. Never delete local files to match a failed listing. |
| `INTEGRITY_FAILURE` | Preserve local files and the pending job. Inspect or restore damaged remote objects; do not reuse an object name with new bytes. |
| `INVALID_CONFIGURATION` / `UNSUPPORTED` | Correct location/protocol/trust settings or install a compatible provider. |

Failed publications retain their outbox and frozen upload bytes. Reopening the workspace and retrying uses those bytes; correcting credentials or quota must not require deleting `.syncr` state. [Provider release evidence and commands](PROVIDER-RELEASE.md) distinguish local protocol tests from live Dropbox validation.
