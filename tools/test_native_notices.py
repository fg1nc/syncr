from pathlib import Path
import tempfile
import unittest

import native_notices

COMPLETE = "com.h2database:h2 1.0\nGraalVM Community Edition 1.0 and OpenJDK\nOpenJDK in GraalVM (LICENSE)\n"


class NativeNoticesTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name)
        for name, text in (("LICENSE", "license"), ("NOTICE", "notice"), (native_notices.THIRD_PARTY, COMPLETE)):
            (self.directory / name).write_text(text, encoding="utf-8")

    def check(self):
        native_notices.check(self.directory, "LICENSE", "NOTICE")

    def test_a_complete_package_is_accepted(self):
        self.check()

    def test_a_missing_or_empty_file_is_refused(self):
        for name in ("LICENSE", "NOTICE", native_notices.THIRD_PARTY):
            with self.subTest(name=name):
                file = self.directory / name
                text = file.read_text(encoding="utf-8")
                file.write_text("", encoding="utf-8")
                with self.assertRaisesRegex(ValueError, name):
                    self.check()
                file.unlink()
                with self.assertRaisesRegex(ValueError, name):
                    self.check()
                file.write_text(text, encoding="utf-8")

    def test_notices_without_the_runtime_are_refused(self):
        (self.directory / native_notices.THIRD_PARTY).write_text("com.h2database:h2 1.0\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "GraalVM"):
            self.check()


if __name__ == "__main__":
    unittest.main()
