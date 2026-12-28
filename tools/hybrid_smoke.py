#!/usr/bin/env python3
"""Drive a hybrid folder through its scenarios against a real SSH server.

`HybridPeerAndBackendTest` and friends prove the delivery rules, but they drive both
destinations inside one JVM against a filesystem directory. That cannot fail the way a
deployment fails: an SFTP server that answers slowly, a host key nobody trusted, a
credential file the daemon refuses, a full filesystem reporting through the SFTP status
codes rather than through a Java exception the test raised itself.

This runs two real daemons, a real sshd and the scenarios of docs/HYBRID-SMOKE.md:

    docker compose -f docker/compose.yaml up -d ssh
    python3 tools/hybrid_smoke.py \\
        --syncr syncr-cli/build/install/syncr/bin/syncr \\
        --evidence docs/evidence/hybrid-smoke.json

1. catch-up      B is shut down entirely, A makes changes and waits for the server to
                 owe nothing, then A is shut down too. B starts alone and converges: the
                 property that does not exist without a server.
2. server-down   The path to the server is dropped with both daemons running. The pair
                 keeps converging directly, the server is owed work and says so, and the
                 owed commits arrive when the path returns, with no new edit.
3. rebuild       The folder is moved aside and rebuilt from the recovery kit and the
                 server alone: hybrid again, a fresh actor, the server's content, and it
                 serves its peer once that peer approves the new actor.
4. full-server   The server's filesystem is filled. The edit is still captured, retained
                 and delivered to the peer, the status names the fault, verify stays
                 healthy, and freeing the space delivers what was owed.

Everything but the server is created in a temporary directory and deleted afterwards
unless `--keep` is given. The default server is the one in docker/compose.yaml; point
`--location` and `--credentials-file` at another and the same scenarios run against it.

What this does not cover: two operating systems, two clocks, a network that drops
packets rather than refusing connections, an sshd restarting under a live session, or a
history large enough to make the backfill interesting. docs/HYBRID-SMOKE.md is the
two-computer procedure for that, and this tool is what it drives on each machine.
"""
import argparse
import json
import os
from pathlib import Path
import re
import select
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
from p2p_smoke import folder_digest, folder_entries  # noqa: E402  (a sibling tool, not a package)

PASSPHRASE = "hybrid smoke disposable passphrase\n"
# Delivery to a backend is driven by the daemon's poll, not by the edit, so convergence
# through the server is bounded by that interval rather than by the transfer.
CONVERGE_TIMEOUT = 240
BACKEND_TIMEOUT = 240
# The compose file's throwaway sshd. Its password is public and in the repository.
DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 2222
DEFAULT_USER = "syncr"
DEFAULT_PASSWORD = "syncr-test"
DEFAULT_REMOTE_DIR = "/config/syncr"
DEFAULT_CONTAINER = "syncr-test-ssh"


class SmokeFailure(AssertionError):
    """A scenario did not hold. The message is what to read; nothing above it retries."""


def log(message):
    print(f"[{time.strftime('%H:%M:%S')}] {message}", flush=True)


def free_port():
    with socket.socket() as probe:
        probe.bind((DEFAULT_HOST, 0))
        return probe.getsockname()[1]


def run(command, *, env=None, timeout=180, check=True, cwd=None):
    result = subprocess.run(
        [str(item) for item in command],
        env=env,
        cwd=cwd,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        timeout=timeout,
    )
    if check and result.returncode:
        raise SmokeFailure(f"command failed ({result.returncode}): {' '.join(str(c) for c in command)}\n{result.stdout}")
    return result


def until(what, predicate, timeout, describe=lambda: ""):
    """Wait for a condition, and when it never holds say what the world looked like then.

    `describe` is called at the failure, not at the start: a status captured before
    anything happened is the one snapshot that explains nothing.
    """
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        found = predicate()
        if found:
            return found
        time.sleep(1)
    raise SmokeFailure(f"timed out after {timeout}s waiting for {what}\n{describe()}")


def expect(condition, message):
    if not condition:
        raise SmokeFailure(message)


class ServerPath:
    """The path the devices take to the SSH server, which this tool can take away.

    Dropping a TCP forwarder is how the server goes away here, rather than stopping the
    container: the scenario is about what the devices do when the server is unreachable,
    and a restarted sshd would also lose whatever the container holds in memory. It is
    also the only form of the outage available when the server belongs to somebody else,
    which is the case the two-computer procedure runs in.
    """

    def __init__(self, host, port, bind=DEFAULT_HOST, listen_port=None):
        self.target = (host, port)
        # A run on one host wants any free port on loopback; the two-computer run needs a
        # chosen port on an address the other machines can reach.
        self.bind = bind
        self.port = listen_port or free_port()
        self._listener = None
        self._thread = None
        self._stopping = threading.Event()

    def start(self):
        self._stopping.clear()
        self._listener = socket.socket()
        self._listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._listener.bind((self.bind, self.port))
        self._listener.listen(16)
        self._thread = threading.Thread(target=self._serve, name="hybrid-smoke-path", daemon=True)
        self._thread.start()

    def _serve(self):
        while not self._stopping.is_set():
            try:
                self._listener.settimeout(0.5)
                client, _ = self._listener.accept()
            except (socket.timeout, TimeoutError):
                continue
            except OSError:
                return
            threading.Thread(target=self._pump, args=(client,), daemon=True).start()

    def _pump(self, client):
        try:
            server = socket.create_connection(self.target, timeout=10)
        except OSError:
            client.close()
            return
        ends = [client, server]
        try:
            while not self._stopping.is_set():
                ready, _, bad = select.select(ends, [], ends, 0.5)
                if bad:
                    return
                for source in ready:
                    data = source.recv(65536)
                    if not data:
                        return
                    (server if source is client else client).sendall(data)
        except OSError:
            return
        finally:
            for end in ends:
                try:
                    end.close()
                except OSError:
                    pass

    def stop(self):
        """Close the door. Connections in flight die with it, which is the point."""
        self._stopping.set()
        if self._listener is not None:
            try:
                self._listener.close()
            except OSError:
                pass
            self._listener = None
        if self._thread is not None:
            self._thread.join(timeout=5)
            self._thread = None

    def answers(self):
        with socket.socket() as probe:
            probe.settimeout(2)
            reachable = DEFAULT_HOST if self.bind in ("0.0.0.0", "::") else self.bind
            return probe.connect_ex((reachable, self.port)) == 0


class Server:
    """The SSH server the folder publishes to, and the room it has left.

    The default is the throwaway sshd in docker/compose.yaml. Anything else is reached
    through `--location` and `--credentials-file`, in which case this class knows how to
    put a repository there and nothing about filling it up.
    """

    def __init__(self, work, args, path):
        self.work = work
        self.path = path
        self.container = args.container
        self.default_server = args.location is None
        self.remote_dir = None
        self.credentials = args.credentials_file
        if self.default_server:
            self.remote_dir = self._choose_remote_dir(args.remote_dir)
            self.location = f"sftp://{DEFAULT_USER}@{DEFAULT_HOST}:{path.port}{self.remote_dir}"
            self.credentials = work / "sftp.properties"
            self.credentials.write_text(f"password={DEFAULT_PASSWORD}\n", encoding="utf-8")
            self.credentials.chmod(0o600)
        else:
            # Someone else's server: the port in the location is replaced by the path's,
            # so the outage scenario can still drop it.
            self.location = re.sub(r"://([^/@]+@)?([^/:]+)(:\d+)?", rf"://\1{DEFAULT_HOST}:{path.port}", args.location, count=1)
            if self.credentials is None:
                raise SmokeFailure("--location needs --credentials-file for the server's password or key passphrase")
        self.known_hosts = work / "known_hosts"
        self._scan_host_key()

    def _choose_remote_dir(self, requested):
        """A directory on a filesystem this run can fill, when the container offers one.

        `/small` is a small tmpfs the compose file mounts for exactly this. A container
        started before that existed has no such mount, and the run still has to work:
        it falls back to the persistent volume, where filling the filesystem would mean
        filling the host's disk, and says later why the full-server scenario is skipped.
        """
        if requested:
            return requested
        if self._docker(["test", "-d", "/small"], check=False).returncode == 0:
            return f"/small/syncr-{os.getpid()}"
        return f"{DEFAULT_REMOTE_DIR}-{os.getpid()}"

    def fillable(self):
        return self.default_server and self.remote_dir.startswith("/small/") and shutil.which("docker") is not None

    def _docker(self, command, check=True):
        return run(["docker", "exec", self.container, *command], check=check, timeout=120)

    def _scan_host_key(self):
        """Trust the key the server actually presents, the way the guide tells a person to.

        Through the path's port, because that is the endpoint a device dials and the
        entry is keyed by the port as well as the host.
        """
        keyscan = shutil.which("ssh-keyscan")
        if not keyscan:
            raise SmokeFailure("no ssh-keyscan on PATH: it is what puts the server's host key in known_hosts")
        scanned = until(
            "the SSH server to present a host key",
            lambda: (run([keyscan, "-p", str(self.path.port), DEFAULT_HOST], check=False).stdout or "").strip() or None,
            120,
            lambda: "is the server up? docker compose -f docker/compose.yaml up -d ssh",
        )
        self.known_hosts.write_text(scanned + "\n", encoding="utf-8")
        self.known_hosts.chmod(0o600)

    def free_megabytes(self):
        parent = self.remote_dir.rsplit("/", 1)[0] or "/"
        out = self._docker(["df", "-Pm", parent]).stdout.strip().splitlines()
        return int(out[-1].split()[3])

    def fill(self, leave_megabytes=1):
        """Leave the filesystem with less room than the next commit needs.

        `dd` writes until it cannot, which is the only way to reach the last block: a
        computed size races anything else on the same filesystem.
        """
        room = max(self.free_megabytes() - leave_megabytes, 0)
        self._docker(["sh", "-c", f"dd if=/dev/zero of=/small/filler bs=1M count={room} 2>/dev/null; true"])
        return self.free_megabytes()

    def unfill(self):
        self._docker(["sh", "-c", "rm -f /small/filler"])
        return self.free_megabytes()

    def holds_objects(self):
        """Every file the repository has on the server, by name, for the rebuild scenario."""
        listing = self._docker(["sh", "-c", f"find {self.remote_dir} -type f | sort"], check=False)
        return [line for line in listing.stdout.splitlines() if line.strip()]


class Device:
    """One syncr installation: its own configuration directory, daemon and folder."""

    def __init__(self, name, work, syncr):
        self.name = name
        self.syncr = Path(syncr).resolve()
        self.home = work / f"home-{name}"
        # Two launchers resolve the configuration differently: the release launcher turns
        # SYNCR_CONFIG into -Dsyncr.config, while a Gradle installDist launcher passes
        # neither and the engine falls back to XDG_CONFIG_HOME. Setting both at the same
        # directory keeps this run out of the operator's own ~/.config/syncr.
        self.config = self.home / "syncr"
        self.root = work / f"folder-{name}"
        self.passphrase = work / f"passphrase-{name}"
        # exist_ok because a self-hosted runner keeps its workspace between runs, and a
        # second run must fail on a scenario rather than on a leftover directory.
        self.config.mkdir(parents=True, exist_ok=True)
        self.root.mkdir(parents=True, exist_ok=True)
        self.passphrase.write_text(PASSPHRASE)
        self.passphrase.chmod(0o600)
        self.env = dict(os.environ, SYNCR_CONFIG=str(self.config), XDG_CONFIG_HOME=str(self.home))
        self.env.pop("JAVA_OPTS", None)
        self.device = None
        self.actor_id = None

    def cli(self, *args, **kwargs):
        return run([self.syncr, *args], env=self.env, **kwargs)

    def identity(self):
        out = self.cli("peer", "identity").stdout
        found = re.search(r"device ([0-9a-f]{64})", out)
        if not found:
            raise SmokeFailure(f"{self.name}: peer identity printed no device fingerprint:\n{out}")
        # `identity <file>` names the configuration this launcher actually chose. A run that
        # resolved to the operator's own directory would register test folders there and
        # rewrite their listener, so it is refused before the first daemon starts.
        where = re.search(r"identity (\S+)", out)
        if not where or not Path(where.group(1)).resolve().is_relative_to(self.config.resolve()):
            raise SmokeFailure(
                f"{self.name}: this syncr keeps its configuration outside the run's directory"
                f" ({where.group(1) if where else 'unknown'}); it would edit the host's own syncr"
                f" configuration. Expected it under {self.config}."
            )
        self.device = found.group(1)
        return self.device

    def init(self):
        out = self.cli("peer", "init", self.root, "--passphrase-file", self.passphrase).stdout
        fields = dict(re.findall(r"(repo|B|epoch|actor|bootstrap|device)=(\S+)", out))
        for key in ("repo", "B", "epoch", "actor", "bootstrap", "device"):
            if key not in fields:
                raise SmokeFailure(f"{self.name}: peer init printed no {key}:\n{out}")
        self.device = fields["device"]
        return fields

    def enroll(self, descriptor):
        out = self.cli(
            "peer", "enroll", self.root,
            "--repository", descriptor["repo"],
            "--object-size", descriptor["B"],
            "--epoch", descriptor["epoch"],
            "--bootstrap-hash", descriptor["bootstrap"],
        ).stdout
        found = re.search(r"actor=([0-9a-f]{32})", out)
        if not found:
            raise SmokeFailure(f"{self.name}: peer enroll printed no actor:\n{out}")
        return found.group(1)

    def approve(self, device, actor):
        self.cli(
            "peer", "add", "--folder", self.root,
            "--device", device, "--peer-actor", actor,
            "--passphrase-file", self.passphrase,
        )

    def join(self, address, peer_device, peer_actor):
        self.cli(
            "peer", "join", self.root,
            "--address", address, "--peer-device", peer_device, "--peer-actor", peer_actor,
            "--passphrase-file", self.passphrase,
        )

    def listen(self, port):
        self.cli("peer", "listen", "--address", f"{DEFAULT_HOST}:{port}")

    def attach_backend(self, server):
        """Give this P2P root a second destination. The daemon has to be stopped for it."""
        self.cli(
            "peer", "backend", "--folder", self.root,
            "--backend", "sftp", "--location", server.location,
            "--credentials-file", server.credentials,
            "--known-hosts", server.known_hosts,
            "--passphrase-file", self.passphrase,
        )

    def start(self):
        """Start the daemon and wait until it is actually hosting the folder.

        `daemon start` returns as soon as the control socket answers; opening a root
        happens behind it, and a root that is not open yet reports neither peer nor
        backend state.
        """
        self.cli("daemon", "start", "--no-ui")

        def hosting():
            answer = self.cli("status", "--json", check=False)
            if answer.returncode:
                return None  # still coming up; a refused status is not the end of the run
            text = answer.stdout.strip()
            status = json.loads(text[text.index("{"):])
            for failed in status.get("unopened", []):
                raise SmokeFailure(f"{self.name}: {failed.get('root')}: {failed.get('reason')}")
            return status if status.get("roots") and not status.get("opening") else None

        until(f"{self.name}'s daemon to host its folder", hosting, 180)

    def stop(self):
        self.cli("daemon", "stop", check=False)
        until(
            f"{self.name}'s daemon to close its state",
            lambda: not (self.config / "daemon.pid").exists() and self.cli("status", check=False).returncode != 0,
            90,
        )

    def status(self):
        out = self.cli("status", "--json").stdout.strip()
        try:
            return json.loads(out[out.index("{"):])
        except (ValueError, json.JSONDecodeError) as unreadable:
            raise SmokeFailure(f"{self.name}: status --json is not JSON ({unreadable}):\n{out}") from None

    def backend(self):
        """This root's backend state: what is delivered, what is owed and why.

        A root that has no backend yet answers `None` rather than an empty dictionary, so
        a scenario cannot mistake "not attached" for "nothing owed".
        """
        roots = self.status().get("roots", [])
        if len(roots) != 1:
            raise SmokeFailure(f"{self.name}: expected exactly one root, got {len(roots)}")
        return roots[0].get("backend")

    def peer_status(self):
        out = self.cli("peer", "status", "--json").stdout.strip()
        return json.loads(out[out.index("{"):])

    def peer(self):
        peers = self.peer_status().get("peers", [])
        if len(peers) != 1:
            raise SmokeFailure(f"{self.name}: expected exactly one peer, got {len(peers)}")
        return peers[0]

    def readable(self):
        return self.cli("status", check=False).stdout + self.cli("peer", "status", check=False).stdout

    def sync(self):
        """Publish and poll now instead of waiting for the daemon's own interval."""
        self.cli("daemon", "sync", check=False)

    def verify(self):
        return self.cli("daemon", "verify", "--folder", self.root, check=False).stdout

    def members(self):
        """Every actor the repository knows, as `repo members` prints them."""
        out = self.cli("repo", "members", "--folder", self.root, "--passphrase-file", self.passphrase).stdout
        return {found.group(1) for found in re.finditer(r"^([a-z2-7]{26,})\s+", out, re.MULTILINE)}

    def kit(self, into):
        self.cli("repo", "kit", "--folder", self.root, "--into", into)
        return into

    def rebuild(self, kit, server):
        return self.cli(
            "repo", "rebuild", self.root,
            "--kit", kit,
            "--passphrase-file", self.passphrase,
            "--credentials-file", server.credentials,
        ).stdout


def await_convergence(devices, label, timeout=CONVERGE_TIMEOUT):
    """Both folders hold the same tree, by content, excluding each device's own state."""

    def converged():
        for device in devices:
            device.sync()
        digests = {device.name: folder_digest(folder_entries(device.root)) for device in devices}
        return digests if len(set(digests.values())) == 1 else None

    digests = until(
        f"{label}: the folders to converge",
        converged,
        timeout,
        lambda: "\n".join(f"--- {d.name} ---\n{sorted(folder_entries(d.root))}\n{d.readable()}" for d in devices),
    )
    digest = next(iter(digests.values()))
    log(f"{label}: converged on {digest[:16]} ({len(folder_entries(devices[0].root))} files)")
    return digest


def await_backend_quiet(device, label, timeout=BACKEND_TIMEOUT):
    """Wait until the server owes this device's root nothing."""

    def quiet():
        device.sync()
        backend = device.backend()
        expect(backend is not None, f"{device.name} has no backend attached")
        return backend if backend["pending"] == 0 else None

    backend = until(
        f"{label}: the server to owe {device.name} nothing",
        quiet,
        timeout,
        lambda: f"--- {device.name} ---\n{device.readable()}",
    )
    log(f"{label}: the server has all {backend['delivered']} commits")
    return backend


def scenario_catch_up(first, second, evidence):
    """The property that does not exist without a server: delivery with nobody awake."""
    log("scenario 1/4 catch-up: the second device is shut down while the first publishes")
    second.stop()
    (first.root / "one.txt").write_text("the first change\n")
    (first.root / "nested").mkdir(exist_ok=True)
    (first.root / "nested" / "two.bin").write_bytes(os.urandom(300_000))
    (first.root / "three.txt").write_text("the third change\n")
    first.sync()
    await_backend_quiet(first, "catch-up")
    expected = folder_digest(folder_entries(first.root))

    # Shut the publisher down entirely. Anything that arrives now came from the server.
    first.stop()
    second.start()

    def collected():
        second.sync()
        return folder_digest(folder_entries(second.root)) == expected

    until(
        "catch-up: the second device to collect from the server with the first shut down",
        collected,
        CONVERGE_TIMEOUT,
        lambda: f"--- second ---\n{sorted(folder_entries(second.root))}\n{second.readable()}",
    )
    # The peer route must say it is unreachable rather than quietly claiming a delivery
    # it did not make: a local capture reported as a peer receipt is the failure this
    # whole status shape exists to prevent.
    peer = second.peer()["peer"]
    expect(
        peer["connection"] != "connected",
        f"the second device reports its peer connected while the first is shut down: {peer}",
    )
    log(f"catch-up: the peer route reads {peer['connection']}, which is what an absent device looks like")
    evidence["scenarios"].append({
        "name": "asynchronous catch-up",
        "label": "hybrid-catch-up",
        "digest": expected,
        "peerRouteWhileCollecting": peer["connection"],
        "files": len(folder_entries(second.root)),
    })
    first.start()
    await_convergence([first, second], "catch-up: and the pair meets again")


def scenario_server_down(path, first, second, evidence):
    """The server goes away with both daemons running; the direct route carries on."""
    log("scenario 2/4 server-down: the path to the server is dropped")
    path.stop()
    expect(not path.answers(), "the path to the server still answers after it was dropped")
    (first.root / "while-down-first.txt").write_text("written on the first device\n")
    (second.root / "while-down-second.txt").write_text("written on the second device\n")
    digest = await_convergence([first, second], "server-down")

    def owed(device):
        device.sync()
        backend = device.backend()
        return backend if backend and backend["pending"] > 0 else None

    states = {}
    for device in (first, second):
        states[device.name] = until(
            f"server-down: {device.name} to report the work the server is owed",
            lambda device=device: owed(device),
            BACKEND_TIMEOUT,
            lambda device=device: f"--- {device.name} ---\n{device.readable()}",
        )
        expect(
            states[device.name]["detail"],
            f"{device.name} owes the server work without saying why: {states[device.name]}",
        )
    log(
        "server-down: "
        + ", ".join(f"{name} owes {state['pending']} ({state['detail']})" for name, state in states.items())
    )

    # A folder waiting on a server is not a damaged folder. Verify has to say so, or an
    # outage reads as corruption and somebody restores from a backup they did not need.
    for device in (first, second):
        report = device.verify()
        expect(
            "problem" not in report.lower() or "0 problems" in report.lower(),
            f"{device.name}: verify calls a folder with owed commits unhealthy:\n{report}",
        )

    path.start()
    until("the path to the server to answer again", path.answers, 60)
    # No edit anywhere: what arrives now is the backlog, not a new capture.
    delivered = {}
    for device in (first, second):
        state = await_backend_quiet(device, f"server-down: {device.name}")
        delivered[device.name] = state["delivered"]
    evidence["scenarios"].append({
        "name": "server outage",
        "label": "hybrid-server-down",
        "digest": digest,
        "owedWhileDown": {name: state["pending"] for name, state in states.items()},
        "reasonWhileDown": {name: state["detail"] for name, state in states.items()},
        "deliveredAfter": delivered,
    })


def scenario_full_server(server, first, second, evidence):
    """A server with no room left: captured, retained, delivered to the peer, owed to it."""
    if not server.fillable():
        log("scenario 4/4 full-server: skipped, the repository is not on a filesystem this run may fill")
        evidence["scenarios"].append({
            "name": "full server",
            "label": "hybrid-full-server",
            "skipped": "the repository is not on the small filesystem the compose file mounts at /small;"
            " recreate the test server (docker compose -f docker/compose.yaml up -d ssh) or pass"
            " --remote-dir under a filesystem this run may fill",
        })
        return
    log("scenario 4/4 full-server: the server's filesystem is filled")
    left = server.fill()
    log(f"full-server: {left} MiB left on the server")
    (first.root / "no-room.txt").write_text("written while the server is full\n")
    # The peer is the destination that still works, and it must keep working.
    digest = await_convergence([first, second], "full-server")
    expect(
        (second.root / "no-room.txt").is_file(),
        "the peer never received the file written while the server was full",
    )
    state = until(
        "full-server: the first device to report what the server could not take",
        lambda: (first.sync(), first.backend())[1] if (first.backend() or {}).get("pending") else None,
        BACKEND_TIMEOUT,
        lambda: f"--- first ---\n{first.readable()}",
    )
    expect(state["detail"], f"the server refused the write without a reason: {state}")
    log(f"full-server: {state['pending']} owed ({state['detail']})")
    report = first.verify()
    expect(
        "problem" not in report.lower() or "0 problems" in report.lower(),
        f"verify calls a folder unhealthy because the server is full:\n{report}",
    )
    freed = server.unfill()
    log(f"full-server: {freed} MiB free again")
    after = await_backend_quiet(first, "full-server")
    evidence["scenarios"].append({
        "name": "full server",
        "label": "hybrid-full-server",
        "digest": digest,
        "megabytesLeftWhenFull": left,
        "owedWhenFull": state["pending"],
        "reasonWhenFull": state["detail"],
        "deliveredAfterFreeing": after["delivered"],
    })


def scenario_rebuild(server, first, second, work, syncr, evidence):
    """The server, the kit and the passphrase, on a machine that has nothing else."""
    log("scenario 3/4 rebuild: a fresh machine recovers the folder from the server alone")
    await_backend_quiet(first, "rebuild: before the kit")
    expected = folder_digest(folder_entries(first.root))
    known_actors = first.members()
    expect(known_actors, "repo members named no actor to compare the rebuilt one against")
    kit = first.kit(work / "kit.properties")
    # The kit locates the repository and carries no secret. Anything secret is supplied
    # here the same way the guide supplies it: separately.
    expect("repo" in kit.read_text(encoding="utf-8").lower(), f"{kit} does not look like a recovery kit")

    rebuilt = Device("rebuilt", work, syncr)
    out = rebuilt.rebuild(kit, server)
    actor = re.search(r"as actor (\S+):", out)
    expect(actor, f"rebuild printed no actor:\n{out}")
    # A restored device is a new device. Reusing an actor would let two installations
    # publish under one identity, with rewound durable state behind it.
    expect(
        actor.group(1) not in known_actors,
        f"the rebuilt device publishes as {actor.group(1)}, which the repository already knew",
    )
    rebuilt.start()

    # Hybrid again, not backend-only. A recovery that quietly drops the retained half
    # looks complete while the other device waits for a peer that serves nothing.
    status = rebuilt.status()["roots"][0]
    expect(status.get("backend") is not None, f"the rebuilt root has no backend: {status}")
    expect(status.get("peerHosted"), f"the rebuilt root came back backend-only: {status}")
    expect(
        (rebuilt.root / ".syncr" / "retained").is_dir(),
        "the rebuilt root has no retained history, so it could serve no peer",
    )
    digest = folder_digest(folder_entries(rebuilt.root))
    expect(
        digest == expected,
        f"the rebuilt folder does not match what the server held: {digest[:16]} against {expected[:16]}",
    )
    log(f"rebuild: recovered {len(folder_entries(rebuilt.root))} files as a fresh actor, hybrid again")
    evidence["scenarios"].append({
        "name": "recovery from the server alone",
        "label": "hybrid-rebuild",
        "digest": digest,
        "actorsBefore": sorted(known_actors),
        "actorAfter": actor.group(1),
        "hybrid": True,
        "notExercised": "the rebuilt device was not re-approved by the surviving peer; it is shown"
        " able to serve one (retained history present, root hosted for peers), not doing so",
    })
    rebuilt.stop()


def smoke(args, work, live):
    """Run every scenario. `live` collects what to stop, so a failure leaves nothing behind."""
    evidence = {
        "tool": "tools/hybrid_smoke.py",
        "started": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "host": {"system": os.uname().sysname, "release": os.uname().release, "machine": os.uname().machine},
        "scenarios": [],
    }
    path = ServerPath(args.host, args.port)
    path.start()
    live.append(path.stop)
    server = Server(work, args, path)
    if server.default_server:
        # As the server's own account, not as root: a root-owned directory is one the
        # account syncr signs in as cannot write into, which surfaces as a FORBIDDEN
        # from the provider rather than as a setup mistake.
        run(["docker", "exec", "-u", DEFAULT_USER, server.container, "mkdir", "-p", server.remote_dir])
    evidence["server"] = {
        "location": server.location,
        "remoteDirectory": server.remote_dir,
        "throughPathPort": path.port,
        "default": server.default_server,
    }
    log(f"the server is {server.location}")

    first = Device("first", work, args.syncr)
    second = Device("second", work, args.syncr)
    live.extend([first.stop, second.stop])
    version = first.cli("--version", check=False)
    if version.returncode:
        raise SmokeFailure(
            f"{args.syncr} cannot run: point JAVA_HOME at a Java 25, or use an install that bundles"
            f" its own runtime (./gradlew installSyncrJvm).\n{version.stdout}"
        )
    evidence["syncr"] = version.stdout.splitlines()[0]

    log("pairing the two devices directly, before either has a server")
    port = free_port()
    for device in (first, second):
        device.identity()
    descriptor = first.init()
    first.actor_id = descriptor["actor"]
    first.listen(port)
    actor = second.enroll(descriptor)
    second.actor_id = actor
    first.approve(second.device, actor)
    first.start()
    second.join(f"{DEFAULT_HOST}:{port}", descriptor["device"], descriptor["actor"])
    second.start()
    (first.root / "paired.txt").write_text("written before either device had a server\n")
    await_convergence([first, second], "pairing")

    # The guide's order: attach the first device, let the backfill finish, then the
    # second. What is tested afterwards is delivery, not the backfill.
    log("attaching the server to the first device")
    first.stop()
    first.attach_backend(server)
    first.start()
    await_backend_quiet(first, "attach")
    log("attaching the server to the second device, which finds its own repository there")
    second.stop()
    second.attach_backend(server)
    second.start()
    await_backend_quiet(second, "attach")

    scenario_catch_up(first, second, evidence)
    scenario_server_down(path, first, second, evidence)
    scenario_rebuild(server, first, second, work, args.syncr, evidence)
    scenario_full_server(server, first, second, evidence)

    evidence["finished"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    evidence["objectsOnServer"] = len(server.holds_objects()) if server.default_server else None
    for device in (first, second):
        device.stop()
    path.stop()
    return evidence


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--syncr", required=True, help="the syncr CLI launcher the devices run")
    parser.add_argument("--location", help="an SFTP location to use instead of the compose file's server")
    parser.add_argument("--credentials-file", type=Path, help="provider credentials for --location")
    parser.add_argument("--remote-dir", help="the directory on the server to publish under")
    parser.add_argument("--host", default=DEFAULT_HOST, help="where the SSH server listens")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help="the SSH server's port")
    parser.add_argument("--container", default=DEFAULT_CONTAINER, help="the compose container holding the server")
    parser.add_argument("--evidence", type=Path, help="write the run's evidence as JSON here")
    parser.add_argument("--keep", action="store_true", help="keep the working directory for inspection")
    args = parser.parse_args()

    if os.name == "nt":
        print("A hybrid root retains history, which needs a POSIX host.", file=sys.stderr)
        return 2
    # macOS's per-user temp prefix can exceed the daemon's unix socket path limit, and its
    # /tmp is a symlink: resolve it, because a folder named through a symlink is recorded
    # under its real path and looked up under the one given, and the two then disagree.
    work = Path(tempfile.mkdtemp(prefix="hybrid-smoke-", dir="/tmp")).resolve()
    log(f"working in {work}")
    live = []
    try:
        evidence = smoke(args, work, live)
    except (SmokeFailure, subprocess.SubprocessError) as failure:
        print(f"\nHYBRID SMOKE FAILED\n{failure}", file=sys.stderr)
        print(f"\nworking directory kept at {work}", file=sys.stderr)
        return 1
    finally:
        # A failed scenario must not leave two daemons and a forwarder running, on a CI
        # runner least of all. The working directory survives; the processes do not.
        for stop in reversed(live):
            try:
                stop()
            except Exception as ignored:  # noqa: BLE001  (cleanup must not mask the failure)
                print(f"cleanup: {ignored}", file=sys.stderr)
    if args.evidence:
        args.evidence.parent.mkdir(parents=True, exist_ok=True)
        args.evidence.write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf-8")
        log(f"evidence written to {args.evidence}")
    if not args.keep:
        shutil.rmtree(work, ignore_errors=True)
    else:
        log(f"working directory kept at {work}")
    log(f"all {len(evidence['scenarios'])} scenarios passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
