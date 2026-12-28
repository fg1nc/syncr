#!/usr/bin/env python3
"""Preview or interactively upgrade an existing per-user Syncr portable installation."""
import argparse
import difflib
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import tempfile
import zipfile

from verify_distribution import extract, verify


REPO = "fg1nc/syncr"
WORKFLOW = f"https://github.com/{REPO}/.github/workflows/release.yml@refs/tags/"
ISSUER = "https://token.actions.githubusercontent.com"


def host():
    key = platform.system(), platform.machine().lower()
    targets = {("Linux", "x86_64"): "linux-x86_64", ("Windows", "amd64"): "windows-x86_64",
               ("Windows", "x86_64"): "windows-x86_64", ("Darwin", "arm64"): "macos-aarch64"}
    if key not in targets:
        raise ValueError("unsupported platform or emulated Python; use a native interpreter")
    return targets[key]


def version(value):
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", value):
        raise ValueError("expected a stable X.Y.Z release")
    return tuple(map(int, value.split(".")))


def selected(home):
    return (home / "current-version").read_text(encoding="utf-8").strip()


def activate(candidate, home, previous, target, *, env=None):
    if selected(home) != previous:
        raise ValueError("installation changed during review; check again")
    if os.name == "nt":
        command = ["powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                   "-File", candidate / "install.ps1", "-HomeDirectory", home]
    else:
        command = ["sh", candidate / "install.sh", "--home", home]
    subprocess.run(command, check=True, env=env)
    if selected(home) != target:
        raise ValueError("installed version differs from the approved version; inspect before restarting")


def compatibility(guide):
    _, heading, rest = guide.partition("### Supported compatibility")
    text = rest.split("\n#", 1)[0].strip()
    if not heading or not text:
        raise ValueError("missing compatibility information; review the release manually")
    return text.splitlines()


def display(lines):
    # Release descriptions are editable independently of the signed archive.
    for line in lines:
        print("| " + "".join(c if c.isprintable() else " " for c in line))


def upgrade(home, install):
    home = home.resolve(strict=True)
    old = selected(home)
    current = version(old)
    installed = home / "versions" / old
    if (installed / "VERSION").read_text(encoding="utf-8").strip() != old:
        raise ValueError("installed VERSION differs from selector")
    platform_id = host()
    gh = ["gh", "release"]
    repo = ["--repo", "github.com/" + REPO]
    release = json.loads(subprocess.check_output(
        gh + ["view", *repo, "--json", "tagName,isDraft,isPrerelease,body"]))
    tag = release["tagName"]
    if release["isDraft"] or release["isPrerelease"] or not tag.startswith("v"):
        raise ValueError("expected a published stable release tag")
    target = tag[1:]
    if version(target) <= current:
        print(f"Installed {old}. No newer stable release available.")
        return
    print(f"Installed {old} -> available {target} ({platform_id}). Verifying release…", flush=True)
    with tempfile.TemporaryDirectory(prefix="syncr-") as directory:
        archive = Path(directory) / f"syncr-{target}-{platform_id}.zip"
        manifest = archive.with_suffix(".zip.sha256")
        bundle = archive.with_suffix(".zip.sha256.sigstore.json")
        download = gh + ["download", tag, *repo, "--dir", directory]
        for asset in (archive, archive.with_suffix(".sbom.cdx.json"), manifest, bundle):
            download.extend(["--pattern", asset.name])
        subprocess.run(download, check=True)
        subprocess.run(["cosign", "verify-blob", "--bundle", bundle, "--certificate-identity",
                        WORKFLOW + tag, "--certificate-oidc-issuer", ISSUER, manifest], check=True)
        info = verify(archive)
        if info["version"] != target:
            raise ValueError("verified release differs from requested version")
        with zipfile.ZipFile(archive) as package:
            guide = package.read(f"syncr-{target}/docs/DISTRIBUTION.md").decode("utf-8")
        after = compatibility(guide)
        before = compatibility((installed / "docs/DISTRIBUTION.md").read_text(encoding="utf-8"))
        print("GitHub release notes (unsigned, for information only)")
        display((release["body"] or "(no notes published)").splitlines())
        print("Verified compatibility policy (+ added, - removed, space unchanged)")
        display(difflib.ndiff(before, after))
        print("Rollback selects an older binary only. It cannot reverse data migrations.\n"
              "The first use may migrate local state. Older binaries may then refuse it.\n"
              "Stop the service, daemon and watchers. Back up files, .syncr, registry,\n"
              "settings, credentials and recovery material offline before installing.")
        if not install:
            print("Preview only. Rerun with --install to review and approve.")
            return
        if input(f"Type INSTALL {tag} to confirm backup and upgrade: ") != "INSTALL " + tag:
            print("Cancelled.")
            return
        if hashlib.sha256(archive.read_bytes()).hexdigest() != info["sha256"]:
            raise ValueError("archive changed during review")
        candidate = extract(archive, Path(directory) / "stage")
        activate(candidate, home, old, target)
        print(f"Installed {target}. Previous binary retained ({old}). Restart and check syncr status.\n"
              "Run sync and verify for each folder. On migration failure stop and preserve\n"
              "the failed state and backups; never restore stale sequence markers.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--home", required=True, type=Path, help="existing per-user installation directory")
    parser.add_argument("--install", action="store_true", help="prompt after verification (default: preview)")
    args = parser.parse_args()
    try:
        upgrade(args.home, args.install)
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError, EOFError,
            KeyboardInterrupt, zipfile.BadZipFile) as error:
        parser.exit(1, f"Upgrade stopped ({type(error).__name__}): {error}\n")


if __name__ == "__main__":
    main()
