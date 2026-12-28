import os
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import call, patch

import linux_login_smoke as smoke


@unittest.skipUnless(sys.platform == "linux", "Linux user-manager integration")
class LinuxLoginTest(unittest.TestCase):
    def setUp(self):
        def start(patcher):
            self.addCleanup(patcher.stop)
            return patcher.start()

        self.admin = start(patch.object(smoke, "admin"))
        start(patch.dict(os.environ, GITHUB_ACTIONS="true", RUNNER_ENVIRONMENT="github-hosted", RUNNER_OS="Linux"))
        start(patch.object(Path, "read_text", return_value="systemd\n"))
        start(patch.object(smoke.secrets, "token_hex", return_value="abcd"))
        self.exists = start(patch.object(os.path, "lexists", return_value=False))
        start(patch.object(os, "getuid", return_value=1000))
        self.uid = start(patch.object(subprocess, "check_output", return_value="1204\n"))

    def test_self_hosted_refused(self):
        os.environ["RUNNER_ENVIRONMENT"] = "self-hosted"
        with self.assertRaises(SystemExit), smoke.temporary_account():
            self.fail()
        self.admin.assert_not_called()

    def test_existing_home_refused(self):
        self.exists.return_value = True
        with self.assertRaises(SystemExit), smoke.temporary_account():
            self.fail()
        self.admin.assert_not_called()

    def test_failed_creation_never_deletes_an_account(self):
        self.admin.side_effect = subprocess.CalledProcessError(1, "useradd")
        with self.assertRaises(subprocess.CalledProcessError), smoke.temporary_account():
            self.fail()
        self.assertEqual(["useradd"], [c.args[0] for c in self.admin.call_args_list])

    def test_never_operates_on_runner_user_manager(self):
        self.uid.return_value = "1000\n"
        with self.assertRaises(RuntimeError), smoke.temporary_account():
            self.fail()
        self.assertEqual(["useradd", "userdel"], [c.args[0] for c in self.admin.call_args_list])

    def test_failure_still_cleans_up_only_the_disposable_account(self):
        with self.assertRaisesRegex(RuntimeError, "fixture"), smoke.temporary_account():
            raise RuntimeError("fixture")
        self.assertEqual(self.admin.call_args_list[1:], [
            call("systemctl", "start", "user@1204.service"),
            call("systemctl", "stop", "user@1204.service"),
            call("userdel", "--remove", "syncr-abcd"),
        ])
