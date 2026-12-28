import hashlib
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import stage_release


class LibraryModulesTest(unittest.TestCase):
    def test_the_programs_are_not_libraries(self):
        modules = stage_release.library_modules()
        self.assertIn("syncr-engine", modules)
        self.assertFalse({"syncr-cli", "syncr-ui", "syncr-relay"} & set(modules))


class StageReleaseTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.downloads = Path(temp.name) / "downloaded"
        self.output = Path(temp.name) / "publish"
        for platform in ("linux-x86_64", "macos-aarch64", "windows-x86_64"):
            directory = self.downloads / f"distribution-{platform}"
            directory.mkdir(parents=True)
            for suffix in ("zip", "zip.sha256", "sbom.cdx.json", "old"):
                (directory / f"syncr-1.0.0-{platform}.{suffix}").touch()
        # The portable ZIP verifier has its own archive fixtures.
        verify = patch.object(stage_release.verify_distribution, "verify", return_value={"version": "1.0.0"})
        self.addCleanup(verify.stop)
        self.verify = verify.start()
        self.cli = self.archive("native-macos-aarch64", "syncr-1.0.0-macos-aarch64-native.tar.gz")
        self.app = self.archive("app-macos-aarch64", "syncr-1.0.0-macos-aarch64-app.zip")
        self.dmg = self.archive("app-macos-aarch64", "syncr-1.0.0-macos-aarch64.dmg")
        self.libraries = self.downloads / "libraries"
        self.libraries.mkdir()
        modules = patch.object(stage_release, "library_modules", return_value=["syncr-engine", "syncr-model"])
        self.addCleanup(modules.stop)
        modules.start()
        for name in ("syncr-engine", "syncr-model"):
            for kind in ("jar", "module"):
                (self.libraries / f"{name}-1.0.0.{kind}").write_text(name + kind)
        self.windows = self.archive("app-windows-x86_64", "syncr-1.0.0-windows-x86_64-app.zip")

    def archive(self, job, name):
        path = self.downloads / job / name
        path.parent.mkdir(exist_ok=True)
        path.write_bytes(name.encode())
        checksum = hashlib.sha256(path.read_bytes()).hexdigest()
        path.with_name(name + ".sha256").write_text(f"{checksum}  {name}\n", encoding="utf-8")
        return path

    def test_eight_manifests_and_only_expected_artifacts(self):
        stage_release.stage(self.downloads, self.output, "1.0.0")
        self.assertEqual(3, self.verify.call_count)
        self.assertEqual(8, len(list(self.output.glob("*.sha256"))))
        self.assertEqual(24, len(list(self.output.iterdir())))
        for archive, recipe in [(self.cli, "syncr.rb"), (self.app, "syncr-app.rb")]:
            text = (self.output / recipe).read_text(encoding="utf-8")
            self.assertIn(hashlib.sha256(archive.read_bytes()).hexdigest(), text)
            self.assertIn(f"/releases/download/v1.0.0/{archive.name}", text)

    def test_one_manifest_covers_every_library(self):
        stage_release.stage(self.downloads, self.output, "1.0.0")
        manifest = (self.output / "syncr-1.0.0-libraries.sha256").read_text(encoding="utf-8").splitlines()
        self.assertEqual(4, len(manifest))
        digest = hashlib.sha256((self.output / "syncr-model-1.0.0.jar").read_bytes()).hexdigest()
        self.assertIn(f"{digest}  syncr-model-1.0.0.jar", manifest)

    def test_missing_library_metadata_blocks_release(self):
        (self.libraries / "syncr-model-1.0.0.module").unlink()
        with self.assertRaises(FileNotFoundError):
            stage_release.stage(self.downloads, self.output, "1.0.0")

    def test_unexpected_library_blocks_release(self):
        (self.libraries / "syncr-cli-1.0.0.jar").touch()
        with self.assertRaisesRegex(ValueError, "syncr-cli"):
            stage_release.stage(self.downloads, self.output, "1.0.0")

    def test_changed_dmg_blocks_release(self):
        self.dmg.write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "Checksum mismatch"):
            stage_release.stage(self.downloads, self.output, "1.0.0")

    def test_missing_windows_app_blocks_release(self):
        self.windows.unlink()
        with self.assertRaises(FileNotFoundError):
            stage_release.stage(self.downloads, self.output, "1.0.0")

    def test_changed_app_blocks_release(self):
        self.app.write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "Checksum mismatch"):
            stage_release.stage(self.downloads, self.output, "1.0.0")
