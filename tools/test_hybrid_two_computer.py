import os
import threading
import unittest

import hybrid_two_computer
import p2p_rendezvous

# The scenarios need three machines; what is testable here is the coordination they
# depend on — the barrier, and the refusal to call one machine three.
WINDOWS = os.name == "nt"


class MeetingTest(unittest.TestCase):
    def setUp(self):
        if WINDOWS:
            self.skipTest("a hybrid root retains history, which needs a POSIX host")
        self.server = p2p_rendezvous.Server(("127.0.0.1", 0), p2p_rendezvous.Store())
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.shutdown)
        self.meeting = hybrid_two_computer.Meeting("127.0.0.1", self.port)

    def test_a_value_crosses(self):
        self.meeting.put("descriptor", "repo=abc")
        self.assertEqual("repo=abc", self.meeting.get("descriptor", timeout=5))

    def test_a_barrier_waits_for_the_other_machine(self):
        def publish_late():
            hybrid_two_computer.Meeting("127.0.0.1", self.port).put("joined", "yes")

        threading.Timer(1.5, publish_late).start()
        self.assertEqual("yes", self.meeting.get("joined", timeout=30))

    def test_a_key_nobody_publishes_names_itself(self):
        # The failure a run reads first must say which machine owed what, not that a
        # folder never converged.
        with self.assertRaises(hybrid_two_computer.SmokeFailure) as refused:
            self.meeting.get("s2-server-down", timeout=2)
        self.assertIn("s2-server-down", str(refused.exception))

    def test_find_picks_the_host_that_answers(self):
        found = hybrid_two_computer.Meeting.find(["192.0.2.1", "127.0.0.1"], self.port, timeout=30)
        self.assertEqual("127.0.0.1", found.host)

    def test_find_gives_up_saying_where_it_looked(self):
        with self.assertRaises(hybrid_two_computer.SmokeFailure) as refused:
            hybrid_two_computer.Meeting.find(["192.0.2.1"], self.port, timeout=2)
        self.assertIn("192.0.2.1", str(refused.exception))


class DistinctTest(unittest.TestCase):
    def setUp(self):
        if WINDOWS:
            self.skipTest("a hybrid root retains history, which needs a POSIX host")

    def test_another_machine_is_what_the_run_needs(self):
        self.assertTrue(hybrid_two_computer.distinct("the server", "some-other-host", False))

    def test_two_roles_on_one_machine_are_refused(self):
        here = hybrid_two_computer.platform_note()["node"]
        with self.assertRaises(hybrid_two_computer.SmokeFailure) as refused:
            hybrid_two_computer.distinct("the server", here, False)
        self.assertIn("two jobs shared a runner", str(refused.exception))

    def test_a_rehearsal_says_so_out_loud_and_carries_on(self):
        here = hybrid_two_computer.platform_note()["node"]
        self.assertFalse(hybrid_two_computer.distinct("the server", here, True))


if __name__ == "__main__":
    unittest.main()
