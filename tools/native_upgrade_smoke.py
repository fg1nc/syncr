#!/usr/bin/env python3
"""Exercise the native ZIPs in a disposable profile. Supply --previous for a real binary change."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile

from distribution_smoke import WINDOWS, tree_hashes


def unpack(archive: Path, destination: Path) -> Path:
    if WINDOWS:
        import windows_app_smoke
        return windows_app_smoke.extract(archive, destination)
    import app_smoke
    # Releases up to 0.4.1 hold SyncrMenuBar.app. --previous accepts them.
    with zipfile.ZipFile(archive) as contents:
        former = any(name.startswith("SyncrMenuBar.app/") for name in contents.namelist())
    app = app_smoke.extract(archive, destination, "SyncrMenuBar.app" if former else app_smoke.BUNDLE)
    app_smoke.check_signature(app)
    return app


def move(source: Path, target: Path) -> None:
    # On Windows the daemon can still hold its image briefly after removing its pid file.
    deadline = time.monotonic() + 15
    while True:
        try:
            source.rename(target)
            return
        except PermissionError:
            if not WINDOWS or time.monotonic() >= deadline:
                raise
            time.sleep(0.2)


def follow(run, replace) -> None:
    """Replace the app under a running daemon, which has to come back as the new version."""

    def daemon(version: str) -> dict:
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            status = json.loads(run("status", "--all", "--json", required=False) or "{}")
            if status.get("roots") and status.get("version", version) == version:
                return status
            time.sleep(0.2)
        raise AssertionError(f"the daemon does not run {version}")

    def installed() -> str:
        return run("--version").split()[1]

    try:
        run("daemon", "start", "--no-ui")
        before = installed()
        old = daemon(before)
        run("daemon", "pause")
        replace()
        if installed() == before:
            print("SKIP the running daemon: both builds are", before)
            return
        run("daemon", "update")
        new = daemon(installed())
        if new["pid"] == old["pid"] or "version" not in new or not new["roots"][0]["paused"]:
            raise AssertionError(f"expected another daemon with its folder still paused: {new}")
        run("daemon", "resume")
    finally:
        run("daemon", "stop", required=False)
    print("PASS the running daemon followed the replacement", new["version"])


def exercise(base: Path, archive: Path, previous: Path | None) -> None:
    active = unpack(previous or archive, base / "installed apps")
    candidate = unpack(archive, base / "staging")
    backup = base / "backup"
    old, new = tree_hashes(active), tree_hashes(candidate)
    if previous and old == new:
        raise AssertionError("--previous must contain a different build")
    cli = active / ("syncr.exe" if WINDOWS else "Contents/MacOS/syncr")
    config, root, store = base / "c", base / "my notes", base / "store"
    root.mkdir()
    store.mkdir()
    secret = base / "pass"
    secret.write_text("temporary upgrade passphrase\n", encoding="utf-8")
    env = dict(os.environ, SYNCR_CONFIG=str(config), JAVA_HOME=str(base / "no-java"),
               HOME=str(base), XDG_CONFIG_HOME=str(base / "xdg"))

    def run(*args, required=True):
        # A detached daemon can inherit a pipe and prevent communicate() from returning.
        with tempfile.TemporaryFile() as output:
            result = subprocess.run([cli, *args], env=env, cwd=base, stdin=subprocess.DEVNULL,
                                    stdout=output, stderr=subprocess.STDOUT, timeout=90)
            if result.returncode and not required:
                return None
            result.check_returncode()
            output.seek(0)
            return output.read().decode("utf-8").strip()

    def snapshot():
        return [tree_hashes(path) for path in (root, config, store)]

    def check(stage: str):
        print(stage, run("--version"), flush=True)
        try:
            run("daemon", "start", "--no-ui")
            deadline = time.monotonic() + 60
            while time.monotonic() < deadline:
                status = json.loads(run("status", "--json", required=False) or "{}")
                if status.get("unopened"):
                    raise AssertionError(f"{stage}: failed to reopen the folder")
                if [Path(r["root"]).resolve() for r in status.get("roots", [])] == [root]:
                    break
                time.sleep(0.2)
            else:
                raise AssertionError(f"{stage}: expected one registered folder")
        finally:
            run("daemon", "stop", required=False)
            deadline = time.monotonic() + 30
            while (config / "daemon.pid").exists() or run("status", required=False) is not None:
                if time.monotonic() >= deadline:
                    raise AssertionError("daemon did not stop")
                time.sleep(0.2)

        # Verify the preceding build's data before making another change.
        options = ["--folder", root, "--passphrase-file", secret]
        run("verify", "--full", *options)
        (root / f"{stage}.txt").write_text(stage, encoding="utf-8")
        run("sync", *options)
        run("verify", "--full", *options)

    run("init", root, "--backend", "filesystem", "--location", store, "--passphrase-file", secret)
    (root / "original.txt").write_text("original", encoding="utf-8")
    run("sync", "--folder", root, "--passphrase-file", secret)
    check("install")
    before = snapshot()
    move(active, backup)
    move(candidate, active)
    if snapshot() != before or tree_hashes(active) != new:
        raise AssertionError("replacement changed data or installed the wrong files")
    check("upgrade" if previous else "reinstall")
    before = snapshot()
    move(active, candidate)
    move(backup, active)
    if snapshot() != before or tree_hashes(active) != old:
        raise AssertionError("rollback changed data or failed to restore the prior build")
    check("rollback")
    if previous and sys.platform == "darwin":
        follow(run, lambda: (move(active, backup), move(candidate, active)))
        move(active, candidate)
        move(backup, active)
    before = snapshot()
    move(active, backup)
    shutil.rmtree(backup)
    shutil.rmtree(candidate)
    if active.exists() or snapshot() != before:
        raise AssertionError("uninstall left the installation or removed user files")
    print("PASS uninstall preserved files, metadata, profile and store")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--previous", type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="su-", dir=None if WINDOWS else "/tmp") as tmp:
        exercise(Path(tmp).resolve(), args.archive, args.previous)
