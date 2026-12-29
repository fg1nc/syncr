#!/usr/bin/env python3
"""Render or rewrite Casks/syncr-app.rb from the versioned app archive checksum.

The menu bar app is a bundle, so Homebrew installs it as a cask rather than a
formula: a cask puts it in /Applications and preserves Homebrew's normal
quarantine handling. It lives in this repository beside Formula/syncr.rb so
one tap carries both.

The token is `syncr-app`, not `syncr`. A tap holding a formula and a cask of the
same name makes `brew install syncr` ambiguous, and the answer to that ambiguity
should not be which one Homebrew happens to prefer.
"""
from __future__ import annotations

import argparse
from pathlib import Path
import re
import sys

import version as syncr_version

ROOT = Path(__file__).resolve().parent.parent
CASK = ROOT / "Casks" / "syncr-app.rb"
ARCHIVE = "syncr-{version}-macos-aarch64-app.zip"
DOWNLOAD = "https://github.com/fg1nc/syncr/releases/download/v{version}/{archive}"
BUNDLE_ID = "io.fginc.syncr.menubar"
SHA256 = re.compile(r"^[0-9a-f]{64}$")


def bundle(version: str) -> str:
    """The app inside a version's archive, which is what the cask has to name."""
    released = tuple(map(int, version.split(".")))
    return "SyncrMenuBar.app" if released <= (0, 4, 1) else "Syncr.app"


def lifecycle(version: str) -> str:
    """How an upgrade treats the running app: by itself, except in the versions that cannot."""
    if bundle(version) != "Syncr.app":
        return '''  caveats <<~EOS
    Opening the app starts syncing. Quit menu bar icon leaves syncing
    active. Choose Stop Syncr before an upgrade or removal.'''
    # Homebrew runs the stanza of the version being replaced: it quits the icon and opens
    # it again only if it was running. The app and the daemon do the rest.
    return f'''  uninstall quit: "{BUNDLE_ID}"

  caveats <<~EOS
    Opening the app starts syncing. Quit menu bar icon leaves syncing
    active.

    brew upgrade restarts syncing as the new version. What you stopped or
    paused stays that way. Choose Stop Syncr before brew uninstall.'''


def render(version: str, arm64_sha: str) -> str:
    if not syncr_version.SEMVER.fullmatch(version):
        raise ValueError(f"unsupported version: {version}")
    if not SHA256.match(arm64_sha):
        raise ValueError("arm64 sha256 must be 64 lowercase hex digits")
    archive = ARCHIVE.format(version=version)
    return f'''cask "syncr-app" do
  version "{version}"
  sha256 "{arm64_sha}"

  url "{DOWNLOAD.format(version=version, archive=archive)}"
  name "Syncr"
  desc "Menu bar app for syncr, with the native command inside it"
  homepage "https://github.com/fg1nc/syncr"

  depends_on arch: :arm64
  depends_on macos: :ventura

  app "{bundle(version)}"

{lifecycle(version)}

    Check the release notes for Apple notarisation before opening a
    downloaded app. The archive checksum alone cannot confirm it.

    The app leaves existing commands alone. Before uninstalling, disable
    Start at login and remove the app's own ~/.local/bin/syncr link from
    the menu. Leave a link to another installation in place.

    Configuration, credentials, repositories and synchronized files stay in
    the user directories documented in docs/DISTRIBUTION.md, and are left in
    place by brew uninstall.
  EOS
end
'''


def parse_cask(text: str) -> dict[str, str]:
    version = re.search(r'version "([^"]+)"', text)
    sha = re.search(r'sha256 "([0-9a-f]{64})"', text)
    url = re.search(r'url "([^"]+-app\.zip)"', text)
    if not version or not sha or not url:
        raise ValueError("cask must declare version and an Apple Silicon app archive")
    if "on_intel" in text or "x86_64" in text.replace("macos-aarch64", ""):
        raise ValueError("Homebrew cask must not target Intel/x86_64")
    return {
        "version": version.group(1),
        "arm64_sha": sha.group(1),
        "arm64_url": url.group(1),
    }


def write(version: str, arm64_sha: str, destination: Path = CASK) -> Path:
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(render(version, arm64_sha), encoding="utf-8")
    return destination


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    rendered = sub.add_parser("render", help="print Casks/syncr-app.rb to stdout")
    rendered.add_argument("--version", required=True)
    rendered.add_argument("--arm64-sha", required=True)
    written = sub.add_parser("write", help="rewrite Casks/syncr-app.rb")
    written.add_argument("--version", required=True)
    written.add_argument("--arm64-sha", required=True)
    written.add_argument("--output", type=Path, default=CASK)
    parsed = sub.add_parser("parse", help="print version and checksum from a cask")
    parsed.add_argument("cask", nargs="?", type=Path, default=CASK)
    args = parser.parse_args(argv)
    if args.command == "render":
        sys.stdout.write(render(args.version, args.arm64_sha))
        return 0
    if args.command == "write":
        path = write(args.version, args.arm64_sha, args.output)
        print(path)
        return 0
    print(parse_cask(args.cask.read_text(encoding="utf-8")))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
