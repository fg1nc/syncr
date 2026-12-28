import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import configure_apple_signing as setup


class HostedSigning(unittest.TestCase):
    def test_environment_policies_are_verified_before_upload(self):
        env = {"total_count": 1, "environments": [{"name": setup.ENV}]}
        policy = {"deployment_branch_policy": {"custom_branch_policies": True}}
        extra = {"total_count": 1, "branch_policies": [{"type": "branch", "name": "*"}]}
        with patch.object(setup, "api", side_effect=[env, policy, extra]), self.assertRaises(SystemExit):
            setup.protect()
        valid = {"total_count": 2, "branch_policies": [{"name": n, "type": t} for t, n in setup.RULES]}
        with patch.object(setup, "api", side_effect=[env, policy, valid, valid]) as api:
            setup.protect()
            self.assertEqual(api.call_count, 4)

    @unittest.skipIf(os.name == "nt", "requires bash")
    def test_signing_cleanup_after_import_error(self):
        script = Path(__file__).resolve().parents[1] / "macos/SyncrMenuBar/hosted-sign.sh"
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            for name, commands in {
                "security": """echo "$1" >> "$RUNNER_TEMP/steps"
if [ "$1" = list-keychains ]; then echo '"previous"'; fi
if [ "$1" = import ]; then exit 7; fi""",
                "base64": "cat", "openssl": "echo fixture",
            }.items():
                tool = root / name
                tool.write_text("#!/bin/sh\n" + commands + "\n")
                tool.chmod(0o700)
            env = dict(os.environ, RUNNER_TEMP=temp, PATH=temp + os.pathsep + os.environ["PATH"],
                       RUNNER_ENVIRONMENT="github-hosted", RUNNER_OS="macOS", APPLE_API_KEY_ID="fixture",
                       APPLE_API_ISSUER_ID="fixture", APPLE_CERTIFICATE_P12_BASE64="fixture",
                       APPLE_CERTIFICATE_PASSWORD="fixture", APPLE_API_KEY_P8_BASE64="fixture")
            result = subprocess.run(["bash", script], env=env, capture_output=True)
            self.assertEqual(7, result.returncode, result.stderr)
            self.assertEqual(["list-keychains", "delete-keychain"], (root / "steps").read_text().splitlines()[-2:])
            self.assertFalse(list(root.glob("apple.*")))
            self.assertNotIn(b"fixture", result.stdout + result.stderr)
