#!/usr/bin/env python3
"""The single syncr version: VERSION at the repo root, X.Y.Z only."""
from __future__ import annotations

from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parent.parent
VERSION_FILE = ROOT / "VERSION"
SEMVER = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+$")


def read(path: Path = VERSION_FILE) -> str:
    text = path.read_text(encoding="utf-8").strip()
    if not SEMVER.fullmatch(text):
        raise ValueError(f"{path} must be X.Y.Z (for example 0.1.0), not {text!r}")
    return text


def tag_name(version: str | None = None) -> str:
    return "v" + (version or read())


def main(argv: list[str]) -> int:
    if argv == ["--tag"]:
        print(tag_name())
        return 0
    if argv:
        print("usage: tools/version.py [--tag]", file=sys.stderr)
        return 2
    print(read())
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
