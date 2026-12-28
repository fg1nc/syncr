# Testing with disposable data

Run these commands from the repository root. Keep the fixtures on loopback. Never use these public test credentials for a remote account.

## Test servers

`docker/compose.yaml` starts throwaway servers on this machine to try syncr against without touching a real account. Every service binds to 127.0.0.1 only; the password is public (`syncr` / `syncr-test`).

**SFTP** — OpenSSH on `127.0.0.1:2222`. It also mounts a small tmpfs at `/small`, which a test may fill on purpose (`tools/hybrid_smoke.py`) instead of filling this disk; it is empty again after a restart:

```text
docker compose -f docker/compose.yaml up -d
umask 077
fixture=$(mktemp -d)
printf 'password=syncr-test\n' > "$fixture/ssh-creds" && chmod 600 "$fixture/ssh-creds"
# init asks about the host key the first time and records it; --trust-host-key answers for you.
syncr init ~/tmp/notes --backend sftp --location sftp://syncr@127.0.0.1:2222/config/syncr \
    --credentials-file "$fixture/ssh-creds"
syncr sync --folder ~/tmp/notes --credentials-file "$fixture/ssh-creds"
ssh -p 2222 syncr@127.0.0.1 'ls -l /config/syncr/*'         # password syncr-test: only 1 MiB blobs
```

In the same shell, use the same temporary directory for the following checks.

**WebDAV** — Nextcloud (SabreDAV) on `127.0.0.1:8080` and Apache httpd `mod_dav` on `127.0.0.1:8081`. Nextcloud's first start takes about a minute. HTTPS is not required on loopback (`allowHttp` is set automatically for `127.0.0.1`):

```text
# wait until Nextcloud answers /status.php with installed:true
printf 'password=syncr-test\n' > "$fixture/dav-creds" && chmod 600 "$fixture/dav-creds"
syncr init ~/tmp/notes-nc --backend webdav \
    --location http://syncr@127.0.0.1:8080/remote.php/dav/files/syncr/notes \
    --credentials-file "$fixture/dav-creds"
syncr init ~/tmp/notes-httpd --backend webdav \
    --location http://syncr@127.0.0.1:8081/dav/notes \
    --credentials-file "$fixture/dav-creds"
SYNCR_LIVE_WEBDAV=1 ./gradlew :syncr-storage-webdav:test :syncr-cli:test --tests '*Live*'
```

A second folder joins with `syncr connect ... --repository <id>`; with the daemon running, both folders stay in sync through the container. `docker compose -f docker/compose.yaml down -v` stops the stack and drops the data. The compatibility matrix is in [STORAGE-PLUGINS.md](STORAGE-PLUGINS.md).
