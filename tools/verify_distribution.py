#!/usr/bin/env python3
"""Check a release's inventory and bytes. Authenticate its manifest with cosign first."""

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import zipfile


PROJECT = "io.fginc.syncr"


def extract(archive, destination):
    """Reject traversal and restore executable modes that ZipFile omits."""
    destination.mkdir(parents=True)
    with zipfile.ZipFile(archive) as bundle:
        for member in bundle.infolist():
            path = destination / member.filename
            if not path.resolve().is_relative_to(destination.resolve()):
                raise ValueError(f"archive path escapes destination: {member.filename}")
        bundle.extractall(destination)
        if os.name != "nt":
            for member in bundle.infolist():
                mode = (member.external_attr >> 16) & 0o777
                if mode:
                    (destination / member.filename).chmod(mode)
    roots = list(destination.iterdir())
    if len(roots) != 1 or not (roots[0] / "VERSION").is_file():
        raise ValueError("release must contain one top-level directory with VERSION")
    return roots[0]


def digest(data):
    return hashlib.sha256(data).hexdigest()


def verify(archive):
    archive = Path(archive)
    sbom = archive.with_suffix(".sbom.cdx.json")
    manifest = archive.with_suffix(".zip.sha256")
    expected = {archive.name, sbom.name}
    seen = set()
    for line in manifest.read_text(encoding="utf-8").splitlines():
        match = re.fullmatch(r"([0-9a-f]{64})  ([^/\\]+)", line)
        if not match or match[2] not in expected or match[2] in seen:
            raise ValueError("invalid or unexpected checksum entry")
        checksum, name = match.groups()
        seen.add(name)
        if digest((archive.parent / name).read_bytes()) != checksum:
            raise ValueError("checksum mismatch: " + name)
    if seen != expected:
        raise ValueError("checksum manifest must cover the archive and SBOM exactly once")

    inventory = json.loads(sbom.read_text(encoding="utf-8"))
    if inventory.get("bomFormat") != "CycloneDX" or not inventory.get("components"):
        raise ValueError("missing CycloneDX dependency inventory")
    with zipfile.ZipFile(archive) as bundle:
        entries = bundle.infolist()
        names = [entry.filename for entry in entries]
        if len(names) != len(set(names)):
            raise ValueError("duplicate archive paths")
        roots = set()
        for entry in entries:
            path = PurePosixPath(entry.filename)
            if path.is_absolute() or ".." in path.parts or "\\" in entry.filename:
                raise ValueError("unsafe archive path")
            if stat.S_ISLNK(entry.external_attr >> 16):
                raise ValueError("symbolic links are not allowed in release archives")
            roots.add(path.parts[0])
        if len(roots) != 1:
            raise ValueError("archive must have one top-level directory")
        root = roots.pop() + "/"
        required = ("VERSION", "LICENSE", "NOTICE", "THIRD-PARTY-NOTICES.txt", "SBOM.cdx.json", "bin/syncr", "bin/syncr.bat",
                    "install.sh", "install.ps1", "service.sh", "service.ps1", "docs/DISTRIBUTION.md")
        for name in required:
            if root + name not in names:
                raise ValueError("missing release file: " + name)
        if bundle.read(root + "SBOM.cdx.json") != sbom.read_bytes():
            raise ValueError("embedded and external SBOM differ")
        version = bundle.read(root + "VERSION").decode("utf-8").strip()
        if root != "syncr-" + version + "/" or not archive.name.startswith("syncr-" + version + "-"):
            raise ValueError("archive identity differs from VERSION")
        windows = "-windows-" in archive.name
        java = "runtime/bin/java.exe" if windows else "runtime/bin/java"
        if root + java not in names or root + "runtime/release" not in names:
            raise ValueError("missing bundled Java runtime")
        if not any(name.startswith(root + "runtime/legal/") for name in names):
            raise ValueError("missing runtime legal notices")
        if not windows:
            for name in (java, "bin/syncr", "install.sh", "service.sh"):
                if not bundle.getinfo(root + name).external_attr >> 16 & stat.S_IXUSR:
                    raise ValueError("missing executable permission: " + name)
        # Every shipped library must be represented by its actual byte hash, including project jars.
        hashes = {h["content"] for component in inventory["components"]
                  for h in component.get("hashes", []) if h.get("alg") == "SHA-256"}
        jars = [name for name in names if name.startswith(root + "lib/") and name.endswith(".jar")]
        if not jars or any(digest(bundle.read(name)) not in hashes for name in jars):
            raise ValueError("SBOM does not cover every bundled library")
        # Each library has a license, and a third-party one also has its notice.
        notices = bundle.read(root + "THIRD-PARTY-NOTICES.txt").decode("utf-8")
        for component in inventory["components"]:
            name = component["name"]
            if not component.get("licenses"):
                raise ValueError("no license recorded for " + name)
            group = component.get("group")
            if component.get("type") == "library" and group != PROJECT and f"\n{group}:{name} " not in notices:
                raise ValueError("no third-party notice for " + name)
    return {"archive": archive.name, "version": version, "libraries": len(jars), "sha256": digest(archive.read_bytes())}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    args = parser.parse_args()
    try:
        print(json.dumps(verify(args.archive), indent=2))
    except (ValueError, KeyError, OSError, zipfile.BadZipFile) as exc:
        parser.exit(1, "distribution verification failed: " + str(exc) + "\n")


if __name__ == "__main__":
    main()
