#!/usr/bin/env python3
"""Exercise an extracted release with isolated user data and deliberately unusable Java.

Usage: python tools/distribution_smoke.py ARCHIVE.zip [--previous PRIOR_ARCHIVE.zip]
Without --previous, an explicitly relabeled copy tests installer mechanics. It is
not evidence of compatibility with a previously published binary. Engine fixture
tests separately cover the supported on-disk schema baseline.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
from upgrade import activate
from verify_distribution import extract


WINDOWS = os.name == "nt"


def tree_hashes(directory):
    return {str(path.relative_to(directory)): hashlib.sha256(path.read_bytes()).hexdigest()
            for path in sorted(directory.rglob("*")) if path.is_file()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--previous", type=Path)
    arguments = parser.parse_args()
    powershell = shutil.which("powershell.exe") if WINDOWS else None
    if WINDOWS and not powershell:
        raise RuntimeError("Windows PowerShell is required for the per-user installer")
    # macOS's default per-user temp prefix can exceed the Unix socket path limit.
    with tempfile.TemporaryDirectory(prefix="syncr smoke ", dir=None if WINDOWS else "/tmp") as temporary:
        base = Path(temporary)
        candidate = extract(arguments.archive, base / "candidate release")
        version = (candidate / "VERSION").read_text().strip()
        if arguments.previous:
            previous = extract(arguments.previous, base / "previous release")
        else:
            previous = base / "previous release" / "installer fixture"
            shutil.copytree(candidate, previous)
            (previous / "VERSION").write_text(version + "-installer-fixture\n")
            print("Prior package: relabeled current binary (installer mechanics only)", flush=True)
        previous_version = (previous / "VERSION").read_text().strip()
        if previous_version == version:
            raise ValueError("previous and candidate releases must have different VERSION values")
        install_home = base / "installed syncr"
        config = base / "user config"
        root = base / "managed folder"
        storage = base / "remote storage"
        passphrase = base / "repository passphrase"
        passphrase.write_text("distribution-smoke-disposable-passphrase\n")
        passphrase.chmod(0o600)
        root.mkdir()
        storage.mkdir()
        content = b"existing user content must survive an upgrade\n"
        (root / "existing file.txt").write_bytes(content)
        env = os.environ.copy()
        env.update(SYNCR_CONFIG=str(config), JAVA_HOME=str(base / "no external java"),
                   HOME=str(base / "user"), XDG_CONFIG_HOME=str(base / "user config home"),
                   XDG_DATA_HOME=str(base / "user data"))
        # Launchers must never execute java from PATH, including daemon re-launches.
        fake_bin = base / "fake path"
        fake_bin.mkdir()
        if WINDOWS:
            (fake_bin / "java.cmd").write_text("@echo off\nexit /b 97\n")
        else:
            (fake_bin / "java").write_text("#!/bin/sh\nexit 97\n")
            (fake_bin / "java").chmod(0o700)
        env["PATH"] = str(fake_bin) + os.pathsep + env.get("PATH", "")
        for name in ("JAVA_OPTS", "SYNCR_OPTS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
            env.pop(name, None)
        launcher = install_home / "bin" / ("syncr.cmd" if WINDOWS else "syncr")

        def run(command, *, success=True, timeout=90, cwd=base):
            result = subprocess.run([str(item) for item in command], env=env, cwd=cwd,
                                    text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                    timeout=timeout)
            if success and result.returncode:
                log = config / "daemon.log"
                diagnostic = "\nDaemon log:\n" + log.read_text(errors="replace")[-12000:] if log.exists() else ""
                raise AssertionError(f"Command failed ({result.returncode}): {command}\n{result.stdout}{diagnostic}")
            return result

        def install(release, *, rollback=None, success=True, cwd=base):
            if WINDOWS:
                command = [powershell, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                           "-File", release / "install.ps1", "-HomeDirectory", install_home]
                if rollback:
                    command.extend(["-Rollback", rollback])
            else:
                command = ["sh", release / "install.sh", "--home", install_home]
                if rollback:
                    command.extend(["--rollback", rollback])
            return run(command, success=success, cwd=cwd)

        def cli(*args, **kwargs):
            return run([launcher, *args], **kwargs)

        def await_stopped():
            deadline = time.monotonic() + 45
            while time.monotonic() < deadline:
                if not (config / "daemon.pid").exists() and cli("status", success=False).returncode:
                    return
                time.sleep(0.2)
            raise AssertionError("daemon did not close its state and remove its pid file")

        def await_roots():
            """The daemon answers before it has opened anything.

            Opening a root hashes it, which on a large folder takes minutes, so `daemon start`
            returns as soon as the control socket is up and the roots appear behind it. Asking
            for status straight afterwards therefore sees an empty list on a slow machine and a
            full one on a fast machine, which is how this read as a failure to host the root.

            The daemon also says how many roots it is still opening, so the outcomes are told
            apart instead of all being waited out: a root that failed to open reports the reason
            the daemon already recorded, a start-up that finished hosting nothing fails at once,
            and only a start-up still in progress is worth the deadline. A release that predates
            the `opening` field cannot say which of those it is, so that case waits as before.
            """
            deadline = time.monotonic() + 60
            status = {}
            while time.monotonic() < deadline:
                # A refused status is worth another attempt rather than the end of the run.
                result = cli("status", "--json", success=False)
                if not result.returncode:
                    status = json.loads(result.stdout)
                    if status.get("unopened"):
                        raise AssertionError(f"daemon could not open the registered root: {status['unopened']}")
                    if status.get("roots"):
                        return status
                    if status.get("opening") == 0:
                        raise AssertionError(f"daemon finished start-up hosting no root: {status}")
                time.sleep(0.2)
            raise AssertionError(f"daemon did not host the registered root within 60s: {status}")

        def stop():
            cli("daemon", "stop", success=False)
            await_stopped()

        service_process = None
        try:
            print("Installing prior package; initializing and syncing a disposable root", flush=True)
            install(previous)
            cli("--version")
            cli("init", root, "--backend", "filesystem", "--location", storage,
                "--passphrase-file", passphrase)
            cli("sync", "--folder", root, "--passphrase-file", passphrase)
            cli("daemon", "start", "--no-ui")
            await_roots()
            # A folder-scoped status error must never be treated as a stopped daemon.
            incomplete = base / "unrelated folder"
            (incomplete / ".syncr").mkdir(parents=True)
            rejected = install(candidate, success=False, cwd=incomplete)
            if not rejected.returncode or "daemon is running" not in rejected.stdout.lower():
                raise AssertionError(f"live update should refuse before activation: {rejected.stdout}")
            stop()
            recovery = config / "disposable-recovery-kit"
            recovery.write_bytes(b"fixture")
            before_config = tree_hashes(config)
            before_state = tree_hashes(root / ".syncr")
            if not before_state:
                raise AssertionError("smoke must preserve real initialized local state")
            print("Updating stopped installation and checking unchanged registry/local state", flush=True)
            activate(candidate, install_home, previous_version, version, env=env)
            if before_config != tree_hashes(config) or before_state != tree_hashes(root / ".syncr"):
                raise AssertionError("installer modified external configuration or managed state")
            if (root / "existing file.txt").read_bytes() != content:
                raise AssertionError("installer changed user content")
            if (install_home / "current-version").read_text().strip() != version:
                raise AssertionError("candidate version was not activated")
            if not (install_home / "versions" / previous_version).is_dir():
                raise AssertionError("prior version was not retained")
            cli("sync", "--folder", root, "--passphrase-file", passphrase)
            cli("verify", "--folder", root, "--passphrase-file", passphrase)

            if recovery.read_bytes() != b"fixture" or passphrase.read_text() != "distribution-smoke-disposable-passphrase\n":
                raise AssertionError("upgrade changed recovery material")

            print("Checking nested folder actions through the running daemon", flush=True)
            nested = root / "nested folder"
            nested.mkdir()
            (nested / "new file.txt").write_bytes(content)
            cli("daemon", "start", "--no-ui")
            await_roots()
            status = json.loads(cli("status", "--json", cwd=nested).stdout)
            if len(status["roots"]) != 1 or Path(status["roots"][0]["root"]).resolve() != root.resolve():
                raise AssertionError("nested status did not select its own root")
            cli("sync", cwd=nested)
            cli("history", "new file.txt", cwd=nested)
            cli("verify", "--full", cwd=nested)
            preview = base / "restore preview"
            cli("restore", "--dry-run", "--into", preview, cwd=nested)
            if preview.exists():
                raise AssertionError("preview wrote the destination")
            if cli("ui", success=False).returncode == 0:
                raise AssertionError("a daemon started with --no-ui returned a dashboard")
            stop()

            helper = install_home / ("service.ps1" if WINDOWS else "service.sh")
            if WINDOWS:
                service = [powershell, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", helper]
                run([*service, "render", "-ConfigDirectory", config])
            else:
                service = ["sh", helper]
                run([*service, "render", "--config", config])
            print("Starting and stopping the service foreground entry point without registering a login service", flush=True)
            with (base / "service-process.log").open("w") as log:
                service_process = subprocess.Popen([str(item) for item in [*service, "run"]],
                                                   env=env, cwd=base, stdout=log, stderr=subprocess.STDOUT)
                deadline = time.monotonic() + 45
                while cli("status", success=False).returncode:
                    if service_process.poll() is not None or time.monotonic() > deadline:
                        logs = (install_home / "logs" / "daemon.log")
                        raise AssertionError("service entry point failed: " + (logs.read_text() if logs.exists() else "no log"))
                    time.sleep(0.2)
                if WINDOWS:
                    run([*service, "stop"], cwd=incomplete)
                else:
                    run([*service, "graceful-stop"], cwd=incomplete)
                await_stopped()
                if service_process.wait(timeout=45):
                    raise AssertionError("service entry point did not exit cleanly")
                service_process = None
            print("Checking rollback selector (binaries only; no state downgrade)", flush=True)
            install(candidate, rollback=previous_version)
            cli("--version")
            install(candidate, rollback=version)
            cli("--version")
            # Portable uninstall removes the program directory only, after stopping all processes.
            preserved = [config, root]
            snapshots = [tree_hashes(folder) for folder in preserved]
            shutil.rmtree(install_home)
            if snapshots != [tree_hashes(folder) for folder in preserved] or recovery.read_bytes() != b"fixture":
                raise AssertionError("removal changed user data, registration or recovery material")
            print("PASS: install/start/stop/update, service entry point, binary rollback and removal", flush=True)
        finally:
            if launcher.exists():
                stop()
            if service_process is not None and service_process.poll() is None:
                service_process.terminate()
                service_process.wait(timeout=45)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
