"""Say whether the checked-out change is documentation only, so that `build` can skip Gradle.

  BASE_SHA=<commit> tools/docs_only.py   print "docs=true" for GITHUB_OUTPUT, or nothing

Documentation is README.md, ROADMAP.md, CONTRIBUTING.md and CLAUDE.md at the root and the
Markdown files under docs/. Every doubt prints nothing, which means the full build: a base
other than the first parent of HEAD, an empty change, a failing git, or any other file. Text files
elsewhere are test fixtures, or metadata of a module.
"""
import os
import re
import subprocess

ROOT_DOCUMENTS = (b"README.md", b"ROADMAP.md", b"CONTRIBUTING.md", b"CLAUDE.md")


def docs_only(base):
    if not re.fullmatch("[0-9a-f]{40}", base):
        return False
    try:
        # A pull request merge and a merge queue commit both have their base as first parent.
        parent = subprocess.check_output(["git", "rev-parse", "HEAD^1"]).strip().decode()
        if parent != base:
            return False
        # Without rename detection a source moved into docs/ still shows its deletion.
        diff = subprocess.check_output(["git", "diff", "--no-renames", "--name-only", "-z", base, "HEAD"])
    except subprocess.CalledProcessError:
        return False
    return bool(diff) and all(
        path in ROOT_DOCUMENTS or (path.startswith(b"docs/") and path.endswith(b".md"))
        for path in diff.rstrip(b"\0").split(b"\0")
    )


if __name__ == "__main__":
    if docs_only(os.environ.get("BASE_SHA", "")):
        print("docs=true")
