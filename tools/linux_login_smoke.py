"""Install a verified Linux ZIP and exercise real user-manager startup on a throwaway hosted VM."""
import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import time

from verify_distribution import verify


def admin(*args):
    subprocess.run(["sudo", "-n", *args], check=True, timeout=120)


@contextmanager
def temporary_account():
    if (sys.platform != "linux" or os.getenv("GITHUB_ACTIONS") != "true"
            or os.getenv("RUNNER_ENVIRONMENT") != "github-hosted" or os.getenv("RUNNER_OS") != "Linux"
            or Path("/proc/1/comm").read_text().strip() != "systemd"):
        raise SystemExit("Requires a disposable GitHub-hosted Linux runner with systemd")
    name = "syncr-" + secrets.token_hex(8)
    home = Path("/home") / name
    if os.path.lexists(home):
        raise SystemExit("Refusing to use an existing home")
    # Only provision the account and manage its own user manager as root. The ZIP,
    # installer, CLI and service helper always execute as the new unprivileged user.
    admin("useradd", "--create-home", "--home-dir", home, "--no-log-init", "--shell", "/usr/sbin/nologin", name)
    try:
        uid = int(subprocess.check_output(["id", "-u", name], text=True))
        if uid < 1000 or uid == os.getuid():
            raise RuntimeError("Unexpected disposable user ID")
        manager = f"user@{uid}.service"
        try:
            admin("systemctl", "start", manager)
            yield name, home, uid, manager
        finally:
            admin("systemctl", "stop", manager)
    finally:
        admin("userdel", "--remove", name)


def exercise(archive):
    version = verify(archive)["version"]
    with temporary_account() as (name, home, uid, manager):
        install = home / ".local/share/syncr"
        service = install / "service.sh"
        cli = install / "bin/syncr"
        root = home / "notes"
        store = home / "store"
        phrase = home / "phrase"
        config = home / ".config/syncr"
        unit = home / ".config/systemd/user/syncr.service"

        def run(*args, check=True, stdin=None):
            return subprocess.run(
                ["sudo", "-n", "-u", name, "env", "-i", f"HOME={home}", f"USER={name}", "PATH=/usr/bin:/bin",
                 "LANG=C.UTF-8", f"XDG_RUNTIME_DIR=/run/user/{uid}", f"SYNCR_CONFIG={config}",
                 f"JAVA_HOME={home}/no-java", *args],
                cwd="/", text=True, stdin=stdin, stdout=subprocess.PIPE, timeout=90, check=check)

        def await_login():
            # The manager may notify PID 1 before its default target has finished.
            # Unrelated user units may leave the overall manager degraded.
            run("systemctl", "--user", "is-system-running", "--wait", check=False)
            run("systemctl", "--user", "is-active", "--quiet", "default.target")

        def new_login():
            # Start with fresh runtime sockets as on a new login after logout.
            runtime = f"user-runtime-dir@{uid}.service"
            try:
                admin("systemctl", "stop", manager, runtime)
                admin("systemctl", "start", manager)
                await_login()
            except subprocess.SubprocessError:
                admin("journalctl", "--no-pager", "-b", "-n", "30", "-u", manager, "-u", runtime)
                raise

        await_login()
        with archive.open("rb") as source:
            run("sh", "-c", 'umask 077; cat > "$HOME/candidate.zip"', stdin=source)
        run("unzip", "-q", home / "candidate.zip", "-d", home / "release")
        run("sh", home / "release" / ("syncr-" + version) / "install.sh")
        run("mkdir", root, store)
        run("sh", "-c", 'umask 077; echo fixture-passphrase > "$HOME/phrase"; echo before > "$HOME/notes/a"')
        run(cli, "init", root, "--backend", "filesystem", "--location", store, "--passphrase-file", phrase)
        run(cli, "sync", "--folder", root, "--passphrase-file", phrase)
        run(service, "login-background")
        if run(service, "login-status").stdout.strip() != "background":
            raise RuntimeError("Login service was not enabled")
        run("test", "-L", unit.parent / "default.target.wants/syncr.service")
        if run("systemctl", "--user", "is-active", "--quiet", "syncr.service", check=False).returncode == 0:
            raise RuntimeError("Registration started the daemon before login")

        # Starting a fresh user manager activates default.target as on sign-in.
        # Never explicitly start syncr.service: that would mask an absent login link.
        new_login()
        run("systemctl", "--user", "is-active", "--quiet", "syncr.service")
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            result = run(cli, "status", "--all", "--json", check=False)
            if result.returncode == 0:
                status = json.loads(result.stdout)
                if not status.get("unopened") and [r["root"] for r in status["roots"]] == [str(root)]:
                    break
            time.sleep(0.5)
        else:
            raise RuntimeError("The login daemon did not reopen its registered root")
        run("sh", "-c", 'echo after > "$HOME/notes/b"')
        run(cli, "sync", "--folder", root)
        run(cli, "verify", "--full", "--folder", root)
        print("PASS systemd user login, automatic root reopen and full verification", flush=True)

        run(service, "uninstall")
        run("test", "!", "-e", unit)
        run("test", "!", "-L", unit.parent / "default.target.wants/syncr.service")
        run("test", "!", "-e", config / "daemon.pid")
        new_login()
        if run(service, "login-status").stdout.strip() != "off" or run(
                "systemctl", "--user", "is-active", "--quiet", "syncr.service", check=False).returncode == 0:
            raise RuntimeError("Service survived removal")
        run(cli, "verify", "--full", "--folder", root, "--passphrase-file", phrase)

        def snapshot():
            result = run("find", root, store, config, phrase, "-type", "f", "-exec", "sha256sum", "{}", "+")
            return sorted(result.stdout.splitlines())

        before = snapshot()
        run("rm", "-r", install, home / ".local/bin/syncr",
            home / ".local/share/applications/io.fginc.syncr.desktop")
        if (not before or snapshot() != before or run("cat", root / "a", root / "b").stdout != "before\nafter\n"):
            raise RuntimeError("Removal changed data, repository, credentials or profile")
        print("PASS user service disabled on next startup and files preserved after uninstall", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    exercise(parser.parse_args().archive)
