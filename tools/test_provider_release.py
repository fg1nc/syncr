"""Gate regressions use synthetic JUnit evidence, never real service credentials."""
import contextlib
import io
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

import provider_release as release


def all_cases():
    return [(f"{family.upper()}: {fault}", None)
            for family in sorted(release.FAMILIES) for fault in sorted(release.FAULTS)]


def write_suite(path, cases, stdout=""):
    suite = ET.Element("testsuite", tests=str(len(cases)),
                       failures=str(sum(status == "failure" for _, status in cases)),
                       errors=str(sum(status == "error" for _, status in cases)),
                       skipped=str(sum(status == "skipped" for _, status in cases)))
    for name, status in cases:
        case = ET.SubElement(suite, "testcase", name=name)
        if status:
            ET.SubElement(case, status)
    ET.SubElement(suite, "system-out").text = stdout
    path.parent.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(suite).write(path, encoding="utf-8", xml_declaration=True)


class ProviderReleaseGateTest(unittest.TestCase):
    def run_gate(self, cases, live=(), require_live=True, other=(), last_build=False):
        """Invoke the actual CLI entry point while substituting Gradle-produced report files."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            live_runs = iter(live)

            def suites():
                results = root / "syncr-cli/build/test-results/test"
                if cases is not None:
                    write_suite(results / "TEST-io.fginc.syncr.cli.ProviderReleaseMatrixTest.xml", cases)
                if other:
                    write_suite(results / "TEST-io.fginc.syncr.cli.OtherTest.xml", other)

            def gradle(command, **kwargs):
                self.assertFalse(last_build, "the last build is judged as it is")
                if require_live:
                    self.assertIn("--no-build-cache", command)
                if ":syncr-cli:providerLiveSmoke" not in command:
                    self.assertEqual(require_live, "--rerun-tasks" in command)
                    suites()
                else:
                    backend, protocol, status = next(live_runs)
                    path = root / "syncr-cli/build/test-results/providerLiveSmoke/TEST-smoke.xml"
                    path.unlink(missing_ok=True)
                    if status != "missing":
                        marker = f"LIVE_SMOKE backend={backend} protocol={protocol} repository=disposable status=passed"
                        write_suite(path, [("smoke", status)], marker)
                return SimpleNamespace(returncode=0)

            if last_build:
                suites()
            argv = ["provider_release.py"] + (["--require-live"] if require_live else []) \
                + (["--from-last-build"] if last_build else [])
            for index in range(len(live)):
                argv.extend(["--live-config", str(root / f"private-{index}.properties")])
            with patch.object(release, "ROOT", root), \
                    patch.object(release.subprocess, "run", side_effect=gradle), \
                    patch.object(release.subprocess, "check_output", side_effect=["test-commit\n", ""]), \
                    patch.object(release.sys, "argv", argv), contextlib.redirect_stdout(io.StringIO()):
                code = release.main()
            summary = json.loads(next((root / "build/provider-release").glob("*/summary.json")).read_text())
            return code, summary

    @staticmethod
    def all_live():
        return [("ftp" if family == "ftps" else family, family, None)
                for family in sorted(release.FAMILIES)]

    def test_failure_diagnostics_never_copy_service_messages(self):
        suite = ET.Element("testsuite")
        self.assertIsNone(release.live_failure(suite))
        error = ET.SubElement(suite, "failure")
        for marker, category in (("StorageException: AUTH_REQUIRED:", "AUTH_REQUIRED"),
                                 ("StorageException: FORBIDDEN: missing_scope", "MISSING_SCOPE"),
                                 ("Dropbox refused the refresh token", "REFRESH_REFUSED"),
                                 ("dropbox needs 'appKey'", "MISSING_APP_KEY"),
                                 ("dropbox needs a 'refreshToken'", "MISSING_REFRESH_TOKEN"),
                                 ("arbitrary server response", "UNCLASSIFIED")):
            error.text = marker + " secret-value https://private.invalid"
            self.assertEqual(category, release.live_failure(suite))

    def test_no_xml_cannot_pass_even_with_every_live_family(self):
        code, summary = self.run_gate(None, self.all_live(), require_live=False)
        self.assertEqual(1, code)
        self.assertEqual("failed", summary["release_gate"])
        self.assertEqual([], summary["missing_live_families"])
        self.assertEqual(48, sum(map(len, summary["missing_matrix_cases"].values())))

    def test_live_dropbox_cannot_replace_its_absent_fault_matrix(self):
        cases = [case for case in all_cases() if not case[0].startswith("DROPBOX:")]
        code, summary = self.run_gate(cases, self.all_live())
        self.assertEqual(1, code)
        self.assertEqual("failed", summary["release_gate"])
        self.assertEqual({"dropbox": sorted(release.FAULTS)}, summary["missing_matrix_cases"])

    def test_live_smokes_cannot_replace_one_missing_fault(self):
        code, summary = self.run_gate(all_cases()[1:], self.all_live())
        self.assertEqual(1, code)
        self.assertEqual("failed", summary["release_gate"])
        self.assertEqual(1, sum(map(len, summary["missing_matrix_cases"].values())))

    def test_skipped_failed_and_errored_matrix_cases_never_count(self):
        for status in ("skipped", "failure", "error"):
            with self.subTest(status=status):
                cases = all_cases()
                name, _ = cases[0]
                cases[0] = (name, status)
                code, summary = self.run_gate(cases, self.all_live())
                self.assertEqual(1, code)
                self.assertEqual("failed", summary["release_gate"])
                self.assertEqual(1, sum(map(len, summary["missing_matrix_cases"].values())))

    def test_a_cli_test_of_another_system_may_be_skipped(self):
        code, summary = self.run_gate(all_cases(), other=[("only on macOS", "skipped"), ("everywhere", None)],
                                      require_live=False)
        self.assertEqual(0, code)
        self.assertEqual("blocked", summary["release_gate"])
        self.assertEqual(["dropbox"], summary["missing_live_families"])
        self.assertEqual(1, summary["cli_tests"]["skipped"])

    def test_a_cli_test_that_fails_outside_the_matrix_still_fails_the_gate(self):
        for status in ("failure", "error"):
            with self.subTest(status=status):
                code, summary = self.run_gate(all_cases(), other=[("anything", status)], require_live=False)
                self.assertEqual(1, code)
                self.assertEqual("failed", summary["release_gate"])

    def test_the_last_build_is_judged_by_the_same_rules_without_running_it(self):
        skipped = [("FILESYSTEM: QUOTA", "skipped") if name == "FILESYSTEM: QUOTA" else (name, status)
                   for name, status in all_cases()]
        for cases, expected_code, gate in ((all_cases(), 0, "blocked"), (skipped, 1, "failed"), (None, 1, "failed")):
            with self.subTest(gate=gate):
                code, summary = self.run_gate(cases, require_live=False, last_build=True)
                self.assertEqual(expected_code, code)
                self.assertEqual(gate, summary["release_gate"])
                self.assertTrue(summary["from_last_build"])

    def test_the_last_build_is_never_live_evidence(self):
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            self.run_gate(all_cases(), last_build=True)

    def test_duplicate_case_does_not_mask_incomplete_evidence(self):
        cases = all_cases()
        code, summary = self.run_gate(cases + [cases[0]], self.all_live())
        self.assertEqual(1, code)
        self.assertEqual("failed", summary["release_gate"])
        self.assertEqual(1, sum(map(len, summary["missing_matrix_cases"].values())))

    def test_complete_matrix_still_needs_real_dropbox_smoke(self):
        for require_live, expected_code in ((False, 0), (True, 1)):
            with self.subTest(require_live=require_live):
                code, summary = self.run_gate(all_cases(), require_live=require_live)
                self.assertEqual(expected_code, code)
                self.assertEqual("blocked", summary["release_gate"])
                self.assertEqual(["dropbox"], summary["missing_live_families"])
                self.assertEqual({}, summary["missing_matrix_cases"])

    def test_complete_matrix_and_dropbox_smoke_pass(self):
        code, summary = self.run_gate(all_cases(), [("dropbox", "dropbox", None)])
        self.assertEqual(0, code)
        self.assertEqual("passed", summary["release_gate"])
        self.assertEqual([], summary["missing_live_families"])
        self.assertEqual({}, summary["missing_matrix_cases"])

    def test_other_backend_protocol_cannot_claim_ftps_evidence(self):
        code, summary = self.run_gate(all_cases(), [("filesystem", "ftps", None)])
        self.assertEqual(1, code)
        self.assertEqual("filesystem", summary["live"][0]["family"])
        self.assertEqual(["dropbox"], summary["missing_live_families"])

    def test_live_markers_cannot_hide_missing_or_unsuccessful_reports(self):
        for status in ("missing", "skipped", "failure", "error"):
            with self.subTest(status=status):
                code, summary = self.run_gate(all_cases(), [("dropbox", "dropbox", status)])
                self.assertEqual(1, code)
                self.assertEqual("failed", summary["release_gate"])
                self.assertEqual(["dropbox"], summary["missing_live_families"])


if __name__ == "__main__":
    unittest.main()
