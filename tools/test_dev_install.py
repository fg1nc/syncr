"""Exercise the actual Gradle entry points without modifying the user's PATH."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

import version

ROOT = Path(__file__).resolve().parents[1]
WINDOWS = os.name == "nt"
GRADLE = ROOT / ("gradlew.bat" if WINDOWS else "gradlew")


class DevInstallTest(unittest.TestCase):
    def test_launcher_and_conflicts(self):
        with tempfile.TemporaryDirectory(prefix="syncr dev ") as temp:
            directory = Path(temp) / "bin"
            cli = directory / ("syncr.cmd" if WINDOWS else "syncr")

            def gradle(task, success=True):
                result = subprocess.run(
                    [str(GRADLE), task, f"-PbinDir={directory}", "-Pnative=false", "--no-daemon"],
                    cwd=ROOT, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=240,
                )
                self.assertEqual(success, result.returncode == 0, result.stdout)
                if not success:
                    self.assertIn("already exists", result.stdout)

            directory.mkdir()
            cli.write_text("existing package", encoding="utf-8")
            gradle("devInstall", success=False)
            self.assertEqual("existing package", cli.read_text(encoding="utf-8"))
            cli.unlink()
            gradle("devInstall")
            output = subprocess.check_output([str(cli), "--version"], text=True, timeout=30)
            self.assertIn(version.read(), output)
            gradle("devUninstall")
            self.assertFalse(os.path.lexists(cli))
            if WINDOWS:
                cli.write_text("foreign", encoding="utf-8")
            else:
                cli.symlink_to(directory / "unrelated")
            gradle("devUninstall")
            self.assertTrue(os.path.lexists(cli))
