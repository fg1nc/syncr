"""Verify the shipped native CLI with a dedicated, disposable Dropbox grant."""
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile

from native_smoke import extract

ROOT = "/syncr-disposable-smoke"


def parse_config(raw):
    fields = {}
    for line in raw.splitlines():
        if not line or line.startswith("#"):
            continue
        name, sep, value = line.partition("=")
        if not sep or name in fields or not value:
            raise ValueError("Malformed Dropbox smoke configuration")
        fields[name] = value
    expected = {"disposable": "true", "backend": "dropbox", "provider.root": ROOT}
    key = fields.pop("provider.appKey", "")
    token = fields.pop("credential.refreshToken", "")
    if fields != expected or not re.fullmatch(r"[a-zA-Z0-9_-]+", key) or not re.fullmatch(r"[!-~]+", token):
        raise ValueError("Expected disposable Dropbox App Folder configuration with app key and refresh token")
    return f"appKey={key}\nrefreshToken={token}\n"


def invoke(binary, base, client, *args):
    env = dict(os.environ, SYNCR_CONFIG=str(base / (client + "-profile")), HOME=str(base),
               JAVA_HOME=str(base / "no-jvm"), PATH="/usr/bin:/bin")
    result = subprocess.run([binary, *args], env=env, cwd=base, stdin=subprocess.DEVNULL,
                            capture_output=True, timeout=180)
    if result.returncode:
        # Keep arbitrary provider responses, URLs, paths and tokens out of CI logs.
        output = result.stdout + result.stderr
        kinds = ["AUTH_REQUIRED", "FORBIDDEN", "RATE_LIMITED", "QUOTA_EXCEEDED", "INVALID_CONFIGURATION",
                 "RETRYABLE_TRANSPORT", "INTEGRITY_FAILURE", "URL protocol", "MissingReflectionRegistrationError",
                 "UnsupportedFeatureError", "NoClassDefFoundError"]
        reason = next((k for k in kinds if k.encode() in output), "unclassified")
        raise RuntimeError(f"Native {client} {args[0]} failed ({result.returncode}, {reason})")
    return result.stdout


def exercise(binary, base, credentials):
    if b"[native]" not in invoke(binary, base, "a", "--version"):
        raise ValueError("Expected the native Syncr executable")
    phrase = base / "passphrase"
    phrase.write_text(secrets.token_hex(32) + "\n", encoding="ascii")
    auth = ["--passphrase-file", phrase, "--credentials-file", credentials]
    storage = ["--backend", "dropbox", "--location", ROOT, *auth]
    a, b = base / "a", base / "b"
    a.mkdir()
    b.mkdir()
    payload = secrets.token_bytes(8193)
    (a / "café.bin").write_bytes(payload)
    (a / "empty").touch()
    output = invoke(binary, base, "a", "init", a, *storage)
    repo = re.search(rb"initialized repository ([a-z2-7]{26})\b", output)
    if not repo:
        raise RuntimeError("Missing new repository identifier")
    repo_id = repo[1].decode("ascii")
    print("Disposable repository", repo_id, flush=True)
    invoke(binary, base, "a", "sync", "--folder", a, *auth)
    invoke(binary, base, "b", "connect", b, "--repository", repo_id, *storage)
    invoke(binary, base, "b", "sync", "--folder", b, *auth)
    if (b / "café.bin").read_bytes() != payload or (b / "empty").read_bytes() != b"":
        raise RuntimeError("Second client received different bytes")
    reply = secrets.token_bytes(113)
    (b / "reply").write_bytes(reply)
    invoke(binary, base, "b", "sync", "--folder", b, *auth)
    invoke(binary, base, "a", "sync", "--folder", a, *auth)
    if (a / "reply").read_bytes() != reply:
        raise RuntimeError("First client did not receive the reply")
    for folder in (a, b):
        invoke(binary, base, folder.name, "verify", "--full", "--folder", folder, *auth)
    print("PASS native Dropbox two-client publication, byte comparison and full verification")


if __name__ == "__main__":
    os.umask(0o077)
    config = parse_config(os.environ.pop("DROPBOX_CONFIG", ""))
    with tempfile.TemporaryDirectory(prefix="native-dropbox-", dir="/tmp") as work:
        base = Path(work)
        binary = extract(Path(sys.argv[1]), base / "bin")
        credentials = base / "credentials"
        credentials.write_text(config, encoding="ascii")
        exercise(binary, base, credentials)
