#!/usr/bin/env python3
"""The hybrid smoke run, on two machines and a server that is neither of them.

`hybrid_smoke.py` runs the same four scenarios on one host, which is where they are
cheap to fail. What it cannot observe is what HYBRID-13 asks for: two operating
systems, two clocks, a network between the devices, and an SSH server that does not
die when one of them does.

Three processes, one per machine, coordinated through `p2p_rendezvous.py`:

    # on the server's machine
    python3 tools/hybrid_two_computer.py server --bind 100.x.y.z --evidence server.json

    # on the first device, which also accepts the peer connection
    python3 tools/hybrid_two_computer.py first  --syncr <launcher> \\
        --rendezvous 100.x.y.z:45998 --peer-port 45997 --work ./run --evidence first.json

    # on the second device
    python3 tools/hybrid_two_computer.py second --syncr <launcher> \\
        --rendezvous 100.x.y.z:45998 --work ./run --evidence second.json

Each role runs its own half of every scenario and waits at the barriers between them,
so a step that never happens fails as a timeout naming the key it waited for rather
than as a folder that quietly never converged.

The server is the rendezvous as well, because it is the one machine that is up for the
whole run and belongs to neither device. Its sshd is the container from
`docker/compose.yaml`, bound to loopback, with a forwarder in front of it on the
tailnet address: the outage scenario drops the forwarder, so the repository on the
container's small filesystem survives an outage that a restart would have erased.

The maintainers also run it with a workflow, on machines of their own.
"""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import threading
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
import p2p_rendezvous  # noqa: E402  (a sibling tool, not a package)
from hybrid_smoke import (  # noqa: E402
    Device,
    ServerPath,
    SmokeFailure,
    expect,
    log,
    run,
    until,
)
from p2p_smoke import folder_digest, folder_entries  # noqa: E402

# A barrier is not a poll: the other machine may be building, and a device that has
# stopped its daemon for a scenario is deliberately doing nothing for a while.
BARRIER = 1200
CONVERGE = 600
BACKEND = 600
CONTAINER = "syncr-test-ssh"
REMOTE_PARENT = "/small"
SSH_USER = "syncr"
SSH_PASSWORD = "syncr-test"


class Meeting:
    """The rendezvous, as the two devices and the server see it."""

    def __init__(self, host, port):
        self.host = host
        self.port = port

    def put(self, key, value=""):
        answer = p2p_rendezvous.ask(self.host, self.port, {"action": "put", "key": key, "value": str(value)})
        if not answer.get("ok"):
            raise SmokeFailure(f"cannot publish {key}: {answer.get('error')}")
        log(f"published {key}")

    def get(self, key, timeout=BARRIER):
        """Blocks until the other machine publishes the key, or says which one it waited for."""
        deadline = time.monotonic() + timeout
        while True:
            # The server holds the request open until the key arrives, so ask it to wait
            # no longer than this barrier has left: a short barrier must fail when it
            # says it will, not one server-side wait later.
            remaining = max(1, min(60, int(deadline - time.monotonic())))
            try:
                answer = p2p_rendezvous.ask(self.host, self.port, {"action": "get", "key": key, "timeout": remaining})
            except OSError as unreachable:
                if time.monotonic() >= deadline:
                    raise SmokeFailure(f"the rendezvous stopped answering while waiting for {key}: {unreachable}")
                time.sleep(3)
                continue
            if answer.get("ok"):
                log(f"received {key}")
                return answer["value"]
            if time.monotonic() >= deadline:
                raise SmokeFailure(f"timed out after {timeout}s waiting for {key} from the other machine")

    @classmethod
    def find(cls, candidates, port, timeout=BARRIER):
        """The first candidate that answers, so a job need not know which runner it got."""
        deadline = time.monotonic() + timeout
        while True:
            for host in candidates:
                try:
                    p2p_rendezvous.ask(host, port, {"action": "get", "key": "hello", "timeout": 1}, connect_timeout=3)
                    log(f"the rendezvous is {host}:{port}")
                    return cls(host, port)
                except OSError:
                    continue
            if time.monotonic() >= deadline:
                raise SmokeFailure(f"no rendezvous answered on {candidates} port {port}")
            time.sleep(5)


class RemoteServer:
    """What the two devices are told about the server, and what it can do to itself."""

    def __init__(self, address, remote_dir, known_hosts, credentials):
        self.address = address
        self.remote_dir = remote_dir
        self.known_hosts = known_hosts
        self.credentials = credentials

    @property
    def location(self):
        return f"sftp://{SSH_USER}@{self.address}{self.remote_dir}"


def credentials_file(work):
    path = work / "sftp.properties"
    path.write_text(f"password={SSH_PASSWORD}\n", encoding="utf-8")
    path.chmod(0o600)
    return path


def scan_host_key(work, address, attempts=60):
    """Trust the key the server presents, the way the guide tells a person to."""
    keyscan = shutil.which("ssh-keyscan")
    if not keyscan:
        raise SmokeFailure("no ssh-keyscan on PATH: it is what puts the server's host key in known_hosts")
    host, port = address.rsplit(":", 1)
    scanned = until(
        f"the SSH server at {address} to present a host key",
        lambda: (run([keyscan, "-p", port, host], check=False).stdout or "").strip() or None,
        attempts * 5,
    )
    path = work / "known_hosts"
    path.write_text(scanned + "\n", encoding="utf-8")
    path.chmod(0o600)
    return path


def versions(device, path, credentials):
    """What `syncr history` lists for one path, oldest first: (version id, the line).

    Every entry names a base32 version id, with a marker for the one at the path and for a
    current version sitting beside it; the legend line at the end names no version, which
    is what keeps it out of this list.
    """
    out = device.cli(
        "history", path,
        "--folder", device.root,
        "--passphrase-file", device.passphrase,
        "--credentials-file", credentials,
    ).stdout
    found = []
    for line in out.splitlines():
        match = re.match(r"^[*+ ]?\s*([a-z2-7]{26})\s", line)
        if match:
            found.append((match.group(1), line.strip()))
    return found


def extract(device, path, version, into, credentials):
    """One old version, out of history and onto the disk, without touching the current one."""
    device.cli(
        "restore", path,
        "--version", version,
        "--folder", device.root,
        "--passphrase-file", device.passphrase,
        "--credentials-file", credentials,
        "--into", into,
    )
    return (Path(into) / path).read_text(encoding="utf-8")


def backend_of(device, label):
    """This device's backend state, refusing to read a root that has none as "nothing owed"."""
    backend = device.backend()
    expect(backend is not None, f"{label}: this root has no backend attached")
    return backend


def await_backend_quiet(device, label, timeout=BACKEND):
    def quiet():
        device.sync()
        backend = backend_of(device, label)
        return backend if backend["pending"] == 0 else None

    backend = until(
        f"{label}: the server to owe this device nothing",
        quiet,
        timeout,
        lambda: device.readable(),
    )
    log(f"{label}: the server has all {backend['delivered']} commits")
    return backend


def await_owed(device, label, timeout=BACKEND):
    def owed():
        device.sync()
        backend = backend_of(device, label)
        return backend if backend["pending"] > 0 else None

    backend = until(
        f"{label}: this device to report the work the server is owed",
        owed,
        timeout,
        lambda: device.readable(),
    )
    expect(backend["detail"], f"{label}: work is owed with no reason given: {backend}")
    log(f"{label}: {backend['pending']} owed ({backend['detail']})")
    return backend


def await_file(device, name, label, timeout=CONVERGE):
    until(
        f"{label}: {name} to arrive over the direct route",
        lambda: (device.sync(), (device.root / name).is_file())[1],
        timeout,
        lambda: f"{sorted(folder_entries(device.root))}\n{device.readable()}",
    )
    log(f"{label}: {name} arrived")


def await_digest(device, expected, label, timeout=CONVERGE):
    until(
        f"{label}: this folder to match the other machine's",
        lambda: (device.sync(), folder_digest(folder_entries(device.root)) == expected)[1],
        timeout,
        lambda: f"{sorted(folder_entries(device.root))}\n{device.readable()}",
    )
    log(f"{label}: converged on {expected[:16]} ({len(folder_entries(device.root))} files)")


def healthy(device, label):
    report = device.verify()
    expect(
        "problem" not in report.lower() or "0 problems" in report.lower(),
        f"{label}: verify calls this folder unhealthy:\n{report}",
    )
    return report.strip().splitlines()[-1] if report.strip() else ""


def server_role(args):
    """The machine that is neither device: the rendezvous, the sshd and the path to it."""
    evidence = {"role": "server", "host": platform_note(), "started": stamp(), "events": []}
    store = p2p_rendezvous.Store()
    rendezvous = p2p_rendezvous.Server(("0.0.0.0", args.rendezvous_port), store)
    threading.Thread(target=rendezvous.serve_forever, daemon=True).start()
    log(f"rendezvous listening on 0.0.0.0:{args.rendezvous_port}")
    meeting = Meeting("127.0.0.1", args.rendezvous_port)

    run(["docker", "compose", "-f", args.compose, "up", "-d", "ssh"], timeout=600)
    # Not "the container is running": the image's init creates the account the devices
    # sign in as, and a container that has just been created answers `docker exec` as root
    # a good second before that account exists.
    until(
        f"the sshd container to have its {SSH_USER} account",
        lambda: run(["docker", "exec", "-u", SSH_USER, CONTAINER, "true"], check=False).returncode == 0,
        300,
    )
    remote_dir = f"{REMOTE_PARENT}/syncr-{int(time.time())}"
    small = run(["docker", "exec", CONTAINER, "sh", "-c", f"test -d {REMOTE_PARENT} && echo yes"], check=False)
    expect(
        "yes" in small.stdout,
        f"the container has no {REMOTE_PARENT}: recreate it (docker compose -f {args.compose} up -d ssh) so the"
        " full-server scenario has a filesystem it may fill",
    )
    # As the account the devices sign in as: a root-owned directory is one they cannot
    # write into, and it surfaces as a permission failure from the provider.
    run(["docker", "exec", "-u", SSH_USER, CONTAINER, "mkdir", "-p", remote_dir])

    # The container stays on loopback and the forwarder is what the devices dial, so the
    # compose file's public password is never reachable except through this address — and
    # dropping the forwarder is the outage, with the repository on the tmpfs untouched.
    path = ServerPath("127.0.0.1", args.ssh_port, bind=args.bind, listen_port=args.forward_port)
    path.start()
    address = f"{args.bind}:{args.forward_port}"
    log(f"the server is {address} -> 127.0.0.1:{args.ssh_port}, repository under {remote_dir}")

    meeting.put("server-address", address)
    meeting.put("server-remote-dir", remote_dir)
    meeting.put("server-node", platform_note()["node"])
    evidence["server"] = {"address": address, "remoteDirectory": remote_dir, "container": CONTAINER}

    meeting.get("s2-stop-server")
    path.stop()
    expect(not path.answers(), "the path to the server still answers after it was dropped")
    log("the path to the server is down")
    evidence["events"].append({"at": stamp(), "what": "path dropped"})
    meeting.put("s2-server-down")

    meeting.get("s2-start-server")
    path.start()
    until("the path to the server to answer again", path.answers, 120)
    log("the path to the server is up")
    evidence["events"].append({"at": stamp(), "what": "path restored"})
    meeting.put("s2-server-up")

    meeting.get("s4-fill")
    free = fill(args, REMOTE_PARENT)
    log(f"the server has {free} MiB left")
    evidence["events"].append({"at": stamp(), "what": "filesystem filled", "megabytesLeft": free})
    meeting.put("s4-filled", str(free))

    meeting.get("s4-free")
    freed = unfill(args, REMOTE_PARENT)
    log(f"the server has {freed} MiB free again")
    evidence["events"].append({"at": stamp(), "what": "space freed", "megabytesFree": freed})
    meeting.put("s4-freed", str(freed))

    outcome = meeting.get("finished", timeout=BARRIER)
    evidence["devicesReported"] = outcome
    evidence["objectsOnServer"] = len(
        [line for line in run(
            ["docker", "exec", CONTAINER, "sh", "-c", f"find {remote_dir} -type f | sort"], check=False
        ).stdout.splitlines() if line.strip()]
    )
    path.stop()
    rendezvous.shutdown()
    evidence["finished"] = stamp()
    return evidence


def free_megabytes(args, where):
    out = run(["docker", "exec", CONTAINER, "df", "-Pm", where]).stdout.strip().splitlines()
    return int(out[-1].split()[3])


def fill(args, where, leave=1):
    room = max(free_megabytes(args, where) - leave, 0)
    run(
        ["docker", "exec", CONTAINER, "sh", "-c", f"dd if=/dev/zero of={where}/filler bs=1M count={room} 2>/dev/null; true"],
        timeout=600,
    )
    return free_megabytes(args, where)


def unfill(args, where):
    run(["docker", "exec", CONTAINER, "sh", "-c", f"rm -f {where}/filler"])
    return free_megabytes(args, where)


def stamp():
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def platform_note():
    system = os.uname()
    return {"system": system.sysname, "release": system.release, "machine": system.machine, "node": system.nodename}


def distinct(what, other_node, allow_one_machine):
    """Three roles, three machines — unless a rehearsal says otherwise, out loud.

    A run where two jobs shared a runner would pass and prove less than it claims, so the
    devices check rather than assume. Running all three roles on one host is still useful
    for rehearsing the choreography before it costs three machines, and that is the only
    thing `--allow-one-machine` is for; a recorded result must not use it.
    """
    if other_node != platform_note()["node"]:
        return True
    if allow_one_machine:
        log(f"WARNING: {what} is on this machine; this run rehearses the choreography and proves nothing else")
        return False
    raise SmokeFailure(
        f"{what} is on this machine ({other_node}); the run needs three, and two jobs shared a runner"
    )


def meet_the_server(meeting, work, allow_one_machine=False):
    """What both devices need before they can attach: the address, the path, the key."""
    address = meeting.get("server-address")
    remote_dir = meeting.get("server-remote-dir")
    # The whole point of this run is a server that does not die with a device.
    distinct("the server", meeting.get("server-node"), allow_one_machine)
    return RemoteServer(address, remote_dir, scan_host_key(work, address), credentials_file(work))


def clear(work):
    """This run's own directory, emptied: a self-hosted runner keeps its workspace.

    Reusing a folder that already holds a repository would pair a device with history it
    is not supposed to have yet, and the failure would land several scenarios later.
    """
    work = Path(work).resolve()
    if work.exists():
        log(f"clearing {work} from an earlier run")
        shutil.rmtree(work)
    work.mkdir(parents=True)
    return work


def first_role(args):
    """The device that accepts the peer connection and attaches to the server first."""
    work = clear(args.work)
    meeting = Meeting.find(args.rendezvous_hosts, args.rendezvous_port)
    evidence = {"role": "first", "host": platform_note(), "started": stamp(), "scenarios": []}

    device = Device("first", work, args.syncr)
    evidence["syncr"] = device.cli("--version").stdout.splitlines()[0]
    device.identity()
    descriptor = device.init()
    device.listen(args.peer_port)
    meeting.put("descriptor", json.dumps(descriptor))
    meeting.put("first-address", f"{args.address}:{args.peer_port}")
    device.start()

    meeting.put("first-node", platform_note()["node"])
    joiner = json.loads(meeting.get("joiner"))
    device.stop()
    device.approve(joiner["device"], joiner["actor"])
    device.start()
    meeting.put("approved")
    meeting.get("joined")

    (device.root / "from-first.txt").write_text("written on the first device\n", encoding="utf-8")
    server = meet_the_server(meeting, work, args.allow_one_machine)
    log(f"attaching {server.location}")
    device.stop()
    device.attach_backend(server)
    device.start()
    await_backend_quiet(device, "attach")
    meeting.put("first-attached")
    meeting.get("second-attached")
    evidence["server"] = {"location": server.location, "address": server.address, "node": meeting.get("server-node")}

    scenario_catch_up_first(meeting, device, evidence)
    scenario_server_down_first(meeting, device, evidence)
    scenario_rebuild_first(meeting, device, server, work, args, evidence)
    scenario_full_server_first(meeting, device, evidence)

    meeting.put("finished", "the first device finished every scenario")
    device.stop()
    evidence["finished"] = stamp()
    return evidence


def second_role(args):
    """The joining device: it dials out, and it is the one shut down for the catch-up."""
    work = clear(args.work)
    meeting = Meeting.find(args.rendezvous_hosts, args.rendezvous_port)
    evidence = {"role": "second", "host": platform_note(), "started": stamp(), "scenarios": []}

    device = Device("second", work, args.syncr)
    evidence["syncr"] = device.cli("--version").stdout.splitlines()[0]
    device.identity()
    descriptor = json.loads(meeting.get("descriptor"))
    address = meeting.get("first-address")
    peer_node = meeting.get("first-node")
    distinct("the other device", peer_node, args.allow_one_machine)
    actor = device.enroll(descriptor)
    meeting.put("joiner", json.dumps({"device": device.device, "actor": actor}))
    meeting.get("approved")

    # Content only this device has: joining preserves a folder rather than blanking it.
    (device.root / "from-second.txt").write_text("written on the second device\n", encoding="utf-8")
    device.join(address, descriptor["device"], descriptor["actor"])
    device.start()
    meeting.put("joined")

    server = meet_the_server(meeting, work, args.allow_one_machine)
    meeting.get("first-attached")
    log(f"attaching {server.location}")
    device.stop()
    device.attach_backend(server)
    device.start()
    await_backend_quiet(device, "attach")
    meeting.put("second-attached")
    evidence["server"] = {"location": server.location, "address": server.address, "node": meeting.get("server-node")}
    evidence["peerNode"] = peer_node

    scenario_catch_up_second(meeting, device, evidence)
    scenario_server_down_second(meeting, device, evidence)
    scenario_full_server_second(meeting, device, evidence)

    meeting.get("finished")
    device.stop()
    evidence["finished"] = stamp()
    return evidence


def scenario_catch_up_first(meeting, device, evidence):
    """Three changes, delivered to the server, with the other device shut down."""
    log("scenario 1/4 catch-up: the second device is shut down while this one publishes")
    meeting.get("s1-second-down")
    (device.root / "one.txt").write_text("the first change\n", encoding="utf-8")
    nested = device.root / "nested"
    nested.mkdir(exist_ok=True)
    (nested / "two.bin").write_bytes(os.urandom(300_000))
    (device.root / "three.txt").write_text("the third change\n", encoding="utf-8")
    device.sync()
    backend = await_backend_quiet(device, "catch-up")
    digest = folder_digest(folder_entries(device.root))
    meeting.put("s1-digest", digest)

    # Shut the publisher down entirely. Anything the other device gains now came from
    # the server, because there is nothing else left to give it.
    device.stop()
    meeting.put("s1-first-down")
    peer_report = meeting.get("s1-second-converged", timeout=BARRIER)
    device.start()
    evidence["scenarios"].append({
        "name": "asynchronous catch-up",
        "label": "hybrid-catch-up",
        "digest": digest,
        "deliveredBeforeShutdown": backend["delivered"],
        "peerReported": json.loads(peer_report),
    })


def scenario_catch_up_second(meeting, device, evidence):
    log("scenario 1/4 catch-up: this device is shut down while the other publishes")
    device.stop()
    meeting.put("s1-second-down")
    meeting.get("s1-first-down")
    device.start()
    expected = meeting.get("s1-digest")
    await_digest(device, expected, "catch-up", timeout=CONVERGE)
    # The peer route must say the other device is absent rather than claim a delivery it
    # did not make: a local capture reported as a peer receipt is the failure the four
    # separate progress numbers exist to prevent.
    peer = device.peer()["peer"]
    expect(
        peer["connection"] != "connected",
        f"this device reports its peer connected while the other machine is shut down: {peer}",
    )
    report = {"digest": expected, "peerRouteWhileCollecting": peer["connection"], "files": len(folder_entries(device.root))}
    log(f"catch-up: collected {report['files']} files with the peer {peer['connection']}")
    meeting.put("s1-second-converged", json.dumps(report))
    evidence["scenarios"].append({"name": "asynchronous catch-up", "label": "hybrid-catch-up", **report})


def scenario_server_down_first(meeting, device, evidence):
    """The server goes away with both daemons up; the direct route carries on."""
    log("scenario 2/4 server-down: asking the server's machine to drop the path")
    meeting.put("s2-stop-server")
    meeting.get("s2-server-down")

    (device.root / "while-down-first.txt").write_text("written on the first device\n", encoding="utf-8")
    meeting.put("s2-first-edited")
    meeting.get("s2-second-edited")
    await_file(device, "while-down-second.txt", "server-down")
    owed = await_owed(device, "server-down")
    report = healthy(device, "server-down")

    meeting.put("s2-first-ready")
    meeting.get("s2-second-ready")
    meeting.put("s2-start-server")
    meeting.get("s2-server-up")
    # No edit anywhere: what arrives now is the backlog, not a new capture.
    delivered = await_backend_quiet(device, "server-down")
    digest = folder_digest(folder_entries(device.root))
    meeting.put("s2-first-digest", digest)
    peer_digest = meeting.get("s2-second-digest")
    expect(
        digest == peer_digest,
        f"the two folders disagree after the outage: {digest[:16]} against {peer_digest[:16]}",
    )
    evidence["scenarios"].append({
        "name": "server outage",
        "label": "hybrid-server-down",
        "digest": digest,
        "owedWhileDown": owed["pending"],
        "reasonWhileDown": owed["detail"],
        "verifyWhileDown": report,
        "deliveredAfter": delivered["delivered"],
    })


def scenario_server_down_second(meeting, device, evidence):
    log("scenario 2/4 server-down: waiting for the server's machine to drop the path")
    meeting.get("s2-server-down")
    (device.root / "while-down-second.txt").write_text("written on the second device\n", encoding="utf-8")
    meeting.put("s2-second-edited")
    meeting.get("s2-first-edited")
    await_file(device, "while-down-first.txt", "server-down")
    owed = await_owed(device, "server-down")
    report = healthy(device, "server-down")
    meeting.put("s2-second-ready")
    meeting.get("s2-server-up")
    delivered = await_backend_quiet(device, "server-down")
    digest = folder_digest(folder_entries(device.root))
    meeting.put("s2-second-digest", digest)
    evidence["scenarios"].append({
        "name": "server outage",
        "label": "hybrid-server-down",
        "digest": digest,
        "owedWhileDown": owed["pending"],
        "reasonWhileDown": owed["detail"],
        "verifyWhileDown": report,
        "deliveredAfter": delivered["delivered"],
    })


def scenario_rebuild_first(meeting, device, server, work, args, evidence):
    """This machine loses everything local and comes back from the server and the kit."""
    log("scenario 3/4 rebuild: recovering the folder from the server and the recovery kit")
    # Overwrite one file and delete another first. The criterion is not only that the
    # current files come back: the versions they replaced have to come back too, and a
    # rebuild that quietly recovered only the heads would pass without this.
    (device.root / "one.txt").write_text("overwritten before the kit\n", encoding="utf-8")
    (device.root / "three.txt").unlink()
    device.sync()
    await_backend_quiet(device, "rebuild: before the kit")
    expected = folder_digest(folder_entries(device.root))
    known_actors = device.members()
    kit = device.kit(work / "kit.properties")

    rebuilt = Device("rebuilt", work, args.syncr)
    out = rebuilt.rebuild(kit, server)
    actor = None
    for line in out.splitlines():
        if " as actor " in line:
            actor = line.split(" as actor ", 1)[1].split(":", 1)[0].strip()
    expect(actor, f"rebuild printed no actor:\n{out}")
    expect(
        actor not in known_actors,
        f"the rebuilt device publishes as {actor}, which the repository already knew",
    )
    rebuilt.start()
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

    # The versions the current files replaced, on a machine that has only the server.
    overwritten = versions(rebuilt, "one.txt", server.credentials)
    deleted = versions(rebuilt, "three.txt", server.credentials)
    expect(len(overwritten) >= 2, f"the rebuilt root has no history for an overwritten file: {overwritten}")
    expect(len(deleted) >= 2, f"the rebuilt root has no history for a deleted file: {deleted}")
    was = extract(rebuilt, "one.txt", overwritten[0][0], str(work / "extracted-overwritten"), server.credentials)
    gone = extract(rebuilt, "three.txt", deleted[0][0], str(work / "extracted-deleted"), server.credentials)
    expect("the first change" in was, f"the version an overwrite replaced came back as {was!r}")
    expect("the third change" in gone, f"the version a deletion removed came back as {gone!r}")
    log(f"rebuild: recovered {len(folder_entries(rebuilt.root))} files as a fresh actor, hybrid again,"
        f" with {len(overwritten)} versions of an overwritten file and {len(deleted)} of a deleted one")
    rebuilt.stop()
    evidence["scenarios"].append({
        "name": "recovery from the server alone",
        "label": "hybrid-rebuild",
        "digest": digest,
        "actorsBefore": sorted(known_actors),
        "actorAfter": actor,
        "hybrid": True,
        "versionsOfAnOverwrittenFile": [line for _, line in overwritten],
        "versionsOfADeletedFile": [line for _, line in deleted],
        "extracted": {"one.txt": was.strip(), "three.txt": gone.strip()},
        "notExercised": "the rebuilt installation was not re-approved by the surviving device; it is shown"
        " able to serve a peer (retained history present, root hosted for peers), not doing so",
    })


def scenario_full_server_first(meeting, device, evidence):
    """A server with no room: captured, retained, delivered to the peer, owed to the server."""
    log("scenario 4/4 full-server: asking the server's machine to fill its filesystem")
    meeting.put("s4-fill")
    left = meeting.get("s4-filled")
    (device.root / "no-room.txt").write_text("written while the server is full\n", encoding="utf-8")
    meeting.put("s4-first-edited")
    meeting.get("s4-second-has-it")
    owed = await_owed(device, "full-server")
    report = healthy(device, "full-server")
    meeting.put("s4-free")
    meeting.get("s4-freed")
    delivered = await_backend_quiet(device, "full-server")
    evidence["scenarios"].append({
        "name": "full server",
        "label": "hybrid-full-server",
        "megabytesLeftWhenFull": int(left),
        "owedWhenFull": owed["pending"],
        "reasonWhenFull": owed["detail"],
        "verifyWhenFull": report,
        "deliveredAfterFreeing": delivered["delivered"],
    })


def scenario_full_server_second(meeting, device, evidence):
    log("scenario 4/4 full-server: the peer is the destination that still works")
    meeting.get("s4-first-edited")
    await_file(device, "no-room.txt", "full-server")
    meeting.put("s4-second-has-it")
    evidence["scenarios"].append({
        "name": "full server",
        "label": "hybrid-full-server",
        "received": "no-room.txt arrived over the direct route while the server had no room",
    })


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("role", choices=["server", "first", "second"])
    parser.add_argument("--syncr", help="the syncr CLI launcher this device runs")
    parser.add_argument("--work", default="hybrid-run", help="where this machine keeps its folder and configuration")
    parser.add_argument(
        "--rendezvous",
        action="append",
        default=[],
        help="host[:port] of the server's rendezvous; repeat to let a job find whichever machine took the server role",
    )
    parser.add_argument("--rendezvous-port", type=int, default=45998)
    parser.add_argument("--peer-port", type=int, default=45997, help="where the first device accepts peer sessions")
    parser.add_argument("--address", help="the address the other device dials this one at (first device)")
    parser.add_argument("--bind", default="0.0.0.0", help="the address the server offers its sshd on")
    parser.add_argument("--forward-port", type=int, default=2223, help="the port the devices dial the server on")
    parser.add_argument("--ssh-port", type=int, default=2222, help="where the sshd container listens on loopback")
    parser.add_argument("--compose", default="docker/compose.yaml")
    parser.add_argument(
        "--allow-one-machine",
        action="store_true",
        help="rehearse the choreography with every role on this host; it proves nothing HYBRID-13 asks for",
    )
    parser.add_argument("--evidence", type=Path, help="write this machine's evidence as JSON here")
    args = parser.parse_args()

    if os.name == "nt":
        print("A hybrid root retains history, which needs a POSIX host.", file=sys.stderr)
        return 2
    args.rendezvous_hosts = [item.split(":")[0] for item in args.rendezvous] or ["127.0.0.1"]
    for item in args.rendezvous:
        if ":" in item:
            args.rendezvous_port = int(item.rsplit(":", 1)[1])
    if args.role in ("first", "second") and not args.syncr:
        parser.error("--syncr is required for a device")
    if args.role == "first" and not args.address:
        parser.error("--address is required: it is where the other device dials this one")

    log(f"role {args.role} on {platform_note()['node']}")
    try:
        evidence = {"server": server_role, "first": first_role, "second": second_role}[args.role](args)
    except (SmokeFailure, subprocess.SubprocessError) as failure:
        print(f"\nHYBRID TWO-COMPUTER RUN FAILED ({args.role})\n{failure}", file=sys.stderr)
        return 1
    if args.evidence:
        args.evidence.parent.mkdir(parents=True, exist_ok=True)
        args.evidence.write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf-8")
        log(f"evidence written to {args.evidence}")
    log(f"{args.role}: done")
    return 0


if __name__ == "__main__":
    sys.exit(main())
