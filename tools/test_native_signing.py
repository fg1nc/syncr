"""Refuse incomplete signing requests before any upload or use of a private key."""
import os
import shutil
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[1]


class NativeSigningTest(unittest.TestCase):
    @unittest.skipUnless(sys.platform == "darwin", "macOS build")
    def test_notarization_requires_an_archive_identity_and_profile(self):
        for args, reason in [
            ([], "requires --archive"),
            (["--archive", "--ad-hoc"], "cannot provide a Developer ID"),
            (["--archive"], "requires SYNCR_NOTARY_PROFILE"),
        ]:
            with self.subTest(args=args):
                result = subprocess.run(
                    [REPO / "macos/SyncrMenuBar/build-app.sh", "release", "--notarize", *args],
                    capture_output=True, text=True, env=dict(os.environ, SYNCR_NOTARY_PROFILE=""),
                )
                self.assertEqual(2, result.returncode)
                self.assertIn(reason, result.stderr)

    @unittest.skipUnless(sys.platform == "darwin", "requires ditto and plutil")
    def test_notarized_build_checks_the_delivered_archive_before_installing(self):
        # Real archive round trip with stand-ins for the compiler, identity and Apple service.
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "macos/SyncrMenuBar"
            source.mkdir(parents=True)
            for name in ("build-app.sh", "notarize.sh", "Info.plist"):
                shutil.copy2(REPO / "macos/SyncrMenuBar" / name, source)
            shutil.copytree(REPO / "macos/SyncrMenuBar/Resources", source / "Resources")

            def script(name, commands):
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("#!/bin/sh\nset -eu\n" + commands + "\n")
                path.chmod(0o700)

            script("swift", 'echo "$STUBS"')
            script("SyncrMenuBar", "exit 0")
            script("syncr-cli/build/native/nativeCompile/syncrn", 'echo "syncr 1.0.0 [native]"')
            (root / "syncr-cli/build/native/THIRD-PARTY-NOTICES.txt").write_text("notices")
            for name in ("LICENSE", "NOTICE"):
                (root / name).write_text(name)
            script("codesign", "exit 0")
            script("xcrun", """
case "$1 $2" in
    "notarytool submit") printf '{"id":"test","status":"%s"}' "$APPLE_RESULT" ;;
    "stapler staple") touch "$3/ticket" ;;
    "stapler validate") test -f "$3/ticket" && test "$3" = "$PWD/check/Syncr.app" && test "$FAIL" != ticket ;;
    *) exit 1 ;;
esac""")
            script("spctl", 'test -f "$4/ticket" && test "$FAIL" != gatekeeper')
            archive = source / "build/syncr-1.0.0-macos-aarch64-app.zip"
            for step in ("rejection", "ticket", "gatekeeper", "success"):
                with self.subTest(step=step):
                    env = dict(os.environ, PATH=f"{root}:/usr/bin:/bin", STUBS=str(root),
                               SYNCR_SIGN_IDENTITY="test", SYNCR_NOTARY_PROFILE="test", SYNCR_APP_VERSION="1.0.0",
                               APPLE_RESULT="Invalid" if step == "rejection" else "Accepted", FAIL=step)
                    result = subprocess.run(
                        [source / "build-app.sh", "release", "--archive", "--prebuilt-cli", "--notarize"],
                        env=env, capture_output=True, text=True,
                    )
                    self.assertEqual(step == "success", result.returncode == 0, result.stderr)
                    self.assertEqual(step == "success", archive.exists())
                    self.assertEqual(step == "success", (source / "build/Syncr.app").exists())

    @unittest.skipUnless(os.name == "nt", "Windows build")
    def test_windows_rejects_bad_signing_configuration_before_replacing_the_app(self):
        for cert, url, reason in [
            ("", "https://timestamp.invalid", "SYNCR_WINDOWS_CERT_THUMBPRINT"),
            ("bad", "https://timestamp.invalid", "SYNCR_WINDOWS_CERT_THUMBPRINT"),
            ("0" * 40, "", "SYNCR_WINDOWS_TIMESTAMP_URL"),
            ("0" * 40, "file:///test", "SYNCR_WINDOWS_TIMESTAMP_URL"),
            ("0" * 40, "http://127.0.0.1:1/", "No signing certificate"),
        ]:
            with self.subTest(reason=reason), tempfile.TemporaryDirectory() as temp:
                existing = Path(temp) / "Syncr" / "syncr.exe"
                existing.parent.mkdir()
                existing.write_bytes(b"previous build")
                result = subprocess.run(
                    ["powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                     "-File", REPO / "windows/SyncrTray/build-app.ps1",
                     "-Cli", sys.executable, "-Notices", __file__, "-Version", "1.0.0", "-OutDir", temp],
                    capture_output=True, env=dict(os.environ, SYNCR_WINDOWS_CERT_THUMBPRINT=cert,
                                                  SYNCR_WINDOWS_TIMESTAMP_URL=url),
                )
                self.assertNotEqual(0, result.returncode)
                self.assertIn(reason.encode(), result.stderr)
                self.assertFalse(list(Path(temp).glob("*.zip")))
                self.assertEqual(existing.read_bytes(), b"previous build")
