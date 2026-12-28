import threading
import unittest

import p2p_rendezvous


class StoreTest(unittest.TestCase):
    def setUp(self):
        self.store = p2p_rendezvous.Store()

    def test_a_value_can_be_read_back(self):
        self.store.put("actor", "ab12")
        self.assertEqual("ab12", self.store.get("actor", timeout=1))

    def test_a_missing_key_times_out_rather_than_raising(self):
        self.assertIsNone(self.store.get("never", timeout=0.05))

    def test_writing_the_same_value_again_is_allowed(self):
        self.store.put("actor", "ab12")
        self.store.put("actor", "ab12")
        self.assertEqual("ab12", self.store.get("actor", timeout=1))

    def test_overwriting_with_a_different_value_is_refused(self):
        self.store.put("actor", "ab12")
        with self.assertRaises(KeyError):
            self.store.put("actor", "cd34")

    def test_a_reader_waiting_first_is_released_by_the_writer(self):
        seen = []

        def read():
            seen.append(self.store.get("barrier", timeout=5))

        reader = threading.Thread(target=read)
        reader.start()
        self.store.put("barrier", "go")
        reader.join(timeout=5)
        self.assertEqual(["go"], seen)


class ProtocolTest(unittest.TestCase):
    """The server is one request per connection, so drive handle() directly."""

    def setUp(self):
        self.store = p2p_rendezvous.Store()

    def test_put_then_get_round_trips(self):
        self.assertEqual({"ok": True}, p2p_rendezvous.handle({"action": "put", "key": "k", "value": "v"}, self.store))
        self.assertEqual(
            {"ok": True, "value": "v"},
            p2p_rendezvous.handle({"action": "get", "key": "k", "timeout": 1}, self.store),
        )

    def test_get_reports_the_key_it_gave_up_on(self):
        answer = p2p_rendezvous.handle({"action": "get", "key": "descriptor", "timeout": 0.05}, self.store)
        self.assertFalse(answer["ok"])
        self.assertIn("descriptor", answer["error"])

    def test_an_oversized_value_is_refused(self):
        big = "x" * (p2p_rendezvous.MAX_VALUE + 1)
        answer = p2p_rendezvous.handle({"action": "put", "key": "k", "value": big}, self.store)
        self.assertFalse(answer["ok"])
        self.assertIsNone(self.store.get("k", timeout=0.05))

    def test_an_unknown_action_is_refused_by_name(self):
        answer = p2p_rendezvous.handle({"action": "delete", "key": "k"}, self.store)
        self.assertFalse(answer["ok"])
        self.assertIn("delete", answer["error"])

    def test_a_get_timeout_cannot_be_used_to_pin_a_thread_indefinitely(self):
        self.assertEqual(p2p_rendezvous.MAX_WAIT, p2p_rendezvous.wait_seconds(10_000))
        self.assertEqual(0.0, p2p_rendezvous.wait_seconds(-5))
        self.assertEqual(12.5, p2p_rendezvous.wait_seconds(12.5))


class ClientServerTest(unittest.TestCase):
    def setUp(self):
        self.server = p2p_rendezvous.Server(("127.0.0.1", 0), p2p_rendezvous.Store())
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.host, self.port = self.server.server_address[0], self.server.server_address[1]

    def test_a_dialled_client_can_write_and_read(self):
        self.assertEqual(
            {"ok": True},
            p2p_rendezvous.ask(self.host, self.port, {"action": "put", "key": "k", "value": "hello"}),
        )
        answer = p2p_rendezvous.ask(self.host, self.port, {"action": "get", "key": "k", "timeout": 1})
        self.assertEqual("hello", answer["value"])

    def test_a_malformed_line_is_answered_rather_than_dropped(self):
        import socket

        with socket.create_connection((self.host, self.port), timeout=5) as connection:
            connection.sendall(b"not json\n")
            answer = connection.recv(4096)
        self.assertIn(b"malformed", answer)


if __name__ == "__main__":
    unittest.main()
