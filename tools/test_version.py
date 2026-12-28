import tempfile
import unittest
from pathlib import Path

import version


class VersionTest(unittest.TestCase):
    def test_checked_in_version_is_x_y_z(self):
        self.assertRegex(version.read(), r"^[0-9]+\.[0-9]+\.[0-9]+$")

    def test_tag_is_v_plus_version(self):
        self.assertEqual("v" + version.read(), version.tag_name())

    def test_prerelease_and_snapshot_are_refused(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "VERSION"
            for text in ("0.1.0-beta.1", "0.1.0-SNAPSHOT", "v0.1.0", "1.0"):
                path.write_text(text + "\n", encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "X.Y.Z"):
                    version.read(path)
