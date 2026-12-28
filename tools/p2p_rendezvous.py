#!/usr/bin/env python3
"""A one-directional key/value meeting point for the two-computer smoke run.

The two devices in that run are separate CI jobs on separate machines, and they
have to hand each other values mid-scenario: a repository descriptor, an actor
to approve, "I have finished my edits, your turn". Job outputs cannot do that,
because they only exist once a job ends.

One device serves; the other only ever dials out. That direction is not an
accident. macOS refuses inbound connections to an unsigned process by default,
and syncr itself only needs the first device to accept connections, so the
serving side is the one that is already listening.

    python3 tools/p2p_rendezvous.py serve --port 45998
    python3 tools/p2p_rendezvous.py put  --host H --port 45998 --key actor --value ab12
    python3 tools/p2p_rendezvous.py get  --host H --port 45998 --key actor --timeout 300

`get` blocks until the key exists or the timeout expires, so it doubles as the
barrier between scenario steps. Values are small text. This carries no secret:
passphrases stay on their own device, and everything here is material the two
operators would read to each other anyway.
"""
import argparse
import json
import socket
import socketserver
import sys
import threading
import time

ENCODING = "utf-8"
MAX_VALUE = 64 * 1024
# A reader must not be able to pin a server thread for the whole job.
MAX_WAIT = 900


class Store:
    """Keys are write-once, so a late reader cannot miss a value or see a stale one."""

    def __init__(self):
        self._values = {}
        self._changed = threading.Condition()

    def put(self, key, value):
        with self._changed:
            if key in self._values and self._values[key] != value:
                raise KeyError(f"{key} already holds a different value")
            self._values[key] = value
            self._changed.notify_all()

    def get(self, key, timeout):
        deadline = time.monotonic() + timeout
        with self._changed:
            while key not in self._values:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return None
                self._changed.wait(remaining)
            return self._values[key]

    def keys(self):
        with self._changed:
            return sorted(self._values)


def wait_seconds(requested):
    """Clamp a requested wait so one caller cannot hold a server thread forever."""
    return max(0.0, min(float(requested), MAX_WAIT))


def handle(request, store):
    """One JSON object per line, one answer per line."""
    action = request.get("action")
    if action == "put":
        value = request.get("value", "")
        if len(value) > MAX_VALUE:
            return {"ok": False, "error": "value too large"}
        try:
            store.put(request["key"], value)
        except KeyError as clash:
            return {"ok": False, "error": str(clash)}
        return {"ok": True}
    if action == "get":
        timeout = wait_seconds(request.get("timeout", 60))
        value = store.get(request["key"], timeout)
        if value is None:
            return {"ok": False, "error": "timed out waiting for " + request["key"]}
        return {"ok": True, "value": value}
    if action == "keys":
        return {"ok": True, "value": json.dumps(store.keys())}
    return {"ok": False, "error": f"unknown action {action!r}"}


class Handler(socketserver.StreamRequestHandler):
    def handle(self):
        line = self.rfile.readline()
        if not line:
            return
        try:
            request = json.loads(line.decode(ENCODING))
        except ValueError:
            answer = {"ok": False, "error": "malformed request"}
        else:
            answer = handle(request, self.server.store)
        self.wfile.write((json.dumps(answer) + "\n").encode(ENCODING))


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, address, store):
        super().__init__(address, Handler)
        self.store = store


def ask(host, port, request, connect_timeout=10):
    """One request per connection; the server is single-shot per socket."""
    with socket.create_connection((host, port), timeout=connect_timeout) as connection:
        connection.settimeout(min(float(request.get("timeout", 60)) + 30, 960))
        connection.sendall((json.dumps(request) + "\n").encode(ENCODING))
        received = b""
        while not received.endswith(b"\n"):
            chunk = connection.recv(4096)
            if not chunk:
                break
            received += chunk
    return json.loads(received.decode(ENCODING))


def serve(args):
    server = Server(("0.0.0.0", args.port), Store())
    print(f"rendezvous listening on 0.0.0.0:{args.port}", flush=True)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        time.sleep(args.lifetime)
    except KeyboardInterrupt:
        pass
    server.shutdown()
    print("rendezvous closed", flush=True)
    return 0


def put(args):
    value = args.value
    if args.file:
        with open(args.file, encoding=ENCODING) as handle_:
            value = handle_.read()
    answer = ask(args.host, args.port, {"action": "put", "key": args.key, "value": value})
    if not answer.get("ok"):
        print(answer.get("error", "put failed"), file=sys.stderr)
        return 1
    print(f"put {args.key} ({len(value)} bytes)")
    return 0


def get(args):
    deadline = time.monotonic() + args.timeout
    while True:
        try:
            answer = ask(args.host, args.port, {"action": "get", "key": args.key, "timeout": args.timeout})
            break
        except OSError as problem:
            # The serving job may not have reached its rendezvous step yet.
            if time.monotonic() >= deadline:
                print(f"cannot reach the rendezvous: {problem}", file=sys.stderr)
                return 1
            time.sleep(3)
    if not answer.get("ok"):
        print(answer.get("error", "get failed"), file=sys.stderr)
        return 1
    if args.out:
        with open(args.out, "w", encoding=ENCODING) as handle_:
            handle_.write(answer["value"])
    else:
        sys.stdout.write(answer["value"])
        if not answer["value"].endswith("\n"):
            sys.stdout.write("\n")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)

    serving = commands.add_parser("serve")
    serving.add_argument("--port", type=int, required=True)
    serving.add_argument("--lifetime", type=float, default=1800, help="seconds to stay up")
    serving.set_defaults(handler=serve)

    writing = commands.add_parser("put")
    writing.add_argument("--host", required=True)
    writing.add_argument("--port", type=int, required=True)
    writing.add_argument("--key", required=True)
    writing.add_argument("--value", default="")
    writing.add_argument("--file")
    writing.set_defaults(handler=put)

    reading = commands.add_parser("get")
    reading.add_argument("--host", required=True)
    reading.add_argument("--port", type=int, required=True)
    reading.add_argument("--key", required=True)
    reading.add_argument("--timeout", type=float, default=300)
    reading.add_argument("--out")
    reading.set_defaults(handler=get)

    args = parser.parse_args()
    return args.handler(args)


if __name__ == "__main__":
    sys.exit(main())
