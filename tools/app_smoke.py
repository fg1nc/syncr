#!/usr/bin/env python3
"""Smoke-test the macOS app archive the Homebrew cask installs.

`native_smoke.py` proves the bare binary works. This proves the thing a person
actually downloads: that the archive holds the bundle the cask names, that the
bundle is a menu bar app rather than one that would take over the Dock, that
the syncr inside it runs without a JVM, and that the signature survived being
archived. A .app whose signature the archiver stripped is one Gatekeeper
refuses on the far side, and the archive is the only place that can be caught.

Usage: python tools/app_smoke.py ARCHIVE.zip
"""
from __future__ import annotations

import plistlib
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

import native_notices

BUNDLE = "Syncr.app"


def extract(archive: Path, destination: Path, bundle: str = BUNDLE) -> Path:
    with zipfile.ZipFile(archive) as contents:
        names = contents.namelist()
    stray = sorted({name.split("/")[0] for name in names} - {bundle})
    if stray:
        raise ValueError(f"archive must hold only {bundle}, also found {stray}")
    # ditto, not zipfile.extractall: the latter drops the permission bits and
    # the symlinks, so the extracted app would not run and the signature check
    # below would fail for a reason that has nothing to do with the build.
    destination.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        ["ditto", "-x", "-k", str(archive), str(destination)],
        check=True,
        capture_output=True,
    )
    app = destination / bundle
    if not app.is_dir():
        raise ValueError(f"{archive} did not extract to {bundle}")
    return app


def check_bundle(app: Path) -> dict[str, object]:
    info = app / "Contents" / "Info.plist"
    if not info.is_file():
        raise ValueError("bundle has no Contents/Info.plist")
    plist = plistlib.loads(info.read_bytes())
    if not plist.get("LSUIElement"):
        raise ValueError("LSUIElement must be set, or the app takes a Dock icon and a window")
    for key in ("CFBundleIdentifier", "CFBundleShortVersionString", "CFBundleExecutable"):
        if not plist.get(key):
            raise ValueError(f"Info.plist is missing {key}")
    launcher = app / "Contents" / "MacOS" / plist["CFBundleExecutable"]
    if not launcher.is_file():
        raise ValueError(f"bundle has no {launcher.name} executable")
    resources = app / "Contents" / "Resources"
    icon = resources / (plist.get("CFBundleIconFile", "") + ".icns")
    if not icon.is_file():
        raise ValueError("bundle has no application icon")
    for drawing in (Path(__file__).resolve().parent.parent / "icons/menu").glob("*.svg"):
        for scale in ("", "@2x"):
            if not (resources / f"menu-{drawing.stem}{scale}.png").is_file():
                raise ValueError(f"bundle has no menu-{drawing.stem}{scale}.png")
    native_notices.check(resources, "LICENSE.txt", "NOTICE.txt")
    return plist


def check_bundled_cli(app: Path) -> str:
    syncr = app / "Contents" / "MacOS" / "syncr"
    if not syncr.is_file():
        raise ValueError("no syncr inside the bundle; the app could not start a daemon")
    result = subprocess.run(
        [str(syncr), "--version"],
        check=True,
        capture_output=True,
        text=True,
        # Proving it needs no JVM: a JAVA_HOME inherited from the runner would
        # hide a native image that had quietly become a launcher.
        env={"PATH": "/usr/bin:/bin"},
    )
    version = result.stdout.strip().splitlines()[0]
    if "native" not in version:
        raise ValueError(f"bundled syncr is not the native image: {version}")
    return version


def check_signature(app: Path) -> None:
    if not shutil.which("codesign"):
        return
    result = subprocess.run(
        ["codesign", "--verify", "--deep", "--strict", str(app)], capture_output=True, text=True
    )
    if result.returncode != 0:
        raise ValueError(f"signature did not survive archiving: {result.stderr.strip()}")


def main(argv: list[str]) -> int:
    if len(argv) != 1:
        print(__doc__, file=sys.stderr)
        return 2
    archive = Path(argv[0])
    if not archive.is_file():
        print(f"no such archive: {archive}", file=sys.stderr)
        return 2
    try:
        with tempfile.TemporaryDirectory() as temp:
            app = extract(archive, Path(temp))
            plist = check_bundle(app)
            check_signature(app)
            version = check_bundled_cli(app)
            if version != f"syncr {plist['CFBundleShortVersionString']} [native]":
                raise ValueError(f"bundle version disagrees with {version}")
    except (ValueError, subprocess.CalledProcessError) as refused:
        # A build log is easier to read for the sentence than for the stack
        # that produced it; the exit status is what fails the step either way.
        print(f"{archive.name}: {refused}", file=sys.stderr)
        return 1
    print(f"{archive.name}: {BUNDLE} {plist['CFBundleShortVersionString']}, carries {version}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
