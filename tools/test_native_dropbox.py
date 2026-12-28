from pathlib import Path
import subprocess
import unittest
from unittest.mock import patch

import native_dropbox as live


class NativeDropboxTest(unittest.TestCase):
    config = ("disposable=true\nbackend=dropbox\nprovider.root=/syncr-disposable-smoke\n"
              "provider.appKey=fixture\ncredential.refreshToken=a.b-c_d=\n")

    def test_only_disposable_configuration_and_real_service(self):
        self.assertEqual("appKey=fixture\nrefreshToken=a.b-c_d=\n", live.parse_config(self.config))
        for bad in ("", self.config.replace("true", "false"), self.config.replace("appKey", "wrong"),
                    self.config.replace("syncr-disposable-smoke", "personal"), self.config + "provider.endpoint=other",
                    self.config + "disposable=false", self.config.replace("a.b-c_d=", "")):
            with self.assertRaises(ValueError):
                live.parse_config(bad)

    def test_failure_does_not_expose_provider_text(self):
        denied = subprocess.CompletedProcess([], 1, b"", b"AUTH_REQUIRED private-data")
        with patch.object(live.subprocess, "run", return_value=denied), self.assertRaises(RuntimeError) as failure:
            live.invoke("fixture", Path("test"), "a", "init")
        self.assertIn("AUTH_REQUIRED", str(failure.exception))
        self.assertNotIn("private-data", str(failure.exception))
