import contextlib
import io
import json
from pathlib import Path
import shutil
import subprocess
from unittest.mock import patch

from test_verify_distribution import DistributionFixture
import upgrade


class UpgradeTest(DistributionFixture):
    version = "0.2.0"

    def setUp(self):
        super().setUp()
        self.home = Path(self.temp.name) / "installation"
        docs = self.home / "versions/0.1.0/docs"
        docs.mkdir(parents=True)
        self.selector = self.home / "current-version"
        self.selector.write_text("0.1.0\n")
        (docs.parent / "VERSION").write_text("0.1.0\n")
        (docs / "DISTRIBUTION.md").write_text("### Supported compatibility\nSchema 1")
        self.build({"docs/DISTRIBUTION.md": b"### Supported compatibility\nSchema 2\n### Next"})
        self.archive.with_suffix(".zip.sha256.sigstore.json").write_text("fixture")

        def stub(target, **kwargs):
            mock = patch(target, **kwargs)
            self.addCleanup(mock.stop)
            return mock.start()

        stub("upgrade.host", return_value="linux-x86_64")
        self.view = stub("upgrade.subprocess.check_output", return_value=json.dumps({
            "tagName": "v0.2.0", "isDraft": False, "isPrerelease": False, "body": "Release notes\x1b[2J"}))
        self.run = stub("upgrade.subprocess.run", side_effect=self.command)
        self.answer = stub("builtins.input", return_value="INSTALL v0.2.0")
        self.output = io.StringIO()
        self.fail = None

    def command(self, args, check, env=None):
        self.assertTrue(check)
        if args[0] == "gh":
            self.stage = Path(args[args.index("--dir") + 1])
            for i, flag in enumerate(args):
                if flag == "--pattern":
                    shutil.copy(self.archive.parent / args[i + 1], self.stage)
                    if self.fail == "download":
                        raise KeyboardInterrupt
        elif args[0] == "cosign":
            self.assertEqual(["cosign", "verify-blob", "--bundle", self.stage / (self.archive.name + ".sha256.sigstore.json"),
                              "--certificate-identity",
                              "https://github.com/fg1nc/syncr/.github/workflows/release.yml@refs/tags/v0.2.0",
                              "--certificate-oidc-issuer", "https://token.actions.githubusercontent.com",
                              self.stage / self.manifest.name], args)
            if self.fail == "signature":
                raise subprocess.CalledProcessError(1, args)
        else:
            self.answer.assert_called_once()
            self.assertIn(args[0], ["powershell.exe", "sh"])
            self.assertTrue(args[-3].is_file())
            self.assertEqual(self.home.resolve(), args[-1])
            self.selector.write_text(self.version)

    def invoke(self, install=True):
        with contextlib.redirect_stdout(self.output):
            upgrade.upgrade(self.home, install)

    def tearDown(self):
        if hasattr(self, "stage"):
            self.assertFalse(self.stage.exists())

    def test_interrupted_download(self):
        self.fail = "download"
        with self.assertRaises(KeyboardInterrupt):
            self.invoke()
        self.answer.assert_not_called()
        self.assertEqual("0.1.0", upgrade.selected(self.home))

    def test_invalid_signature_stops_before_prompt(self):
        self.fail = "signature"
        with self.assertRaises(subprocess.CalledProcessError):
            self.invoke()
        self.answer.assert_not_called()
        self.assertEqual("0.1.0", upgrade.selected(self.home))

    def test_invalid_checksum_stops_before_prompt(self):
        self.archive.write_bytes(b"corrupt")
        with self.assertRaisesRegex(ValueError, "checksum mismatch"):
            self.invoke()
        self.answer.assert_not_called()

    def test_preview_and_cancel(self):
        self.invoke(False)
        self.answer.assert_not_called()
        self.answer.return_value = "yes"
        self.invoke()
        self.assertEqual("0.1.0", upgrade.selected(self.home))

    def test_approval_after_review(self):
        def approve(prompt):
            output = self.output.getvalue()
            for item in ("0.1.0", "0.2.0", "Release notes", "- Schema 1", "+ Schema 2", "Rollback"):
                self.assertIn(item, output)
            self.assertNotIn("\x1b", output)
            return "INSTALL v0.2.0"
        self.answer.side_effect = approve
        self.invoke()
        self.assertEqual(self.version, upgrade.selected(self.home))

    def test_changed_after_review(self):
        def tamper(prompt):
            (self.stage / self.archive.name).write_bytes(b"changed")
            return "INSTALL v0.2.0"
        self.answer.side_effect = tamper
        with self.assertRaisesRegex(ValueError, "archive changed"):
            self.invoke()
        self.assertEqual("0.1.0", upgrade.selected(self.home))

    def test_no_downgrade(self):
        self.view.return_value = json.dumps({"tagName": "v0.0.1", "isDraft": False, "isPrerelease": False})
        self.invoke()
        self.run.assert_not_called()
