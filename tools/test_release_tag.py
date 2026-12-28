import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import release_tag


class ReleaseTagTest(unittest.TestCase):
    def test_bump_from_highest_remote_stable_tag(self):
        tags = ["v1.10.3", "v1.9.9", "v2.0.0-beta.1", "other"]
        for part, target in [("patch", "1.10.4"), ("minor", "1.11.0"), ("major", "2.0.0")]:
            self.assertEqual(target, release_tag.plan(part, "1.10.3", tags))
            self.assertEqual(target, release_tag.plan(part, target, tags))

    def test_reject_invalid_duplicate_and_rollback(self):
        for request in ("1.0", "v1.0.0", "0.9.9", "1.0.0", "1.1.0", "patch"):
            with self.assertRaises(ValueError):
                release_tag.plan(request, "1.2.0", ["v1.0.0"])

    def test_default_selects_the_first_version_then_increments(self):
        self.assertEqual("0.1.0", release_tag.plan(None, "0.1.0", []))
        self.assertEqual("0.1.1", release_tag.plan(None, "0.1.0", ["v0.1.0"]))
        self.assertEqual("1.0.0", release_tag.plan(None, "1.0.0", ["v0.1.0"]))

    @patch("release_tag.time.sleep")
    @patch("release_tag.subprocess.run")
    @patch("release_tag.subprocess.check_output", side_effect=["", "456\n"])
    def test_wait_tracks_the_exact_run(self, listing, run, sleep):
        release_tag.wait_for_release("v1.0.0", "abc")
        self.assertIn("abc", listing.call_args.args[0])
        self.assertIn("v1.0.0", listing.call_args.args[0])
        self.assertEqual(["gh", "run", "watch", "456", "--exit-status"], run.call_args_list[0].args[0])
        self.assertEqual(["gh", "release", "view", "v1.0.0"], run.call_args_list[1].args[0][:4])

    def test_one_push_against_local_remote(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            # No network or user Git configuration for the synthetic release.
            env = dict(os.environ, GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1",
                       GIT_ALLOW_PROTOCOL="file", GIT_AUTHOR_NAME="Test", GIT_COMMITTER_NAME="Test",
                       GIT_AUTHOR_EMAIL="test@example.org", GIT_COMMITTER_EMAIL="test@example.org")

            def git(*args):
                return subprocess.check_output(["git", *args], cwd=root, env=env, text=True,
                                               stderr=subprocess.STDOUT).strip()

            def run(*args, success=True):
                result = subprocess.run([sys.executable, "-B", "tools/release_tag.py", *args],
                                        cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                                        stderr=subprocess.STDOUT)
                self.assertEqual(success, result.returncode == 0, result.stdout)
                return result.stdout

            git("init", "-b", "main")
            git("init", "--bare", "origin.git")
            git("remote", "add", "origin", "./origin.git")
            (root / ".gitignore").write_text("origin.git/\n", encoding="utf-8")
            (root / "VERSION").write_text("0.1.0\n", encoding="utf-8")
            for file in ("Formula/syncr.rb", "Casks/syncr-app.rb"):
                (root / file).parent.mkdir()
                (root / file).write_text("0.1.0\n", encoding="utf-8")
            (root / "tools").mkdir()
            for tool in ("version", "homebrew_formula", "homebrew_cask", "release_tag"):
                shutil.copy(Path(__file__).with_name(tool + ".py"), root / "tools")
            git("add", ".")
            git("commit", "-m", "baseline")
            git("push", "origin", "main")
            before = git("ls-remote", "origin")
            head = git("rev-parse", "HEAD")
            self.assertIn("v0.1.0", run("--dry-run"))
            self.assertIn("v0.1.1", run("patch", "--dry-run"))
            self.assertEqual(before, git("ls-remote", "origin"))
            self.assertEqual("", git("status", "--porcelain"))

            # A first release tags main directly.
            run()
            self.assertEqual(head, git("ls-remote", "origin", "refs/tags/v0.1.0").split()[0])
            run("0.1.0", success=False)
            (root / "dirty").touch()
            run("patch", success=False)
            (root / "dirty").unlink()
            git("switch", "-c", "feature")
            run("patch", success=False)
            git("switch", "main")
            git("tag", "v0.1.1")
            run("patch", success=False)
            git("tag", "-d", "v0.1.1")
            self.assertEqual("", git("ls-remote", "origin", "refs/tags/v0.1.1"))

            # Bumps publish a tag with an isolated version commit, leaving main untouched.
            run("patch")
            commit = git("ls-remote", "origin", "refs/tags/v0.1.1").split()[0]
            self.assertEqual(head, git("rev-parse", commit + "^"))
            self.assertEqual("0.1.1", git("show", commit + ":VERSION"))
            self.assertIn("0.1.1", git("show", commit + ":Formula/syncr.rb"))
            self.assertIn("0.1.1", git("show", commit + ":Casks/syncr-app.rb"))
            self.assertEqual(head, git("ls-remote", "origin", "refs/heads/main").split()[0])
            self.assertEqual(head, git("rev-parse", "HEAD"))
            self.assertEqual("main", git("branch", "--show-current"))
            self.assertEqual("", git("status", "--porcelain"))
            self.assertEqual("", git("tag", "--list"))
            self.assertIn("v0.1.2", run("--dry-run"))

            # The signing job accepts main and that version commit, and nothing else.
            git("fetch", "origin", "main")
            run("--check")
            run("--check", "v0.1.0")
            run("--check", "v0.1.1", success=False)
            git("switch", "--detach", commit)
            run("--check", "v0.1.1")
            run("--check", "v0.1.2", success=False)
            run("--check", success=False)
            (root / "extra").write_text("not reviewed\n", encoding="utf-8")
            git("add", "extra")
            git("commit", "--amend", "--no-edit")
            self.assertIn("more than the version", run("--check", "v0.1.1", success=False))
            git("switch", "--detach", commit)
            git("commit", "--allow-empty", "-m", "on top")
            self.assertIn("neither on origin/main", run("--check", "v0.1.1", success=False))
            git("switch", "main")
            run("0.1.1", success=False)
            git("commit", "--allow-empty", "-m", "unpublished")
            run("minor", success=False)
