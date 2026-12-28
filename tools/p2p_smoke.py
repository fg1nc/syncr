#!/usr/bin/env python3
"""Record and compare two-computer P2P smoke evidence.

Two devices cannot be driven from one shell, so this tool does the two things a
human operator should not do by hand: it captures what a device looked like at a
named point in a scenario, and it decides whether the two captures agree.

    python tools/p2p_smoke.py record --folder ~/notes --label initial-sync \
        --out evidence/mini-initial-sync.json
    python tools/p2p_smoke.py compare evidence/mini-*.json evidence/air-*.json

`record` captures the platform, the syncr version, a canonical hash of every
file in the folder, and `syncr peer status --json` when a daemon answers. It
never edits the folder and never contacts the peer itself. `--expect-route
relay|direct` additionally fails the capture when the device is not on the route
the scenario is about, which converging folders cannot tell you.

`compare` is the assertion: two captures of the same label converge when their
folder digests are equal. It exits non-zero and names the differing paths when
they are not, so a scenario cannot be recorded as passing by mistake. `summary`
renders a set of captures as a markdown table, for a CI run summary that outlives
the artifact it would otherwise be buried in.

The scenarios themselves are in docs/P2P-SMOKE.md.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import sys
import time

# State and bookkeeping a peer keeps inside the folder: not user content, and
# deliberately not part of convergence, because the two devices differ there.
EXCLUDED = {".syncr", ".git", ".DS_Store"}


def file_digest(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def folder_entries(folder):
    """Map every user file to its content hash, with paths in a stable form.

    Symbolic links are recorded as their target rather than followed, so a link
    and a copy of the file it points at never look identical.
    """
    entries = {}
    root = Path(folder).resolve()
    for current, directories, names in os.walk(root):
        directories[:] = sorted(d for d in directories if d not in EXCLUDED)
        for name in sorted(names):
            if name in EXCLUDED:
                continue
            path = Path(current) / name
            key = path.relative_to(root).as_posix()
            if path.is_symlink():
                entries[key] = "symlink:" + os.readlink(path)
            elif path.is_file():
                entries[key] = file_digest(path)
    return entries


def folder_digest(entries):
    """One value for the whole tree, over paths and contents together."""
    digest = hashlib.sha256()
    for key in sorted(entries):
        digest.update(key.encode("utf-8"))
        digest.update(b"\0")
        digest.update(entries[key].encode("utf-8"))
        digest.update(b"\0")
    return digest.hexdigest()


def run(command):
    """Return stdout, or None when the command is absent or fails.

    A missing daemon is an ordinary state during these scenarios, so it is
    recorded rather than treated as an error.
    """
    try:
        done = subprocess.run(command, capture_output=True, text=True, timeout=60, check=False)
    except (OSError, subprocess.SubprocessError):
        return None
    return done.stdout.strip() if done.returncode == 0 else None


def routes(status):
    """The route each configured peer reports, as `peer status --json` gives it."""
    if not isinstance(status, dict):
        return []
    return [peer.get("peer", {}).get("route", "") for peer in status.get("peers", [])]


def record(args):
    entries = folder_entries(args.folder)
    status = run([args.syncr, "peer", "status", "--json"])
    capture = {
        "label": args.label,
        "recorded": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "device": {
            "hostname": platform.node(),
            "system": platform.system(),
            "release": platform.release(),
            "machine": platform.machine(),
        },
        "syncr": (run([args.syncr, "--version"]) or "").partition("\n")[0] or None,
        "folder": str(Path(args.folder).resolve()),
        "fileCount": len(entries),
        "digest": folder_digest(entries),
        "files": entries,
        "peerStatus": json.loads(status) if status and status.startswith("{") else status,
        "note": args.note,
    }
    if args.expect_route:
        # A relay scenario that quietly went direct converges just as well, so the
        # capture is where the route is checked: it is the only place that can see it.
        observed = routes(capture["peerStatus"])
        if not observed or any(route != args.expect_route for route in observed):
            print(
                f"{args.label}: expected every peer on the {args.expect_route} route, "
                f"got {observed or 'no configured peer'}",
                file=sys.stderr,
            )
            return 1
    text = json.dumps(capture, indent=2, sort_keys=True) + "\n"
    if args.out:
        out = Path(args.out)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(text, encoding="utf-8")
        print(f"{args.label}: {len(entries)} files, digest {capture['digest'][:16]} -> {out}")
    else:
        sys.stdout.write(text)
    return 0


def compare(args):
    captures = [json.loads(Path(p).read_text(encoding="utf-8")) for p in args.captures]
    labels = {c.get("label") for c in captures}
    if len(labels) != 1:
        print(f"refusing to compare different scenario labels: {sorted(labels)}", file=sys.stderr)
        return 2
    hosts = [c["device"]["hostname"] for c in captures]
    if len(set(hosts)) != len(hosts):
        print(f"refusing to compare captures from one device: {hosts}", file=sys.stderr)
        return 2

    first, *rest = captures
    failed = False
    for other in rest:
        if first["digest"] == other["digest"]:
            continue
        failed = True
        print(f"{first['device']['hostname']} and {other['device']['hostname']} diverge:", file=sys.stderr)
        left, right = first["files"], other["files"]
        for key in sorted(set(left) | set(right)):
            if left.get(key) == right.get(key):
                continue
            if key not in right:
                print(f"  only on {first['device']['hostname']}: {key}", file=sys.stderr)
            elif key not in left:
                print(f"  only on {other['device']['hostname']}: {key}", file=sys.stderr)
            else:
                print(f"  differs: {key}", file=sys.stderr)
    if failed:
        return 1
    print(f"{first['label']}: {len(hosts)} devices converged on {first['digest'][:16]} ({first['fileCount']} files)")
    return 0


def summary(args):
    """A markdown table of captures, for a run summary that outlives an artifact."""
    rows = []
    for path in args.captures:
        capture = json.loads(Path(path).read_text(encoding="utf-8"))
        observed = routes(capture.get("peerStatus")) or ["-"]
        rows.append(
            "| %s | %s | %s | `%s` | %s |"
            % (
                capture.get("label", "?"),
                capture["device"]["hostname"],
                capture["fileCount"],
                capture["digest"][:16],
                ",".join(route or "-" for route in observed),
            )
        )
    print("| scenario | device | files | digest | route |")
    print("|---|---|---|---|---|")
    for row in sorted(rows):
        print(row)
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)

    capture = commands.add_parser("record", help="capture one device at a named point")
    capture.add_argument("--folder", required=True)
    capture.add_argument("--label", required=True)
    capture.add_argument("--out")
    capture.add_argument("--note", default="")
    capture.add_argument("--syncr", default="syncr", help="syncr executable (default: syncr on PATH)")
    capture.add_argument(
        "--expect-route",
        choices=["direct", "relay"],
        help="fail unless every configured peer reports this route",
    )
    capture.set_defaults(handler=record)

    check = commands.add_parser("compare", help="assert two or more device captures converged")
    check.add_argument("captures", nargs="+")
    check.set_defaults(handler=compare)

    table = commands.add_parser("summary", help="render captures as a markdown table")
    table.add_argument("captures", nargs="+")
    table.set_defaults(handler=summary)

    args = parser.parse_args()
    return args.handler(args)


if __name__ == "__main__":
    sys.exit(main())
