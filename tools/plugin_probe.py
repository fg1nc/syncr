"""Experiment. Run python3 tools/plugin_probe.py to exercise a fixed local peer.

No production plugin is loaded. A child process alone provides no OS sandbox.
"""

from concurrent.futures import ThreadPoolExecutor, TimeoutError as FutureTimeout
import json
import os
from pathlib import Path
import subprocess
import sys
import time


FRAME_LIMIT = 4096  # bytes, including LF
HELLO = {"type": "hello", "version": 1, "capabilities": ["probe.echo"]}
READY = {**HELLO, "type": "ready"}
REQUEST = {"type": "echo", "id": 1, "text": "café"}
RESULT = {**REQUEST, "type": "result"}
FIXTURES = ("normal", "version", "grant", "wrong-id", "extra", "crash", "stall")


class ProtocolError(Exception):
    """Report only the failure category, never the received bytes."""


def encode(message):
    frame = json.dumps(message, ensure_ascii=False, separators=(",", ":")).encode("utf-8") + b"\n"
    if len(frame) > FRAME_LIMIT:
        raise ProtocolError("oversized frame")
    return frame


def unique_object(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ProtocolError("duplicate key")
    return obj


def expect(stream, expected):
    frame = stream.readline(FRAME_LIMIT + 1)
    if len(frame) > FRAME_LIMIT or not frame.endswith(b"\n") or b"\r" in frame:
        raise ProtocolError("invalid frame boundary")
    try:
        message = json.loads(frame.decode("utf-8"), object_pairs_hook=unique_object)
    except (ValueError, RecursionError):
        raise ProtocolError("invalid UTF-8 JSON") from None
    # In Python, True and 1.0 both compare equal to 1. Require exact field types.
    if message != expected or any(type(message[k]) is not type(v) for k, v in expected.items()):
        raise ProtocolError("unexpected message")


def send(stream, message):
    stream.write(encode(message))
    stream.flush()


def child(fixture):
    source, sink = sys.stdin.buffer, sys.stdout.buffer
    expect(source, HELLO)
    if fixture == "stall":
        time.sleep(30)
    if fixture == "version":
        send(sink, {**READY, "version": 2})
        return 0
    if fixture == "grant":
        send(sink, {**READY, "capabilities": ["probe.echo", "probe.other"]})
        return 0
    send(sink, READY)
    expect(source, REQUEST)
    if source.read(1):
        raise ProtocolError("trailing request data")
    send(sink, {**RESULT, "id": 2} if fixture == "wrong-id" else RESULT)
    if fixture == "extra":
        send(sink, RESULT)
    return 1 if fixture == "crash" else 0


def exchange(process):
    send(process.stdin, HELLO)
    expect(process.stdout, READY)
    send(process.stdin, REQUEST)
    process.stdin.close()
    expect(process.stdout, RESULT)
    if process.stdout.read(1):
        raise ProtocolError("trailing response data")
    if process.wait():
        raise ProtocolError("child exited unsuccessfully")


def probe(fixture="normal", timeout=5):
    if fixture not in FIXTURES:
        raise ValueError("unknown fixture")
    command = [sys.executable, "-I", str(Path(__file__).resolve()), "--child", fixture]
    env = {k: os.environ[k] for k in ("SystemRoot", "WINDIR") if k in os.environ}
    with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, env=env) as process:
        # Windows pipe reads cannot be polled with select. Killing this fixed child
        # on deadline releases a blocked read before joining the worker thread.
        with ThreadPoolExecutor(max_workers=1) as pool:
            try:
                pool.submit(exchange, process).result(timeout=timeout)
            except FutureTimeout:
                raise ProtocolError("deadline exceeded") from None
            except OSError:
                raise ProtocolError("pipe failure") from None
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait()


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--child" and sys.argv[2] in FIXTURES:
        sys.exit(child(sys.argv[2]))
    if len(sys.argv) != 1:
        sys.exit("usage: python3 tools/plugin_probe.py")
    probe()
    print("PASS protocol v1, probe.echo, exact reply and clean child exit")
