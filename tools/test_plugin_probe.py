from io import BytesIO
import unittest
from unittest.mock import patch

import plugin_probe as probe


class FrameTest(unittest.TestCase):
    def test_limit_counts_utf8_bytes_and_final_lf(self):
        message = {"text": "é"}
        message["text"] += "a" * (probe.FRAME_LIMIT - len(probe.encode(message)))
        frame = probe.encode(message)
        self.assertIn(b"\xc3\xa9", frame)
        self.assertEqual(len(frame), probe.FRAME_LIMIT)
        probe.expect(BytesIO(frame), message)
        message["text"] += "b"
        with self.assertRaises(probe.ProtocolError):
            probe.encode(message)
        oversized = BytesIO(b" " * 10000 + frame)
        with self.assertRaises(probe.ProtocolError):
            probe.expect(oversized, message)
        self.assertEqual(oversized.tell(), probe.FRAME_LIMIT + 1)

    def test_rejects_bad_encoding_boundaries_and_schema(self):
        ready = probe.encode(probe.READY)
        cases = [
            b"", b"\xff\n", b"{bad}\n", b"[]\n", ready[:-1], ready[:-1] + b"\r\n",
            ready.replace(b'"version":1', b'"version":1,"version":1'),
            probe.encode({**probe.READY, "version": True}),
            probe.encode({**probe.READY, "version": 1.0}),
            probe.encode({**probe.READY, "capabilities": []}),
            probe.encode({**probe.READY, "extra": False}),
        ]
        for frame in cases:
            with self.subTest(frame=frame), self.assertRaises(probe.ProtocolError):
                probe.expect(BytesIO(frame), probe.READY)


class ProcessTest(unittest.TestCase):
    def test_full_exchange(self):
        probe.probe()

    def test_rejects_protocol_errors_and_nonzero_exit(self):
        for fixture, failure in [
            ("version", "unexpected message"),
            ("grant", "unexpected message"),
            ("wrong-id", "unexpected message"),
            ("extra", "trailing response data"),
            ("crash", "child exited unsuccessfully"),
        ]:
            with self.subTest(fixture=fixture), self.assertRaisesRegex(probe.ProtocolError, failure):
                probe.probe(fixture)

    def test_stalled_child_is_reaped_and_next_exchange_succeeds(self):
        original = probe.subprocess.Popen
        children = []

        def spawn(*args, **kwargs):
            children.append(original(*args, **kwargs))
            return children[-1]

        with patch.object(probe.subprocess, "Popen", side_effect=spawn):
            with self.assertRaisesRegex(probe.ProtocolError, "deadline exceeded"):
                probe.probe("stall", timeout=0.25)
        self.assertEqual(len(children), 1)
        self.assertIsNotNone(children[0].returncode)
        probe.probe()

    def test_unknown_fixture_never_launches(self):
        with patch.object(probe.subprocess, "Popen") as start:
            with self.assertRaises(ValueError):
                probe.probe("unknown")
            start.assert_not_called()


if __name__ == "__main__":
    unittest.main()
