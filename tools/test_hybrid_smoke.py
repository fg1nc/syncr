import os
import socket
import threading
import unittest

import hybrid_smoke

# The scenarios need two daemons and an SSH server; what is testable without either is the
# path the devices take to that server, which is what the outage scenario manipulates.
WINDOWS = os.name == "nt"


def echo_server():
    """A server that answers with what it was sent, to prove bytes crossed the forwarder."""
    listener = socket.socket()
    listener.bind(("127.0.0.1", 0))
    listener.listen(4)

    def serve():
        while True:
            try:
                client, _ = listener.accept()
            except OSError:
                return
            with client:
                try:
                    data = client.recv(1024)
                    if data:
                        client.sendall(data)
                except OSError:
                    return

    threading.Thread(target=serve, daemon=True).start()
    return listener


class ServerPathTest(unittest.TestCase):
    def setUp(self):
        if WINDOWS:
            self.skipTest("the scenarios need a POSIX host")
        self.listener = echo_server()
        self.addCleanup(self.listener.close)
        self.path = hybrid_smoke.ServerPath("127.0.0.1", self.listener.getsockname()[1])
        self.addCleanup(self.path.stop)

    def roundtrip(self, payload=b"hello"):
        with socket.create_connection(("127.0.0.1", self.path.port), timeout=5) as client:
            client.sendall(payload)
            return client.recv(1024)

    def test_carries_bytes_to_the_server(self):
        self.path.start()
        self.assertTrue(self.path.answers())
        self.assertEqual(b"hello", self.roundtrip())

    def test_a_dropped_path_refuses_connections(self):
        self.path.start()
        self.path.answers()
        self.path.stop()
        self.assertFalse(self.path.answers(), "the outage scenario would prove nothing")

    def test_the_same_port_comes_back(self):
        # The devices hold one location for the whole run, so the restored path has to be the
        # same endpoint; a new port would be a reconfiguration, not a server coming back.
        self.path.start()
        port = self.path.port
        self.path.stop()
        self.path.start()
        self.assertEqual(port, self.path.port)
        self.assertEqual(b"again", self.roundtrip(b"again"))


class UntilTest(unittest.TestCase):
    def test_returns_what_the_predicate_found(self):
        self.assertEqual("found", hybrid_smoke.until("a value", lambda: "found", 5))

    def test_a_condition_that_never_holds_says_what_the_world_looked_like(self):
        with self.assertRaises(hybrid_smoke.SmokeFailure) as refused:
            hybrid_smoke.until("nothing", lambda: None, 1, lambda: "the status line")
        self.assertIn("nothing", str(refused.exception))

    def test_describe_runs_at_the_failure_not_at_the_start(self):
        # A snapshot taken before anything happened is the one that explains nothing.
        calls = []
        with self.assertRaises(hybrid_smoke.SmokeFailure):
            hybrid_smoke.until("nothing", lambda: None, 1, lambda: calls.append(1) or "late")
        self.assertEqual([1], calls)


class ExpectTest(unittest.TestCase):
    def test_a_held_condition_says_nothing(self):
        hybrid_smoke.expect(True, "unused")

    def test_a_broken_condition_is_the_message_to_read(self):
        with self.assertRaises(hybrid_smoke.SmokeFailure) as refused:
            hybrid_smoke.expect(False, "the peer never received the file")
        self.assertEqual("the peer never received the file", str(refused.exception))


if __name__ == "__main__":
    unittest.main()
