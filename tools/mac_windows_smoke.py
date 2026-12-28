"""Run two packaged Syncr clients on distinct tailnet devices with an isolated SFTP store.

Run the Linux store, then the Mac, then the Windows role on a trusted private
Tailscale network. Only the two named devices receive disposable credentials.
"""
import argparse
import contextlib
import http.client
import ipaddress
import json
import os
from pathlib import Path
import platform
import re
import secrets
import signal
import socket
import subprocess
import tempfile
import time
from urllib.parse import urlsplit

from distribution_smoke import extract
from hybrid_smoke import ServerPath


def tailnet(address):
    ip = ipaddress.IPv4Address(address)
    if ip not in ipaddress.ip_network("100.64.0.0/10"):
        raise ValueError("use a Tailscale IPv4 address")
    return str(ip)


def wait_for(what, probe, seconds=100):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if result := probe():
            return result
        time.sleep(0.5)
    raise RuntimeError(f"Timed out waiting for {what}")


class Forwarder(ServerPath):
    def __init__(self, bind, clients, port):
        super().__init__("127.0.0.1", port, bind=bind)
        self.clients = clients

    def _pump(self, connection):
        if connection.getpeername()[0] not in self.clients:
            connection.close()
            return
        super()._pump(connection)


def run(*args, **kwargs):
    return subprocess.run(args, text=True, capture_output=True, timeout=90, **kwargs)


@contextlib.contextmanager
def sftp(bind, clients):
    password = secrets.token_hex(24)
    image = "lscr.io/linuxserver/openssh-server:latest"
    container = run("docker", "run", "-d", "--rm", "-p", "127.0.0.1::2222",
                    "-e", "USER_NAME=syncr", "-e", "PASSWORD_ACCESS=true", "-e", "USER_PASSWORD",
                    "-e", "SUDO_ACCESS=false", "--tmpfs", "/small:size=192m,mode=1777", image,
                    env=dict(os.environ, USER_PASSWORD=password), check=True).stdout.strip()
    try:
        port = run("docker", "port", container, "2222/tcp", check=True).stdout.strip().split(":")[-1]
        wait_for("the disposable SFTP account", lambda: run(
            "docker", "exec", "-u", "syncr", container, "mkdir", "-p", "/small/test").returncode == 0)
        hosts = wait_for("the loopback server key", lambda: run(
            "ssh-keyscan", "-T", "3", "-p", port, "127.0.0.1").stdout.strip())
        forward = Forwarder(bind, clients, int(port))
        forward.start()
        try:
            yield dict(port=int(port), hosts=hosts, password=password, phrase=secrets.token_hex(24)), forward
        finally:
            forward.stop()
    finally:
        run("docker", "stop", "-t", "2", container, check=True)


class Device:
    def __init__(self, work, binary, helper=None):
        self.helper = helper
        self.service = None
        self.binary = binary
        self.work = work
        self.config = work / "profile"
        self.root = work / "test folder"
        self.root.mkdir()
        self.env = dict(os.environ, SYNCR_CONFIG=str(self.config), XDG_CONFIG_HOME=str(work), HOME=str(work))
        for key in ("SYNCR_OPTS", "JAVA_OPTS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
            self.env.pop(key, None)

    def cli(self, *args):
        process = run(self.binary, *args, cwd=self.work, env=self.env)
        if process.returncode:
            raise RuntimeError(f"syncr {args[0]} failed ({process.returncode}): {process.stderr[:500]}")
        return process.stdout

    def configure(self, host, settings, repository=None):
        port = int(settings["port"])
        if not (1024 <= port <= 65535):
            raise ValueError("invalid test port")
        for key in ("phrase", "password"):
            if not re.fullmatch("[0-9a-f]{48}", settings[key]):
                raise ValueError("invalid fixture")
        known = self.work / "known_hosts"
        known.write_text(settings["hosts"] + "\n", encoding="ascii")
        phrase = self.work / "phrase"
        phrase.write_text(settings["phrase"] + "\n", encoding="ascii")
        credentials = self.work / "credentials"
        credentials.write_text("password=" + settings["password"] + "\n", encoding="ascii")
        args = ["--backend", "sftp", "--location", f"sftp://syncr@{host}:{port}/small/test",
                "--known-hosts", known, "--passphrase-file", phrase, "--credentials-file", credentials]
        if repository is None:
            output = self.cli("init", self.root, *args)
            return re.search(r"initialized repository ([a-z2-7]+)", output).group(1)
        if not re.fullmatch("[a-z2-7]{26}", repository):
            raise ValueError("invalid repository")
        self.cli("connect", self.root, "--repository", repository, *args)

    def browser(self, action, **data):
        request = dict(action=action, root=str(self.root), config=str(self.config), link=self.cli("ui").splitlines()[0], **data)
        result = run("node", Path(__file__).with_name("desktop_browser.cjs"),
                     input=json.dumps(request), encoding="utf-8")
        if result.returncode:
            raise RuntimeError(result.stderr[:250])
        print("PASS dashboard " + action, flush=True)
        return json.loads(result.stdout).get("value")

    def conflicts(self, count):
        def found():
            roots = json.loads(self.cli("status", "--all", "--json"))["roots"]
            return len(roots) == 1 and roots[0]["conflicts"] == count
        wait_for(f"{count} conflicts", found)
        print(f"Verified {count} conflicts", flush=True)

    def start(self, roots=1, interrupted=False):
        if self.helper:
            env = self.env.copy()
            del env["SYNCR_CONFIG"]  # The scheduled command must load the saved profile itself.
            self.service = subprocess.Popen([*self.helper, "run"], env=env, cwd=self.work)
        else:
            self.cli("daemon", "start")

        def ready():
            if self.service and self.service.poll() is not None:
                raise RuntimeError(f"Login command exited early ({self.service.returncode})")
            result = run(self.binary, "status", "--all", "--json", cwd=self.work, env=self.env)
            if result.returncode:
                return False
            status = json.loads(result.stdout)
            if interrupted:
                return any("RETRYABLE_TRANSPORT" in row["reason"] and "Retrying" in row["reason"]
                           for row in status["unopened"])
            if status["unopened"]:
                raise RuntimeError("Test folder did not open")
            return len(status["roots"]) == roots and not status.get("opening")
        wait_for("the registered folder", ready, 45)

        self.check_dashboard()

    def check_dashboard(self):
        path = self.config / "ui.url"
        wait_for("the local UI", path.is_file, 15)
        base = path.read_text(encoding="utf-8").strip()
        url = urlsplit(self.cli("ui").splitlines()[0])
        if (url.scheme != "http" or url.hostname != "127.0.0.1" or not url.port
                or base != f"http://127.0.0.1:{url.port}/" or not re.fullmatch(r"code=[A-Za-z0-9_-]{43}", url.query)):
            raise RuntimeError("Expected a disposable loopback link")
        with contextlib.closing(http.client.HTTPConnection("127.0.0.1", url.port, timeout=10)) as client:
            client.request("GET", "/?" + url.query)
            response = client.getresponse()
            session = re.search(rb'name="syncr-session" content="([A-Za-z0-9_-]{43})"', response.read())
            if response.status != 200 or not session or response.getheader("Set-Cookie"):
                raise RuntimeError("Local dashboard sign-in failed")
            client.request("GET", "/?" + url.query)
            replay = client.getresponse()
            replay.read()
            if replay.status != 403:
                raise RuntimeError("Accepted a reused launch link")
            client.request("GET", "/api/status", headers={"X-Syncr-Session": session.group(1).decode("ascii")})
            page = client.getresponse()
            if page.status != 200 or "roots" not in json.loads(page.read()):
                raise RuntimeError("Local dashboard did not load")
        print("PASS authenticated local dashboard", flush=True)

    def stop(self):
        if (self.config / "daemon.pid").exists():
            self.cli("daemon", "stop")
            wait_for("daemon shutdown", lambda: not (self.config / "daemon.pid").exists(), 45)

        if self.service:
            if self.service.wait(timeout=45):
                raise RuntimeError("Login command failed on exit")
            self.service = None

    def receive(self, name, data, seconds=100):
        file = self.root / name
        wait_for(name, lambda: file.is_file() and file.read_bytes() == data, seconds)
        print(f"Verified {name} ({len(data)} bytes)", flush=True)

    def publish(self, name, data):
        file = self.root / name
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(data)
        self.cli("sync", "--folder", self.root)


FIRST = "shared folder/café.bin"
REPLY = "from Windows.bin"
PAYLOAD = bytes(range(256)) * 4097


def accept(listener, allowed, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        listener.settimeout(max(0.1, deadline - time.monotonic()))
        connection, source = listener.accept()
        if source[0] == allowed:
            connection.settimeout(seconds)
            return connection
        connection.close()
    raise TimeoutError("Missing desktop client")


def expect_line(stream, expected):
    if stream.readline(64) != expected + b"\n":
        raise RuntimeError("Missing confirmation for " + expected.decode("ascii"))


def interrupt_store(forward, first, stream, second):
    """Use a separate control socket to coordinate a real SFTP outage."""
    with second.makefile("rb") as other:
        for message, reply in [(b"base", b"offline"), (b"edited", b"online"), (b"conflict", b"resolve")]:
            for client in (stream, other):
                expect_line(client, message)
            if reply == b"offline":
                forward.stop()
            elif reply == b"online":
                forward.start()
            for client in (first, second):
                client.sendall(reply + b"\n")
            print("Both devices reached " + message.decode("ascii"), flush=True)
        expect_line(other, b"done")
        expect_line(stream, b"done")
        first.sendall(b"verified\n")
        second.sendall(b"verified\n")
        print("PASS both clients recovered from an SFTP outage", flush=True)


def dashboard(device, endpoint, primary):
    with connect(endpoint) as channel, channel.makefile("rb") as stream:
        channel.settimeout(780 if primary else 180)
        settings = json.loads(stream.readline(65536))
        if primary == ("invite" in settings):
            raise ValueError("Expected the matching dashboard role on both devices")

        def barrier(message, reply):
            channel.sendall(message + b"\n")
            expect_line(stream, reply)

        try:
            device.start(roots=0)
            invite = device.browser("setup", host=channel.getpeername()[0], settings=settings)
            common = device.root / "budget.txt"
            if primary:
                common.write_bytes(b"common")
                binary = device.root / FIRST
                binary.parent.mkdir()
                binary.write_bytes(PAYLOAD)
                device.browser("sync")
                channel.sendall(invite.encode("ascii") + b"\n")
                print("Mac published. Start the Windows client now.", flush=True)
                device.receive(REPLY, PAYLOAD[::-1], seconds=720)
            else:
                device.receive(FIRST, PAYLOAD)
                device.receive("budget.txt", b"common")
                (device.root / REPLY).write_bytes(PAYLOAD[::-1])
                device.browser("sync")

            barrier(b"base", b"offline")
            own, remote = ("Mac", "Windows") if primary else ("Windows", "Mac")
            common.write_bytes(own.encode("ascii"))
            (device.root / (own + ".txt")).write_bytes(b"offline draft")
            device.browser("offline")
            if not primary:
                device.stop()
                common.write_bytes(b"Windows restarted")
                device.start(interrupted=True)
                device.browser("waiting")
            barrier(b"edited", b"online")
            if primary:
                device.browser("sync")
            device.receive(remote + ".txt", b"offline draft", seconds=180)
            device.conflicts(1)
            barrier(b"conflict", b"resolve")
            if primary:
                chosen = device.browser("resolve")
                if chosen not in ("Mac", "Windows restarted"):
                    raise RuntimeError("The chosen version was not an offline edit")
                (device.root / "choice.txt").write_bytes(chosen.encode("ascii"))
                device.browser("sync")
            else:
                choice = device.root / "choice.txt"
                wait_for("the selected version", choice.is_file)
                chosen = choice.read_text(encoding="ascii")
            device.receive("budget.txt", chosen.encode("ascii"))
            device.conflicts(0)
            # Keep both daemons alive until the remote disk also matches the decision.
            barrier(b"done", b"verified")
            print("PASS dashboard setup, outage, divergent edits and resolution", flush=True)
        finally:
            device.stop()


def serve(mac_ip, windows_ip, meeting_port):
    local = tailnet(run("tailscale", "ip", "-4", check=True).stdout.strip())
    clients = {tailnet(mac_ip), tailnet(windows_ip)}
    if len(clients) != 2 or local in clients:
        raise ValueError("use distinct devices")
    with socket.socket() as meeting, sftp(local, clients) as (settings, forward):
        port = forward.port
        settings["hosts"] = settings["hosts"].replace(
            f"[127.0.0.1]:{settings['port']}", f"[{local}]:{port}")
        settings.update(port=port)
        meeting.bind((local, meeting_port))
        meeting.listen(2)
        print(f"Ready {local}:{meeting_port}", flush=True)
        with accept(meeting, mac_ip, 600) as first:
            first.sendall(json.dumps(settings).encode("ascii") + b"\n")
            stream = first.makefile("rb")
            repository = stream.readline(32768).decode("ascii").strip()
            if repository.startswith("syncr1:"):
                settings.update(invite=repository)
            elif re.fullmatch("[a-z2-7]{26}", repository):
                settings.update(repository=repository)
            else:
                raise ValueError("Mac did not initialize a repository")
            with accept(meeting, windows_ip, 600) as second:
                second.sendall(json.dumps(settings).encode("ascii") + b"\n")
                if "invite" in settings:
                    return interrupt_store(forward, first, stream, second)
            first.sendall(b"connected\n")
            if stream.readline(64) != b"done\n":
                raise RuntimeError("Mac did not confirm the exchange")
            print("PASS both clients connected and Mac confirmed", flush=True)


def connect(endpoint):
    host, port = endpoint.split(":")
    if not 1024 <= int(port) <= 65535:
        raise ValueError("invalid rendezvous port")
    return socket.create_connection((tailnet(host), int(port)), timeout=30)


def mac(device, endpoint):
    with connect(endpoint) as channel:
        channel.settimeout(660)
        stream = channel.makefile("rb")
        settings = json.loads(stream.readline(8192))
        repository = device.configure(channel.getpeername()[0], settings)
        try:
            device.start()
            device.publish(FIRST, PAYLOAD)
            print("Mac published. Start the Windows client now.", flush=True)
            channel.sendall(repository.encode("ascii") + b"\n")
            if stream.readline(64) != b"connected\n":
                raise RuntimeError("Windows did not connect")
            print("Windows reached the private test fixture", flush=True)
            device.receive(REPLY, PAYLOAD[::-1])
            device.publish(FIRST, b"Mac revision")
            device.receive("restart.txt", b"Windows restarted")
            device.publish("done.txt", b"Mac confirmed")
            device.receive("received.txt", b"Windows confirmed")
            channel.sendall(b"done\n")
            print("PASS Mac received both Windows changes", flush=True)
        finally:
            device.stop()


def windows(work, package, endpoint, use_dashboard):
    release = extract(package.resolve(), work / "archive")
    home = work / "installed"
    run("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File",
        release / "install.ps1", "-HomeDirectory", home, check=True)
    ps = ["powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File"]
    device = Device(work, home / "bin" / "syncr.cmd", [*ps, home / "service.ps1"])
    print(device.cli("--version").strip(), flush=True)
    if endpoint:
        run(*device.helper, "render", "-ConfigDirectory", device.config, check=True)
    else:
        for flags in (["-WithTray"], []):
            run(*device.helper, "render", "-ConfigDirectory", device.config, *flags, check=True)
            subprocess.run([*ps, Path(__file__).with_name("validate_login_task.ps1"),
                            home / "service" / "syncr-task.xml"], timeout=30, check=True)
        phrase = work / "phrase"
        phrase.write_text(secrets.token_hex(24) + "\n", encoding="ascii")
        (work / "store").mkdir()
        device.cli("init", device.root, "--backend", "filesystem", "--location", work / "store",
                   "--passphrase-file", phrase)
        for _ in range(2):
            try:
                device.start()
                device.publish("service.txt", os.urandom(64))
            finally:
                device.stop()
        print("PASS Windows login command opened and synced the test folder twice")
        return
    if use_dashboard:
        return dashboard(device, endpoint, False)
    with connect(endpoint) as channel:
        host = channel.getpeername()[0]
        settings = json.loads(channel.makefile("rb").readline(8192))
    device.configure(host, settings, settings["repository"])
    try:
        device.start()
        device.receive(FIRST, PAYLOAD)
        device.publish(REPLY, PAYLOAD[::-1])
        device.receive(FIRST, b"Mac revision")
        device.stop()
        device.start()
        device.publish("restart.txt", b"Windows restarted")
        device.receive("done.txt", b"Mac confirmed")
        device.publish("received.txt", b"Windows confirmed")
        print("PASS Windows verified Mac content across daemon restart", flush=True)
    finally:
        device.stop()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    roles = parser.add_subparsers(dest="role", required=True)
    store = roles.add_parser("store")
    store.add_argument("mac_ip")
    store.add_argument("windows_ip")
    store.add_argument("port", type=int)
    for name in ("mac", "windows"):
        role = roles.add_parser(name)
        role.add_argument("--dashboard", action="store_true", help="exercise setup and recovery in real browsers")
        role.add_argument("package", type=Path, help="Mac bundled syncr executable or Windows distribution ZIP")
        role.add_argument("endpoint", nargs="?" if name == "windows" else None, help="store tailnet IPv4:port")
    args = parser.parse_args()
    if platform.system() != {"mac": "Darwin", "windows": "Windows", "store": "Linux"}[args.role]:
        parser.error("run each role on the matching OS")
    print(platform.system(), platform.release(), platform.machine(), flush=True)
    if getattr(args, "dashboard", False) and not args.endpoint:
        parser.error("--dashboard requires the store endpoint")
    os.umask(0o077)
    if args.role == "store":
        if not 1024 <= args.port <= 65535:
            parser.error("invalid store port")
        signal.signal(signal.SIGTERM, signal.default_int_handler)
        serve(args.mac_ip, args.windows_ip, args.port)
        return
    with tempfile.TemporaryDirectory(prefix="syncr-live-", dir=None if os.name == "nt" else "/tmp") as tmp:
        work = Path(tmp).resolve()
        if args.role == "mac":
            device = Device(work, args.package.resolve())
            if args.dashboard:
                dashboard(device, args.endpoint, True)
            else:
                mac(device, args.endpoint)
        else:
            windows(work, args.package, args.endpoint, args.dashboard)


if __name__ == "__main__":
    main()
