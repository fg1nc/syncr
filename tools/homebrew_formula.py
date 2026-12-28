#!/usr/bin/env python3
"""Render or rewrite Formula/syncr.rb from versioned native-archive checksums.

The formula lives in this repository so `brew tap fg1nc/syncr https://github.com/fg1nc/syncr`
installs without a second repo. Checksums are filled when a tag publishes the
macos-aarch64 native tarball. Apple Silicon only.
"""
from __future__ import annotations

import argparse
from pathlib import Path
import re
import sys

import version as syncr_version

ROOT = Path(__file__).resolve().parent.parent
FORMULA = ROOT / "Formula" / "syncr.rb"
ARCHIVE = "syncr-{version}-macos-aarch64-native.tar.gz"
DOWNLOAD = "https://github.com/fg1nc/syncr/releases/download/v{version}/{archive}"
SHA256 = re.compile(r"^[0-9a-f]{64}$")


def render(version: str, arm64_sha: str) -> str:
    if not syncr_version.SEMVER.fullmatch(version):
        raise ValueError(f"unsupported version: {version}")
    if not SHA256.match(arm64_sha):
        raise ValueError("arm64 sha256 must be 64 lowercase hex digits")
    archive = ARCHIVE.format(version=version)
    return f'''class Syncr < Formula
  desc "Folder sync over untrusted pluggable storage"
  homepage "https://github.com/fg1nc/syncr"
  url "{DOWNLOAD.format(version=version, archive=archive)}"
  version "{version}"
  sha256 "{arm64_sha}"
  license "Apache-2.0"
  depends_on arch: :arm64
  depends_on :macos

  def install
    libexec.install Dir["*"]
    bin.install_symlink libexec/"syncr"
  end

  def caveats
    <<~EOS
      Homebrew installs only the native syncr executable. Configuration,
      credentials, repositories and synchronized files stay in the user
      directories documented in docs/DISTRIBUTION.md and are left in place
      by brew uninstall.
    EOS
  end

  test do
    assert_match "syncr #{{version}}", shell_output("#{{bin}}/syncr --version")
    assert_match "native", shell_output("#{{bin}}/syncr --version")
  end
end
'''


def parse_formula(text: str) -> dict[str, str]:
    version = re.search(r'version "([^"]+)"', text)
    sha = re.search(r'sha256 "([0-9a-f]{64})"', text)
    url = re.search(r'url "([^"]+-native\.tar\.gz)"', text)
    if not version or not sha or not url:
        raise ValueError("formula must declare version and an Apple Silicon native archive")
    if "on_intel" in text or "x86_64" in text:
        raise ValueError("Homebrew formula must not target Intel/x86_64")
    return {
        "version": version.group(1),
        "arm64_sha": sha.group(1),
        "arm64_url": url.group(1),
    }


def write(version: str, arm64_sha: str, destination: Path = FORMULA) -> Path:
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(render(version, arm64_sha), encoding="utf-8")
    return destination


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    rendered = sub.add_parser("render", help="print Formula/syncr.rb to stdout")
    rendered.add_argument("--version", required=True)
    rendered.add_argument("--arm64-sha", required=True)
    written = sub.add_parser("write", help="rewrite Formula/syncr.rb")
    written.add_argument("--version", required=True)
    written.add_argument("--arm64-sha", required=True)
    written.add_argument("--output", type=Path, default=FORMULA)
    parsed = sub.add_parser("parse", help="print version and checksums from a formula")
    parsed.add_argument("formula", nargs="?", type=Path, default=FORMULA)
    args = parser.parse_args(argv)
    if args.command == "render":
        sys.stdout.write(render(args.version, args.arm64_sha))
        return 0
    if args.command == "write":
        path = write(args.version, args.arm64_sha, args.output)
        print(path)
        return 0
    print(parse_formula(args.formula.read_text(encoding="utf-8")))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
