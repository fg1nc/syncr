import csv
from datetime import date, timedelta
from pathlib import Path
import tempfile
import unittest

import beta


class PilotTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.file = Path(tmp.name) / "pilot.csv"
        self.start = date(2026, 1, 1)
        self.end = self.start + timedelta(days=27)
        beta.initialize(self.file, self.start, "a" * 40)
        with self.file.open() as stream:
            self.rows = list(csv.DictReader(stream))
        for i, row in enumerate(self.rows):
            offset = (0, 7, 14, 27)[beta.SCENARIOS.index(row["scenario"])]
            mac = row["provider"] == "webdav"
            row.update(observed=(self.start + timedelta(days=offset)).isoformat(),
                       device_a="D001", os_a="linux", device_b="D003" if mac else "D002",
                       os_b="macos" if mac else "windows", result="pass", evidence=f"E{i:04}")

    def check(self, rows, day=None):
        with self.file.open("w", newline="") as stream:
            writer = csv.DictWriter(stream, fieldnames=beta.FIELDS)
            writer.writeheader()
            writer.writerows(rows)
        return beta.report(self.file, day or self.end)["coverage_complete"]

    def test_blank_and_missing_are_pending_and_init_is_exclusive(self):
        self.assertEqual(24, len(beta.report(self.file, self.end)["pending"]))
        with self.assertRaises(FileExistsError):
            beta.initialize(self.file, self.start, "a" * 40)
        self.assertFalse(self.check(self.rows[1:]))

    def test_final_verification_needs_elapsed_fourth_week(self):
        self.assertTrue(self.check(self.rows))
        with self.assertRaises(ValueError):
            self.check(self.rows, self.end - timedelta(days=1))
        self.rows[-1]["observed"] = (self.end - timedelta(days=1)).isoformat()
        with self.assertRaises(ValueError):
            self.check(self.rows)

    def test_failures_block_even_with_full_coverage(self):
        for result in ("fail", "blocked"):
            self.rows[0]["result"] = result
            self.assertFalse(self.check(self.rows))

    def test_missing_platform(self):
        for row in self.rows:
            row["os_b"] = "windows"
        self.assertFalse(self.check(self.rows))

    def test_invalid_or_duplicate_record(self):
        with self.assertRaises(ValueError):
            self.check(self.rows + [self.rows[0]])
        for key, value in (("device_b", "D001"), ("device_a", "D009"), ("revision", "b"*40),
                           ("observed", self.end.isoformat()), ("evidence", "/personal/path"),
                           ("os_b", "unknown"), ("result", "unknown")):
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.check([dict(self.rows[0], **{key: value})] + self.rows[1:])


if __name__ == "__main__":
    unittest.main()
