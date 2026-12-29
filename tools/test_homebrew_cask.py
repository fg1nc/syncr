import hashlib
import os
import tempfile
import unittest
import zipfile
from pathlib import Path

import homebrew_cask
import homebrew_formula
import version

WINDOWS = os.name == "nt"


class HomebrewCaskTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.arm = hashlib.sha256(b"arm").hexdigest()

    def test_cask_is_apple_silicon_only(self):
        text = homebrew_cask.render("0.1.0", self.arm)
        parsed = homebrew_cask.parse_cask(text)
        self.assertEqual("0.1.0", parsed["version"])
        self.assertEqual(self.arm, parsed["arm64_sha"])
        self.assertIn("syncr-0.1.0-macos-aarch64-app.zip", parsed["arm64_url"])
        self.assertIn("depends_on arch: :arm64", text)
        self.assertNotIn("on_intel", text)
        # Anyone can install: no GitHub account and no other tool.
        self.assertNotIn("DownloadStrategy", text)
        self.assertNotIn("using:", text)

    def test_cask_installs_the_bundle_and_needs_ventura(self):
        text = homebrew_cask.render("0.4.2", self.arm)
        self.assertIn('  app "Syncr.app"', text)
        # A cask that names a bundle its archive does not hold cannot install.
        self.assertIn('  app "SyncrMenuBar.app"', homebrew_cask.render("0.4.1", self.arm))
        # macOS 13 is what MenuBarExtra needs; a cask that installs on 12
        # would put an app there that cannot launch.
        self.assertIn('depends_on macos: :ventura', text)

    def test_cask_quits_the_app_it_replaces(self):
        text = homebrew_cask.render("0.4.2", self.arm)
        self.assertIn(f'uninstall quit: "{homebrew_cask.BUNDLE_ID}"', text)
        # Quitting on upgrade is Homebrew's default. Asking for it by name makes
        # the versions that do not reopen the app close it for good.
        self.assertNotIn("on_upgrade", text)
        info = (homebrew_cask.ROOT / "macos" / "SyncrMenuBar" / "Info.plist").read_text(encoding="utf-8")
        self.assertIn(f"<string>{homebrew_cask.BUNDLE_ID}</string>", info)
        # An app that leaves its former daemon running still needs the manual stop.
        self.assertNotIn("uninstall quit:", homebrew_cask.render("0.4.1", self.arm))

    def test_cask_says_what_it_leaves_behind(self):
        text = homebrew_cask.render("0.1.0", self.arm)
        # The app can link ~/.local/bin/syncr, and an uninstall that silently
        # leaves a dangling symlink behind should at least have said so.
        self.assertIn("~/.local/bin/syncr", text)
        self.assertIn("brew uninstall", text)

    def test_cask_refuses_a_truncated_checksum(self):
        with self.assertRaisesRegex(ValueError, "arm64 sha256"):
            homebrew_cask.render("0.1.0", "abc")

    def test_cask_refuses_a_prerelease_version(self):
        with self.assertRaisesRegex(ValueError, "unsupported version"):
            homebrew_cask.render("0.1.0-beta.1", self.arm)

    def test_parse_rejects_an_intel_target(self):
        text = homebrew_cask.render("0.1.0", self.arm).replace(
            "depends_on arch: :arm64", 'on_intel do\n    url "x86_64"\n  end'
        )
        with self.assertRaisesRegex(ValueError, "Intel/x86_64"):
            homebrew_cask.parse_cask(text)

    def test_write_round_trips(self):
        path = Path(self.temp.name) / "syncr-app.rb"
        homebrew_cask.write("1.2.3", self.arm, path)
        parsed = homebrew_cask.parse_cask(path.read_text(encoding="utf-8"))
        self.assertEqual("1.2.3", parsed["version"])
        self.assertEqual(self.arm, parsed["arm64_sha"])

    def test_checked_in_cask_uses_the_shared_version(self):
        parsed = homebrew_cask.parse_cask(homebrew_cask.CASK.read_text(encoding="utf-8"))
        self.assertEqual(version.read(), parsed["version"])
        self.assertEqual(homebrew_cask.render(parsed["version"], parsed["arm64_sha"]),
                         homebrew_cask.CASK.read_text(encoding="utf-8"))

    def test_the_token_does_not_collide_with_the_formula(self):
        # One tap holds both. Same token would make `brew install syncr`
        # ambiguous, and the tie-break should not be Homebrew's preference.
        cask = homebrew_cask.render("0.1.0", self.arm)
        formula = homebrew_formula.render("0.1.0", self.arm)
        self.assertIn('cask "syncr-app"', cask)
        self.assertIn("class Syncr < Formula", formula)

    @unittest.skipIf(WINDOWS, "POSIX mode bits; the archive is built and consumed on macOS")
    def test_app_archive_carries_the_bundle_and_the_executables(self):
        archive = Path(self.temp.name) / "syncr-0.1.0-macos-aarch64-app.zip"
        app = Path(self.temp.name) / "Syncr.app" / "Contents" / "MacOS"
        app.mkdir(parents=True)
        (app.parent / "Info.plist").write_text("<plist/>", encoding="utf-8")
        for name in ("SyncrMenuBar", "syncr"):
            binary = app / name
            binary.write_bytes(b"#!/bin/sh\necho hi\n")
            binary.chmod(0o755)
        root = Path(self.temp.name)
        with zipfile.ZipFile(archive, "w") as bundle:
            for path in sorted((root / "Syncr.app").rglob("*")):
                bundle.write(path, arcname=str(path.relative_to(root)))
        with zipfile.ZipFile(archive) as bundle:
            names = bundle.namelist()
        # The bundle has to sit at the archive root for `app "Syncr.app"`
        # to find it, and the syncr inside it is the point of the whole thing.
        self.assertTrue(all(name.startswith("Syncr.app/") for name in names))
        self.assertIn("Syncr.app/Contents/MacOS/syncr", names)
        self.assertIn("Syncr.app/Contents/Info.plist", names)


if __name__ == "__main__":
    unittest.main()
