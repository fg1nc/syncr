"""The license files every native package must carry. Shared by the native smoke tests."""
from __future__ import annotations

from pathlib import Path

THIRD_PARTY = "THIRD-PARTY-NOTICES.txt"


def check(directory: Path, license_name: str, notice_name: str) -> None:
    """Fails unless syncr's own license and the notices of the image's contents are here."""
    for name in (license_name, notice_name, THIRD_PARTY):
        file = directory / name
        if not file.is_file() or not file.stat().st_size:
            raise ValueError(f"the package has no {name}")
    notices = (directory / THIRD_PARTY).read_text(encoding="utf-8")
    # A library compiled into the image, and the Java runtime the image takes from GraalVM.
    for owner in ("com.h2database:h2 ", "GraalVM Community Edition ", "OpenJDK in GraalVM"):
        if owner not in notices:
            raise ValueError(f"{THIRD_PARTY} does not cover {owner.strip()}")
