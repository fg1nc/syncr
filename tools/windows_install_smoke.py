#!/usr/bin/env python3
"""Exercise both actual login tasks on a disposable GitHub-hosted Windows desktop.

Run python tools/windows_install_smoke.py ARCHIVE.zip [--require-signed THUMBPRINT].
A login task is triggered on demand. This does not log the runner out or test SmartScreen.
"""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

from distribution_smoke import tree_hashes
from native_upgrade_smoke import move
from windows_app_smoke import App, QUIT, extract, login


def powershell(script: str, **env: str) -> None:
    shell = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    subprocess.run([shell, "-NoProfile", "-NonInteractive", "-Command", "$ErrorActionPreference='Stop'\n" + script],
                   check=True, timeout=90, env={**os.environ, **env})


def check_signatures(directory: Path, expected: str) -> None:
    if not re.fullmatch(r"[a-fA-F0-9]{40}", expected):
        raise ValueError("the expected Authenticode thumbprint must contain 40 hexadecimal digits")
    powershell("""
foreach ($name in 'syncr.exe', 'SyncrTray.exe') {
    $file = Join-Path $env:SYNCR_TEST_DIRECTORY $name
    $signature = Get-AuthenticodeSignature -LiteralPath $file
    if ($signature.Status -ne 'Valid' -or
        $signature.SignerCertificate.Thumbprint -ne $env:SYNCR_TEST_SIGNER -or
        -not $signature.TimeStamperCertificate) {
        throw "Missing or unexpected timestamped signature on $name"
    }
}
""", SYNCR_TEST_DIRECTORY=str(directory), SYNCR_TEST_SIGNER=expected)
    print("PASS both executables have the expected trusted Authenticode signature and timestamp", flush=True)


def require_no_task() -> None:
    # The normal CLI reports a disabled task as 'off'. Never replace even a disabled task.
    powershell("""
$name = 'syncr-' + [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
if (Get-ScheduledTask | Where-Object { $_.TaskName -eq $name }) {
    throw 'The current account already has a Syncr task'
}
""")


def exercise(archive: Path, base: Path, expected: str | None) -> None:
    if os.name != "nt" or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted":
        raise RuntimeError("run on a disposable GitHub-hosted Windows VM only")
    directory = extract(archive, base / "installed")
    if expected is not None:
        check_signatures(directory, expected)
    else:
        print("Testing installation only. No Authenticode claim.", flush=True)
    require_no_task()
    app = App(directory, base / "c")
    root, store, secret = base / "notes", base / "store", base / "pass"
    root.mkdir()
    store.mkdir()
    secret.write_text("temporary login test passphrase\n", encoding="utf-8")
    (root / "original.txt").write_text("keep this file", encoding="utf-8")
    print(app.syncr("--version"), flush=True)
    app.syncr("init", str(root), "--backend", "filesystem", "--location", str(store), "--passphrase-file", str(secret))
    options = ["--folder", str(root), "--passphrase-file", str(secret)]
    app.syncr("sync", *options)
    app.syncr("verify", "--full", *options)
    try:
        login(app)
    finally:
        if app.icons():
            app.press(QUIT)
        app.syncr("daemon", "stop", code=None)
    require_no_task()
    app.wait("daemon shutdown", lambda: not app.pid() and not app.running())
    app.syncr("verify", "--full", *options)

    def snapshot():
        return tree_hashes(root), tree_hashes(store), tree_hashes(app.config), secret.read_bytes()

    before = snapshot()
    if not all(before):
        raise AssertionError("expected data, remote objects, profile and passphrase before removal")
    removed = base / "removed"
    move(directory, removed)
    shutil.rmtree(removed)
    if directory.exists() or before != snapshot():
        raise AssertionError("removal left binaries or modified user data")
    print("PASS native sync, desktop and background scheduled starts, removal and data preservation")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--require-signed", metavar="THUMBPRINT")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="su-") as temporary:
        exercise(args.archive, Path(temporary).resolve(), args.require_signed)
