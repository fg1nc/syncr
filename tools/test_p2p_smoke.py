import contextlib
import io
import json
import os
import tempfile
import unittest
from pathlib import Path

import p2p_smoke

WINDOWS = os.name == "nt"


class FolderDigestTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def write(self, relative, text):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        return path

    def test_same_content_in_the_same_places_is_the_same_digest(self):
        self.write("a.txt", "one")
        self.write("nested/b.txt", "two")
        first = p2p_smoke.folder_digest(p2p_smoke.folder_entries(self.root))

        other = Path(tempfile.mkdtemp(dir=self.temp.name))
        (other / "nested").mkdir()
        (other / "a.txt").write_text("one", encoding="utf-8")
        (other / "nested" / "b.txt").write_text("two", encoding="utf-8")
        self.assertEqual(first, p2p_smoke.folder_digest(p2p_smoke.folder_entries(other)))

    def test_moving_a_file_changes_the_digest(self):
        self.write("a.txt", "one")
        before = p2p_smoke.folder_digest(p2p_smoke.folder_entries(self.root))
        (self.root / "a.txt").rename(self.root / "b.txt")
        self.assertNotEqual(before, p2p_smoke.folder_digest(p2p_smoke.folder_entries(self.root)))

    def test_editing_a_file_changes_the_digest(self):
        self.write("a.txt", "one")
        before = p2p_smoke.folder_digest(p2p_smoke.folder_entries(self.root))
        self.write("a.txt", "one edited")
        self.assertNotEqual(before, p2p_smoke.folder_digest(p2p_smoke.folder_entries(self.root)))

    def test_local_state_is_excluded_so_two_devices_can_agree(self):
        self.write("a.txt", "one")
        expected = p2p_smoke.folder_entries(self.root)
        self.write(".syncr/state.db", "device-specific bookkeeping")
        self.assertEqual(expected, p2p_smoke.folder_entries(self.root))

    @unittest.skipIf(WINDOWS, "POSIX symbolic links")
    def test_a_symlink_is_not_the_file_it_points_at(self):
        self.write("a.txt", "one")
        (self.root / "link.txt").symlink_to("a.txt")
        entries = p2p_smoke.folder_entries(self.root)
        self.assertEqual("symlink:a.txt", entries["link.txt"])
        self.assertNotEqual(entries["a.txt"], entries["link.txt"])


class RouteTest(unittest.TestCase):
    """`--expect-route` is the only check that can tell a relayed run from a direct one."""

    def status(self, *routes):
        return {"configured": True, "peers": [{"peer": {"route": route}} for route in routes]}

    def test_the_routes_of_every_configured_peer_are_read(self):
        self.assertEqual(["relay", "direct"], p2p_smoke.routes(self.status("relay", "direct")))

    def test_a_status_the_daemon_could_not_answer_has_no_routes(self):
        self.assertEqual([], p2p_smoke.routes(None))
        self.assertEqual([], p2p_smoke.routes("no daemon is running"))

    def test_a_device_with_no_configured_peer_reports_nothing(self):
        self.assertEqual([], p2p_smoke.routes({"configured": False, "peers": []}))


class SummaryTest(unittest.TestCase):
    """The table a CI run summary keeps when the artifact cannot be uploaded."""

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)

    def capture(self, name, hostname, label, route):
        path = Path(self.temp.name) / name
        path.write_text(
            json.dumps(
                {
                    "label": label,
                    "device": {"hostname": hostname},
                    "digest": "abcdef0123456789" + "0" * 48,
                    "fileCount": 3,
                    "files": {},
                    "peerStatus": {"peers": [{"peer": {"route": route}}]} if route is not None else None,
                }
            ),
            encoding="utf-8",
        )
        return str(path)

    def summary(self, *paths):
        return p2p_smoke.summary(type("Args", (), {"captures": list(paths)})())

    def test_every_capture_becomes_one_row_with_its_route(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(
                0,
                self.summary(
                    self.capture("mini.json", "mini", "relay-only", "relay"),
                    self.capture("air.json", "air", "relay-only", "relay"),
                ),
            )
        text = out.getvalue()
        self.assertIn("| relay-only | mini | 3 | `abcdef0123456789` | relay |", text)
        self.assertIn("| relay-only | air | 3 | `abcdef0123456789` | relay |", text)

    def test_a_capture_taken_with_no_daemon_answering_still_has_a_row(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(0, self.summary(self.capture("mini.json", "mini", "offline-edits", None)))
        self.assertIn("| offline-edits | mini | 3 | `abcdef0123456789` | - |", out.getvalue())


class CompareTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)

    def capture(self, name, hostname, label, files):
        path = Path(self.temp.name) / name
        path.write_text(
            json.dumps(
                {
                    "label": label,
                    "device": {"hostname": hostname},
                    "digest": p2p_smoke.folder_digest(files),
                    "fileCount": len(files),
                    "files": files,
                }
            ),
            encoding="utf-8",
        )
        return str(path)

    def compare(self, *paths):
        return p2p_smoke.compare(type("Args", (), {"captures": list(paths)})())

    def test_two_devices_holding_the_same_tree_converge(self):
        files = {"a.txt": "hash-a", "b.txt": "hash-b"}
        self.assertEqual(
            0,
            self.compare(
                self.capture("mini.json", "mini", "initial-sync", files),
                self.capture("air.json", "air", "initial-sync", files),
            ),
        )

    def test_a_missing_file_fails_rather_than_passing_quietly(self):
        self.assertEqual(
            1,
            self.compare(
                self.capture("mini.json", "mini", "initial-sync", {"a.txt": "hash-a", "b.txt": "hash-b"}),
                self.capture("air.json", "air", "initial-sync", {"a.txt": "hash-a"}),
            ),
        )

    def test_the_same_path_with_different_content_fails(self):
        self.assertEqual(
            1,
            self.compare(
                self.capture("mini.json", "mini", "conflict", {"a.txt": "hash-a"}),
                self.capture("air.json", "air", "conflict", {"a.txt": "hash-different"}),
            ),
        )

    def test_comparing_two_different_scenarios_is_refused(self):
        files = {"a.txt": "hash-a"}
        self.assertEqual(
            2,
            self.compare(
                self.capture("mini.json", "mini", "initial-sync", files),
                self.capture("air.json", "air", "offline-edits", files),
            ),
        )

    def test_comparing_one_device_with_itself_is_refused(self):
        files = {"a.txt": "hash-a"}
        self.assertEqual(
            2,
            self.compare(
                self.capture("first.json", "mini", "initial-sync", files),
                self.capture("second.json", "mini", "initial-sync", files),
            ),
        )


if __name__ == "__main__":
    unittest.main()
