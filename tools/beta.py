#!/usr/bin/env python3
"""Offline four-week pilot ledger. Never connects to devices or providers."""
import argparse
import csv
from datetime import date, timedelta
import json
from pathlib import Path
import re
import sys

from provider_release import FAMILIES

SCENARIOS = ("setup", "offline-conflict", "interrupted-transfer", "restore")
FIELDS = ("start", "revision", "provider", "scenario", "observed", "device_a",
          "os_a", "device_b", "os_b", "result", "evidence")
SYSTEMS = {"linux", "macos", "windows"}


def plan(start, revision):
    if not re.fullmatch("[0-9a-f]{40}", revision):
        raise ValueError("use a full lowercase Git commit ID")
    for scenario in SCENARIOS:
        for provider in sorted(FAMILIES):
            yield dict(start=start.isoformat(), revision=revision, provider=provider, scenario=scenario)


def initialize(path, start, revision):
    rows = list(plan(start, revision))
    with path.open("x", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=FIELDS)
        writer.writeheader()
        writer.writerows(rows)


def report(path, today):
    with path.open(encoding="utf-8", newline="") as stream:
        reader = csv.DictReader(stream)
        if tuple(reader.fieldnames or ()) != FIELDS:
            raise ValueError("unexpected ledger columns")
        rows = list(reader)
    if not rows:
        raise ValueError("empty ledger")
    start = date.fromisoformat(rows[0]["start"])
    revision = rows[0]["revision"]
    remaining = {(r["provider"], r["scenario"]) for r in plan(start, revision)}
    end = start + timedelta(days=27)
    systems, pairs, failures, pending = set(), {}, [], []
    inventory = {}
    for line, row in enumerate(rows, 2):
        def invalid(message):
            raise ValueError(f"line {line} - {message}")

        key = row["provider"], row["scenario"]
        if None in row or None in row.values() or key not in remaining:
            invalid("malformed, duplicate or unplanned observation")
        remaining.remove(key)
        if row["start"] != start.isoformat() or row["revision"] != revision:
            invalid("different campaign or revision")
        if not any(row[field] for field in FIELDS[4:]):
            pending.append(key)
            continue
        if row["result"] not in {"pass", "fail", "blocked"}:
            invalid("expected pass, fail or blocked")
        if not re.fullmatch("E[0-9]{4,8}", row["evidence"]):
            invalid("use a local evidence ID")
        observed = date.fromisoformat(row["observed"])
        if observed > today or (observed - start).days // 7 != SCENARIOS.index(key[1]):
            invalid("observation outside the elapsed scenario window")
        devices = (row["device_a"], row["device_b"])
        if devices[0] == devices[1] or not all(re.fullmatch("D[0-9]{3}", d) for d in devices):
            invalid("use two distinct device codes")
        systems_here = (row["os_a"], row["os_b"])
        if not set(systems_here) <= SYSTEMS:
            invalid("unexpected OS")
        systems.update(systems_here)
        pair = tuple(zip(devices, systems_here))
        for device, system in pair:
            if inventory.setdefault(device, system) != system:
                invalid("device OS changed")
        if pair != pairs.setdefault(key[0], pair):
            invalid("provider pair changed during the pilot")
        if key[1] == "restore" and row["result"] == "pass" and observed != end:
            invalid("record final restore verification on day 28")
        if row["result"] != "pass":
            failures.append((key[0], key[1], row["result"], row["evidence"]))
    pending.extend(sorted(remaining))
    complete = today >= end and not pending and not failures and systems == SYSTEMS
    return dict(start=start.isoformat(), day_28=end.isoformat(), revision=revision,
                pending=pending, failures=failures, missing_os=sorted(SYSTEMS - systems),
                coverage_complete=complete)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    init = commands.add_parser("init")
    init.add_argument("ledger", type=Path)
    init.add_argument("--start", type=date.fromisoformat, required=True)
    init.add_argument("--revision", required=True)
    commands.add_parser("report").add_argument("ledger", type=Path)
    options = parser.parse_args()
    try:
        if options.action == "init":
            initialize(options.ledger, options.start, options.revision)
            return 0
        summary = report(options.ledger, date.today())
        print(json.dumps(summary, indent=2))
        return 0 if summary["coverage_complete"] else 1
    except (ValueError, OSError, csv.Error) as error:
        print(error if type(error) is ValueError and str(error).startswith("line ")
              else "Cannot read or create ledger. Check file, dates, revision and columns.", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
