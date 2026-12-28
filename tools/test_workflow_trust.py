"""Static tripwires for the repository workflow conventions. No YAML dependency on runners."""
from pathlib import Path
import re
import unittest

WORKFLOWS = Path(__file__).resolve().parents[1] / ".github" / "workflows"


class WorkflowTrustTest(unittest.TestCase):
    def test_external_actions_are_pinned_and_checkout_does_not_save_credentials(self):
        for path in WORKFLOWS.glob("*.yml"):
            data = path.read_text(encoding="utf-8")
            self.assertRegex(data, r"(?m)^permissions:", path)
            self.assertNotIn("pull_request_target:", data, path)
            for match in re.finditer(r"(?m)^ *(?:- )?uses: (\S+)", data):
                action = match.group(1)
                if action.startswith("./"):
                    continue
                self.assertRegex(action, r"^[^@]+@[0-9a-f]{40}$", path)
                if action.startswith("actions/checkout@"):
                    step = data[match.end():].split("\n      - ", 1)[0]
                    self.assertEqual(step.count("persist-credentials: false"), 1, path)
                    self.assertNotIn("persist-credentials: true", step, path)

    def test_apple_rehearsal_is_an_explicit_main_only_submission(self):
        workflow = (WORKFLOWS / "apple-readiness.yml").read_text(encoding="utf-8")
        self.assertIn("workflow_dispatch:", workflow)
        self.assertIn("default: false", workflow)
        self.assertIn("github.ref == 'refs/heads/main' && inputs.submit", workflow)
        self.assertNotIn(": write", workflow)
        self.assertNotIn("gh release", workflow)
        self.assertNotIn("self-hosted", workflow)
        self.assertIn("environment: apple-signing", workflow)
        self.assertIn('python3 tools/release_tag.py --check "$GITHUB_REF_NAME"', workflow)
        self.assertEqual(2, workflow.count("runs-on: macos-15"))
        self.assertNotIn("secrets.APPLE_", workflow.split("  verify:")[1])
        self.assertIn("needs: notarize", workflow)
        self.assertIn("delivery: [dmg, cask]", workflow)

    def test_release_hands_its_secrets_down_to_apple_signing(self):
        for caller, called in (("release.yml", "distributions.yml"), ("distributions.yml", "apple-readiness.yml")):
            text = (WORKFLOWS / caller).read_text(encoding="utf-8")
            job = text.split(f"uses: ./.github/workflows/{called}\n", 1)[1].split("\n\n", 1)[0]
            self.assertIn("secrets: inherit", job, caller)

    def test_nightly_reports_timeouts_but_not_a_night_cancelled_by_hand(self):
        nightly = (WORKFLOWS / "nightly.yml").read_text(encoding="utf-8")
        condition = nightly.split("\n  report:\n", 1)[1].split("if: >-", 1)[1].split("runs-on:", 1)[0]
        self.assertIn("!cancelled()", condition)
        self.assertNotIn("always()", condition)
        self.assertIn("contains(needs.*.result, 'failure')", condition)
        self.assertIn("contains(needs.*.result, 'cancelled')", condition)

    def test_release_notes_disclose_experimental_storage(self):
        notes = (WORKFLOWS / "release.yml").read_text(encoding="utf-8").split("<<NOTES", 1)[1].split("NOTES\n", 1)[0]
        self.assertIn("Amazon S3 and Google Drive storage is experimental", notes)

    def test_a_public_repository_never_uses_our_machines(self):
        # These drills need our own machines and are kept with the relay, outside the application.
        private = ("relay.yml", "p2p-two-computer.yml", "hybrid-two-computer.yml")
        for path in WORKFLOWS.glob("*.yml"):
            if path.name in private:
                continue
            jobs = path.read_text(encoding="utf-8").split("\njobs:\n", 1)[1]
            for job in re.split(r"(?m)^  (?=[\w-]+:$)", jobs)[1:]:
                runner = re.search(r"(?m)^    runs-on:(.*(?:\n      .*)*)", job)
                if runner is None or not re.search("self-hosted|matrix.runner", runner.group(1)):
                    continue
                condition = re.search(r"(?m)^    if: github\.event\.repository\.private && ", job)
                self.assertTrue(condition or "github.event.repository.private" in runner.group(1),
                                f"{path.name}: {job.splitlines()[0]}")

    def test_build_routing(self):
        build = (WORKFLOWS / "build.yml").read_text(encoding="utf-8")
        selector = build.split("runs-on: >-", 1)[1].split("timeout-minutes:", 1)[0]
        self.assertIn("(!github.event.repository.private ||", selector)
        self.assertIn('"linux":"ubuntu-24.04"', selector)
        self.assertIn('!contains(fromJSON(\'["pull_request","merge_group","push"]\')', build)
        self.assertNotIn(": write", build)
        self.assertNotIn("secrets.", build)
        self.assertIn("uses: ./.github/workflows/build.yml", (WORKFLOWS / "nightly.yml").read_text(encoding="utf-8"))
        release = (WORKFLOWS / "release.yml").read_text(encoding="utf-8")
        build_jobs, publish = release.split("\n  publish:\n")
        self.assertIn("hosted: all", build_jobs)
        self.assertNotIn(": write", build_jobs)
        self.assertIn("id-token: write", publish)
