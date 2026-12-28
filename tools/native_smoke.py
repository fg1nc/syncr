#!/usr/bin/env python3
"""Smoke-test a Homebrew native tarball: no JVM, help/version, local create/sync, SSH and Dropbox reachable.

Usage: python tools/native_smoke.py ARCHIVE.tar.gz
"""
from __future__ import annotations

import os
from pathlib import Path
import stat
import subprocess
import sys
import tarfile
import tempfile

import native_notices


def extract(archive: Path, destination: Path) -> Path:
    destination.mkdir(parents=True)
    with tarfile.open(archive) as bundle:
        names = bundle.getnames()
        if "syncr" not in names:
            raise ValueError(f"native archive must contain syncr, not {names}")
        if any("/" in name or ".." in name or name.startswith(".") for name in names):
            raise ValueError(f"native archive paths must be flat: {names}")
        if hasattr(tarfile, "data_filter"):
            bundle.extractall(destination, filter="data")
        else:
            bundle.extractall(destination)
    binary = destination / "syncr"
    if not binary.is_file():
        raise ValueError("native archive did not extract syncr")
    binary.chmod(binary.stat().st_mode | stat.S_IXUSR)
    native_notices.check(destination, "LICENSE", "NOTICE")
    return binary


def run(binary: Path, args: list[str], env: dict[str, str]) -> subprocess.CompletedProcess[str]:
    return subprocess.run([str(binary), *args], check=True, text=True, capture_output=True, env=env)


# What a native image short of reachability metadata says instead of doing the work.
UNBUILT = (
    "MissingReflectionRegistrationError",
    "UnsupportedFeatureError",
    "NoClassDefFoundError",
    "reachability-metadata",
    "registered for runtime reflection",
    # A security provider is a build-time registration, not a reflective one; it fails differently.
    "not registered at build time",
    # A URL scheme is a build argument (--enable-url-protocols); the Dropbox SDK needs https.
    "URL protocol",
)


def sftp_is_built(binary: Path, base: Path, passphrase: Path, env: dict[str, str]) -> None:
    """Fails unless the image can build an SSH client.

    No server is involved, and none can be: this runs on a release runner. The point is
    the object graph, not the transfer. SSHD wraps its listeners in a dynamic proxy inside
    every SshClient's constructor, so a connection that gets as far as being refused has
    already proved the metadata is there, and one that dies before the socket has proved
    it is not. That difference matters because a backend that could not
    open a connection in the native image once shipped: this file only ever asked for
    --backend filesystem.
    """
    known_hosts = base / "known_hosts"
    known_hosts.write_text("", encoding="utf-8")
    closed = "sftp://nobody@127.0.0.1:1/syncr"
    attempt = subprocess.run(
        [str(binary), "init", str(base / "over-ssh"), "--backend", "sftp", "--location", closed,
         "--known-hosts", str(known_hosts), "--trust-host-key", "--passphrase-file", str(passphrase)],
        check=False, text=True, capture_output=True, env=env)
    output = attempt.stdout + attempt.stderr
    for missing in UNBUILT:
        if missing in output:
            raise SystemExit(f"the native image cannot open an SSH connection: {output}")
    if attempt.returncode == 0:
        raise SystemExit(f"nothing listens on port 1; init should have failed: {output}")
    if "cannot reach" not in output:
        raise SystemExit(f"expected a connection failure from {closed}, got: {output}")


def dropbox_is_built(binary: Path, base: Path, passphrase: Path, env: dict[str, str]) -> None:
    """Fails unless the image can open an HTTPS request the way the Dropbox SDK does.

    The credentials point the provider at a closed local port, so nothing leaves the
    machine and no account is needed. Being refused there proves the https URL handler
    is in the image; without it the request dies before a socket is opened.
    """
    credentials = base / "dropbox.properties"
    credentials.write_text("appKey=smoke\nrefreshToken=smoke\nendpoint=127.0.0.1:1\n", encoding="utf-8")
    credentials.chmod(0o600)
    attempt = subprocess.run(
        [str(binary), "init", str(base / "over-dropbox"), "--backend", "dropbox", "--location", "/syncr",
         "--credentials-file", str(credentials), "--passphrase-file", str(passphrase)],
        check=False, text=True, capture_output=True, env=env)
    output = attempt.stdout + attempt.stderr
    for missing in UNBUILT:
        if missing in output:
            raise SystemExit(f"the native image cannot reach Dropbox: {output}")
    if attempt.returncode == 0:
        raise SystemExit(f"nothing listens on port 1; init should have failed: {output}")
    if "cannot reach Dropbox" not in output:
        raise SystemExit(f"expected a Dropbox connection failure, got: {output}")


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    archive = Path(argv[1])
    with tempfile.TemporaryDirectory(prefix="syncr-native-smoke-", dir="/tmp") as temporary:
        base = Path(temporary)
        binary = extract(archive, base / "extracted")
        env = os.environ.copy()
        env["JAVA_HOME"] = str(base / "no-java")
        env["PATH"] = str(binary.parent) + os.pathsep + "/usr/bin:/bin"
        env.pop("JDK_HOME", None)
        version = run(binary, ["--version"], env)
        if "native" not in version.stdout:
            raise SystemExit(f"expected native runtime in --version, got {version.stdout!r}")
        help_text = run(binary, ["--help"], env)
        if "init" not in help_text.stdout and "init" not in help_text.stderr:
            raise SystemExit("expected init in --help")
        folder = base / "notes"
        folder.mkdir()
        (folder / "hello.txt").write_text("hello from native syncr\n", encoding="utf-8")
        storage = base / "storage"
        storage.mkdir()
        passphrase = base / "pass"
        passphrase.write_text("native-smoke-disposable-passphrase\n", encoding="utf-8")
        passphrase.chmod(0o600)
        env["SYNCR_CONFIG"] = str(base / "config")
        run(binary, ["init", str(folder), "--backend", "filesystem", "--location", str(storage),
                     "--passphrase-file", str(passphrase)], env)
        run(binary, ["sync", "--folder", str(folder), "--passphrase-file", str(passphrase)], env)
        verify = run(binary, ["verify", "--folder", str(folder), "--passphrase-file", str(passphrase)], env)
        if "problem" in verify.stdout and "0 problems" not in verify.stdout:
            raise SystemExit(verify.stdout + verify.stderr)
        sftp_is_built(binary, base, passphrase, env)
        dropbox_is_built(binary, base, passphrase, env)
        print(version.stdout.strip())
        print("native smoke ok")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
