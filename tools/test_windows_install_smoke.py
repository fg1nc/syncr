"""Local regressions for Windows acceptance guards, without registering login tasks."""
import os
from pathlib import Path
import subprocess
import unittest
from unittest.mock import patch

import windows_install_smoke as smoke


class WindowsInstallSmokeTest(unittest.TestCase):
    def test_refuse_persistent_host_before_extracting_anything(self):
        with patch.dict(os.environ, RUNNER_ENVIRONMENT="self-hosted"), patch.object(smoke, "extract") as extract:
            with self.assertRaisesRegex(RuntimeError, "disposable"):
                smoke.exercise(Path("candidate.zip"), Path("temporary"), None)
            extract.assert_not_called()

    def test_invalid_or_empty_signer_cannot_select_an_unsigned_smoke(self):
        with patch.object(smoke, "powershell") as powershell:
            for signer in ("", "f" * 39, "x" * 40):
                with self.assertRaises(ValueError):
                    smoke.check_signatures(Path("candidate"), signer)
            powershell.assert_not_called()

    def test_signature_failure_stops_before_installation_and_task_changes(self):
        directory = Path("extracted")
        with patch.dict(os.environ, RUNNER_ENVIRONMENT="github-hosted"), patch.object(smoke.os, "name", "nt"), \
                patch.object(smoke, "extract", return_value=directory), patch.object(smoke, "App") as app, \
                patch.object(smoke, "powershell", side_effect=subprocess.CalledProcessError(1, "powershell")) as shell:
            with self.assertRaises(subprocess.CalledProcessError):
                smoke.exercise(directory, directory, "f" * 40)
            app.assert_not_called()
            shell.assert_called_once()
            self.assertEqual(shell.call_args.kwargs["SYNCR_TEST_SIGNER"], "f" * 40)
            for keyword in ("syncr.exe", "SyncrTray.exe", "TimeStamperCertificate", "SignerCertificate.Thumbprint"):
                self.assertIn(keyword, shell.call_args.args[0])
