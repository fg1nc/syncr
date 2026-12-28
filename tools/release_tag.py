"""Publish Syncr binaries through GitHub Releases from a clean, current main."""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

import homebrew_cask
import homebrew_formula
import version

PARTS = ("major", "minor", "patch")


def git(*args: str, env=None, data=None) -> str:
    return subprocess.check_output(["git", *args], text=True, env=env, input=data).strip()


def numbers(value: str) -> tuple[int, ...]:
    if not version.SEMVER.fullmatch(value):
        raise ValueError(f"Expected major, minor, patch or X.Y.Z, got {value!r}")
    return tuple(map(int, value.split(".")))


def plan(request: str | None, current: str, tags: list[str]) -> str:
    main = numbers(current)
    latest = max((numbers(tag[1:]) for tag in tags if tag.startswith("v")
                  and version.SEMVER.fullmatch(tag[1:])), default=None)
    if request is None:
        request = current if latest is None or main > latest else "patch"
    if request in PARTS:
        index = PARTS.index(request)
        base = latest or main
        target = base[:index] + (base[index] + 1,) + (0,) * (2 - index)
        request = ".".join(map(str, target))
    target = numbers(request)
    if latest and target <= latest:
        raise ValueError(f"v{request} already exists or is older than a published tag")
    if target < main:
        raise ValueError(f"v{request} would roll back main ({current})")
    return request


def release_tree(revision: str, target: str) -> str:
    """The files of a revision with the version of the release. Leaves the caller's index untouched."""
    files = {
        "VERSION": target + "\n",
        "Formula/syncr.rb": homebrew_formula.render(target, "0" * 64),
        "Casks/syncr-app.rb": homebrew_cask.render(target, "0" * 64),
    }
    with tempfile.TemporaryDirectory() as temp:
        env = dict(os.environ, GIT_INDEX_FILE=str(Path(temp) / "index"))
        git("read-tree", revision, env=env)
        for path, contents in files.items():
            blob = git("hash-object", "-w", "--stdin", data=contents, env=env)
            git("update-index", "--add", "--cacheinfo", "100644", blob, path, env=env)
        return git("write-tree", env=env)


def release_commit(revision: str, target: str) -> str:
    """Create the version commit for the tag only. Leave the caller's index and main untouched."""
    tree = release_tree(revision, target)
    author = git("var", "GIT_AUTHOR_IDENT").rsplit(" ", 2)[0]
    return git("commit-tree", tree, "-p", revision, "-m", f"Release {target}",
               "-m", f"Signed-off-by: {author}")


def on_main(revision: str) -> bool:
    return subprocess.run(["git", "merge-base", "--is-ancestor", revision, "origin/main"]).returncode == 0


def check_revision(tag: str | None) -> None:
    """Accept HEAD if it is on main, or if it is exactly the version commit made here from main.

    With a tag, its name has to match VERSION as well. Any other change next to the version is refused.
    """
    current = git("show", "HEAD:VERSION")
    numbers(current)
    if tag is not None and tag != version.tag_name(current):
        raise ValueError(f"Tag {tag} does not match VERSION {current}")
    if on_main("HEAD"):
        return
    parents = git("rev-list", "--parents", "-n", "1", "HEAD").split()[1:]
    if tag is None or len(parents) != 1 or not on_main(parents[0]):
        raise ValueError("HEAD is neither on origin/main nor a version commit made from it")
    if git("rev-parse", "HEAD^{tree}") != release_tree(parents[0], current):
        raise ValueError("The version commit changes more than the version. Create the tag with ./release")


def wait_for_release(tag: str, commit: str) -> None:
    # GitHub indexes a tag push asynchronously. Never follow another release's run.
    for _ in range(30):
        run = subprocess.check_output([
            "gh", "run", "list", "--workflow", "release.yml", "--event", "push",
            "--branch", tag, "--commit", commit, "--limit", "1",
            "--json", "databaseId", "--jq", ".[0].databaseId // empty",
        ], text=True).strip()
        if run:
            subprocess.run(["gh", "run", "watch", run, "--exit-status"], check=True)
            subprocess.run(["gh", "release", "view", tag, "--json", "url", "--jq", ".url"], check=True)
            return
        time.sleep(4)
    raise ValueError(f"{tag} was pushed but no Release run appeared. Check GitHub Actions before retrying.")


def main() -> None:
    parser = argparse.ArgumentParser(prog="./release", description=__doc__)
    parser.add_argument("version", nargs="?", help="major, minor, patch or X.Y.Z (default: unreleased VERSION, then patch)")
    parser.add_argument("--dry-run", action="store_true", help="preview without commits, tags or pushes")
    parser.add_argument("--wait", action="store_true", help="follow GitHub Actions and print the release URL (requires gh)")
    parser.add_argument("--check", metavar="TAG", nargs="?", const="",
                        help="only check that HEAD, and its tag if given, may be signed as a release")
    args = parser.parse_args()
    if args.check is not None:
        check_revision(args.check or None)
        return
    refs = git("ls-remote", "--refs", "origin", "refs/heads/main", "refs/tags/v*")
    remote = {ref: sha for sha, ref in (line.split() for line in refs.splitlines())}
    revision = remote.get("refs/heads/main")
    if not revision:
        raise ValueError("Missing origin/main")
    if not args.dry_run:
        if git("branch", "--show-current") != "main" or git("rev-parse", "HEAD") != revision:
            raise ValueError("Use main at the current origin/main commit")
        if git("status", "--porcelain"):
            raise ValueError("Use a clean checkout before publishing")
    current = git("show", f"{revision}:VERSION")
    tags = [ref.removeprefix("refs/tags/") for ref in remote if ref.startswith("refs/tags/")]
    target = plan(args.version, current, tags)
    tag = version.tag_name(target)
    if git("tag", "--list", tag):
        raise ValueError(f"Local tag {tag} already exists")
    print(f"origin/main {revision[:10]} ({current}) -> {tag} -> GitHub Release", flush=True)
    if args.dry_run:
        return
    if args.wait:
        if not shutil.which("gh"):
            raise ValueError("Install gh to use --wait")
        subprocess.run(["gh", "auth", "status", "--active"], check=True, stdout=subprocess.DEVNULL)
    commit = revision if current == target else release_commit(revision, target)
    # A single non-forced ref update. Git refuses an existing remote tag.
    git("push", "--no-follow-tags", "origin", f"{commit}:refs/tags/{tag}")
    print(f"Pushed {tag}. GitHub Actions will publish the binaries after checks pass.", flush=True)
    print(f"Track with gh run list --workflow release.yml --branch {tag}", flush=True)
    if args.wait:
        wait_for_release(tag, commit)


if __name__ == "__main__":
    try:
        main()
    except ValueError as error:
        sys.exit(str(error))
    except subprocess.CalledProcessError as error:
        sys.exit(error.returncode)
