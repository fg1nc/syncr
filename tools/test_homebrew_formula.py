import hashlib
import os
import tarfile
import tempfile
import unittest
from pathlib import Path

import homebrew_formula
import version

WINDOWS = os.name == "nt"


class HomebrewFormulaTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.arm = hashlib.sha256(b"arm").hexdigest()

    def test_formula_is_apple_silicon_only(self):
        text = homebrew_formula.render("0.1.0", self.arm)
        parsed = homebrew_formula.parse_formula(text)
        self.assertEqual("0.1.0", parsed["version"])
        self.assertEqual(self.arm, parsed["arm64_sha"])
        self.assertIn("syncr-0.1.0-macos-aarch64-native.tar.gz", parsed["arm64_url"])
        self.assertIn("depends_on arch: :arm64", text)
        self.assertNotIn("on_intel", text)
        self.assertNotIn("x86_64", text)
        self.assertIn('libexec.install Dir["*"]', text)
        self.assertIn('bin.install_symlink libexec/"syncr"', text)
        self.assertIn("brew uninstall", text)
        # Anyone can install: no GitHub account and no other tool.
        self.assertNotIn("DownloadStrategy", text)
        self.assertNotIn("using:", text)

    def test_formula_refuses_a_truncated_checksum(self):
        with self.assertRaisesRegex(ValueError, "arm64 sha256"):
            homebrew_formula.render("0.1.0", "abc")

    def test_formula_refuses_a_prerelease_version(self):
        with self.assertRaisesRegex(ValueError, "unsupported version"):
            homebrew_formula.render("0.1.0-beta.1", self.arm)

    def test_parse_rejects_an_intel_target(self):
        text = homebrew_formula.render("0.1.0", self.arm).replace(
            "depends_on arch: :arm64", 'on_intel do\n    url "x86_64"\n  end'
        )
        with self.assertRaisesRegex(ValueError, "Intel/x86_64"):
            homebrew_formula.parse_formula(text)

    @unittest.skipIf(WINDOWS, "POSIX mode bits; the archive is built and consumed on macOS")
    def test_native_archive_is_a_flat_syncr_payload(self):
        archive = Path(self.temp.name) / "syncr-0.1.0-macos-aarch64-native.tar.gz"
        payload = Path(self.temp.name) / "syncr"
        payload.write_bytes(b"#!/bin/sh\necho syncr\n")
        payload.chmod(0o755)
        with tarfile.open(archive, "w:gz") as bundle:
            bundle.add(payload, arcname="syncr")
        with tarfile.open(archive) as bundle:
            names = bundle.getnames()
            member = bundle.getmember("syncr")
        self.assertIn("syncr", names)
        self.assertTrue(all("/" not in name and ".." not in name for name in names))
        self.assertTrue(member.isfile())
        self.assertEqual(0o755, member.mode & 0o777)

    def test_write_round_trips(self):
        path = Path(self.temp.name) / "syncr.rb"
        homebrew_formula.write("1.2.3", self.arm, path)
        parsed = homebrew_formula.parse_formula(path.read_text(encoding="utf-8"))
        self.assertEqual("1.2.3", parsed["version"])
        self.assertEqual(self.arm, parsed["arm64_sha"])

    def test_checked_in_formula_uses_the_shared_version(self):
        parsed = homebrew_formula.parse_formula(homebrew_formula.FORMULA.read_text(encoding="utf-8"))
        self.assertEqual(version.read(), parsed["version"])
        self.assertEqual(homebrew_formula.render(parsed["version"], parsed["arm64_sha"]),
                         homebrew_formula.FORMULA.read_text(encoding="utf-8"))
        self.assertNotIn("x86_64", homebrew_formula.FORMULA.read_text(encoding="utf-8"))
