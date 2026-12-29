#!/usr/bin/env python3
"""Run SYN-024 fixtures and optional live smokes; missing live evidence cannot pass the release gate."""
import argparse
import datetime
import json
import os
import platform
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
FAMILIES = {"filesystem", "sftp", "webdav", "ftp", "ftps", "dropbox"}
FAULTS = {"PARTITION", "THROTTLE", "QUOTA", "AUTH", "FORBIDDEN", "DELAYED_LISTING", "CORRUPTION", "UNKNOWN_WRITE"}


def live_failure(suite):
    """Emit only fixed categories. Failure text can contain URLs, paths or credentials."""
    failure = suite.find(".//failure")
    if failure is None:
        failure = suite.find(".//error")
    if failure is None:
        return None
    detail = failure.get("message", "") + "\n" + (failure.text or "")
    for marker, category in (
        ("missing_scope", "MISSING_SCOPE"),
        ("required_scope", "MISSING_SCOPE"),
        ("invalid_client", "INVALID_CLIENT"),
        ("invalid_grant", "INVALID_GRANT"),
        ("Dropbox refused the refresh token", "REFRESH_REFUSED"),
        ("dropbox needs 'appKey'", "MISSING_APP_KEY"),
        ("dropbox needs a 'refreshToken'", "MISSING_REFRESH_TOKEN"),
        ("disposable=true", "DISPOSABLE_REQUIRED"),
        ("backend=filesystem", "MISSING_BACKEND"),
        ("Unknown backend", "UNKNOWN_BACKEND"),
        ("Live Dropbox evidence", "INVALID_ENDPOINT"),
        ("SSLHandshakeException", "TLS"),
        ("UnknownHostException", "DNS"),
        ("SocketTimeoutException", "TIMEOUT"),
        ("BadRequestException", "BAD_REQUEST"),
        ("initial publication", "INITIAL_PUBLICATION"),
        ("pending work", "PENDING_WORK"),
        ("invalid publication", "INVALID_PUBLICATION"),
    ):
        if marker in detail:
            return category
    for kind in ("INVALID_CONFIGURATION", "AUTH_REQUIRED", "FORBIDDEN", "RATE_LIMITED", "QUOTA_EXCEEDED",
                 "NOT_FOUND", "INTEGRITY_FAILURE", "UNSUPPORTED", "RETRYABLE_TRANSPORT"):
        if "StorageException: " + kind + ":" in detail:
            return kind
    return "UNCLASSIFIED"


def reports(directory):
    totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    for path in directory.glob("TEST-*.xml"):
        suite = ET.parse(path).getroot()
        for key in totals:
            totals[key] += int(suite.get(key, 0))
    return totals


def successful(results):
    """For runs that are evidence as a whole, where a skipped test proves nothing."""
    return clean(results) and not results["skipped"]


def clean(results):
    """For the CLI suite around the matrix: it holds tests of one system only, skipped on the others.
    A skip among the matrix cases is refused by matrix_coverage."""
    return results["tests"] > 0 and not any(results[key] for key in ("failures", "errors"))


def matrix_coverage(path):
    """Require every named case once; live smoke cannot replace the shared fault matrix."""
    cases = ET.parse(path).getroot().findall("testcase") if path.exists() else []
    coverage = {}
    for family in sorted(FAMILIES):
        passed = set()
        for fault in FAULTS:
            matches = [case for case in cases if case.get("name") == f"{family.upper()}: {fault}"]
            if len(matches) == 1 and not any(matches[0].find(tag) is not None for tag in ("failure", "error", "skipped")):
                passed.add(fault)
        coverage[family] = {"passed": sorted(passed), "missing": sorted(FAULTS - passed)}
    return coverage


def live_family(backend, protocol):
    # Only the FTP adapter implements FTPS. Other adapters may ignore a stray protocol setting.
    if backend == "ftp":
        return protocol if protocol in {"ftp", "ftps"} else None
    return backend if backend in FAMILIES - {"ftp", "ftps"} else None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live-config", action="append", default=[], type=Path,
                        help="Owner-only properties file; repeat for each disposable provider.")
    parser.add_argument("--require-live", action="store_true", help="Fail unless every family has live evidence in this run.")
    parser.add_argument("--from-last-build", action="store_true",
                        help="Judge the reports the last Gradle build left, without running the suites. "
                             "For pull requests: never evidence for a release.")
    args = parser.parse_args()
    if args.from_last_build and (args.require_live or args.live_config):
        parser.error("live evidence needs a run of its own: drop --from-last-build")
    output = ROOT / "build/provider-release" / datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    output.mkdir(parents=True)
    gradle = str(ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew"))
    tasks = [":syncr-cli:test", ":syncr-testkit:test"] + [f":syncr-storage-{p}:test" for p in ("local", "sftp", "webdav", "ftp", "dropbox")]
    result = {"utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
              "source_commit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
              "source_dirty": bool(subprocess.check_output(["git", "status", "--porcelain"], cwd=ROOT, text=True).strip()),
              "os": platform.system(), "architecture": platform.machine(), "fixture_exit": None, "from_last_build": args.from_last_build, "live": []}
    # Never accept a cached successful fixture run as release evidence.
    fresh = ["--no-build-cache", "--rerun-tasks"] if args.require_live else []
    result["fixture_exit"] = 0 if args.from_last_build else subprocess.run([gradle, *fresh, *tasks], cwd=ROOT).returncode
    result["cli_tests"] = reports(ROOT / "syncr-cli/build/test-results/test")
    fixture_reports = ROOT / "syncr-cli/build/test-results/test"
    if fixture_reports.exists():
        shutil.copytree(fixture_reports, output / "fixtures", dirs_exist_ok=True)
    passed = set()
    # These are real local filesystem/socket services, not external hosted-service claims.
    # Dropbox's SDK fixture is a fake API and must never satisfy the live-service gate.
    matrix = fixture_reports / "TEST-io.fginc.syncr.cli.ProviderReleaseMatrixTest.xml"
    result["matrix"] = matrix_coverage(matrix)
    result["missing_matrix_cases"] = {family: coverage["missing"] for family, coverage in result["matrix"].items() if coverage["missing"]}
    result["local_smoke"] = []
    if result["fixture_exit"] == 0 and clean(result["cli_tests"]):
        for family in sorted(FAMILIES - {"dropbox"}):
            if not result["matrix"][family]["missing"]:
                passed.add(family)
                result["local_smoke"].append({"family": family, "environment": "local-filesystem" if family == "filesystem" else "embedded-protocol-server", "cases": len(FAULTS)})
    for index, config in enumerate(args.live_config):
        env = dict(os.environ, SYNCR_LIVE_PROVIDER_CONFIG=str(config.resolve()))
        code = subprocess.run([gradle, "--no-build-cache", ":syncr-cli:providerLiveSmoke"], cwd=ROOT, env=env).returncode
        source = ROOT / "syncr-cli/build/test-results/providerLiveSmoke"
        run = {"index": index, "exit": code, "results": reports(source)}
        if source.exists():
            shutil.copytree(source, output / f"live-{index}", dirs_exist_ok=True)
            # Read the controlled marker, not arbitrary config values or failure text.
            for path in source.glob("TEST-*.xml"):
                root = ET.parse(path).getroot()
                category = live_failure(root)
                if category:
                    run["failure"] = category
                    # A frame in the smoke itself identifies the failed check without printing arguments.
                    frame = re.search(r"ProviderLiveSmokeIT[.]java:([0-9]{1,4})[)]", "".join(root.itertext()))
                    if frame:
                        run["smoke_line"] = int(frame[1])
                stdout = root.findtext("system-out", "")
                match = re.search(r"LIVE_SMOKE backend=(\w+) protocol=(\w+) repository=([a-zA-Z0-9_-]+) status=passed", stdout)
                if code == 0 and match and successful(run["results"]):
                    family = live_family(match[1], match[2])
                    if family:
                        passed.add(family)
                        run.update(family=family, repository=match[3])
        result["live"].append(run)
    result["missing_live_families"] = sorted(FAMILIES - passed)
    failed = (result["fixture_exit"] != 0 or not clean(result["cli_tests"])
              or bool(result["missing_matrix_cases"])
              or any(run["exit"] != 0 or not successful(run["results"]) or "family" not in run for run in result["live"]))
    result["release_gate"] = "failed" if failed else "blocked" if result["missing_live_families"] else "passed"
    (output / "summary.json").write_text(json.dumps(result, indent=2) + "\n")
    print(f"Provider release gate: {result['release_gate']}; evidence: {output.relative_to(ROOT) / 'summary.json'}")
    if result["missing_live_families"]:
        print("Missing live evidence: " + ", ".join(result["missing_live_families"]))
    if result["missing_matrix_cases"]:
        print("Missing successful matrix cases: " + json.dumps(result["missing_matrix_cases"], sort_keys=True))
    return 1 if failed or (args.require_live and result["missing_live_families"]) else 0


if __name__ == "__main__":
    sys.exit(main())
