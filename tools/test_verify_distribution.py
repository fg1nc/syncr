import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

from verify_distribution import verify


class DistributionFixture(unittest.TestCase):
    version = "0.1.0-beta.1"

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.archive = Path(self.temp.name) / f"syncr-{self.version}-linux-x86_64.zip"
        self.sbom = self.archive.with_suffix(".sbom.cdx.json")
        self.manifest = self.archive.with_suffix(".zip.sha256")
        self.inventory = {"bomFormat": "CycloneDX", "specVersion": "1.6", "components": [
            {"type": "library", "group": "org.example", "name": "library", "licenses": [{"expression": "MIT"}], "hashes": [{"alg": "SHA-256", "content": hashlib.sha256(b"jar").hexdigest()}]}
        ]}

    def build(self, extra=None, inventory=None):
        inventory = self.inventory if inventory is None else inventory
        self.sbom.write_text(json.dumps(inventory), encoding="utf-8")
        files = dict.fromkeys(("LICENSE", "NOTICE", "bin/syncr", "bin/syncr.bat", "install.sh", "install.ps1",
                               "service.sh", "service.ps1", "runtime/bin/java", "runtime/release",
                               "runtime/legal/java.base/LICENSE", "docs/DISTRIBUTION.md"), b"fixture")
        files["THIRD-PARTY-NOTICES.txt"] = b"Third-party software\n\norg.example:library 1.0\n"
        files.update({"VERSION": self.version.encode() + b"\n", "SBOM.cdx.json": self.sbom.read_bytes(), "lib/lib.jar": b"jar"})
        files.update(extra or {})
        with zipfile.ZipFile(self.archive, "w") as bundle:
            for name, contents in files.items():
                info = zipfile.ZipInfo(f"syncr-{self.version}/" + name)
                info.external_attr = 0o100755 << 16
                bundle.writestr(info, contents)
        self.checksums()

    def checksums(self):
        self.manifest.write_text("".join(hashlib.sha256(path.read_bytes()).hexdigest() + "  " + path.name + "\n"
                                         for path in (self.archive, self.sbom)), encoding="utf-8")


class DistributionVerificationTest(DistributionFixture):
    def test_complete_archive_is_accepted(self):
        self.build()
        self.assertEqual(1, verify(self.archive)["libraries"])

    def test_tampered_archive_is_rejected(self):
        self.build()
        with self.archive.open("ab") as stream:
            stream.write(b"tampered")
        with self.assertRaisesRegex(ValueError, "checksum mismatch"):
            verify(self.archive)

    def test_omitted_sbom_checksum_is_rejected(self):
        self.build()
        self.manifest.write_text(self.manifest.read_text().splitlines()[0] + "\n")
        with self.assertRaisesRegex(ValueError, "exactly once"):
            verify(self.archive)

    def test_unlisted_library_is_rejected(self):
        self.build({"lib/injected.jar": b"extra"})
        with self.assertRaisesRegex(ValueError, "every bundled library"):
            verify(self.archive)

    def test_library_without_a_license_is_rejected(self):
        del self.inventory["components"][0]["licenses"]
        self.build()
        with self.assertRaisesRegex(ValueError, "no license recorded for library"):
            verify(self.archive)

    def test_library_without_a_notice_is_rejected(self):
        self.build({"THIRD-PARTY-NOTICES.txt": b"\norg.example:library-other 1.0\n"})
        with self.assertRaisesRegex(ValueError, "no third-party notice for library"):
            verify(self.archive)

    def test_traversal_is_rejected_before_extraction(self):
        self.build({"../outside": b"bad"})
        with self.assertRaisesRegex(ValueError, "unsafe archive"):
            verify(self.archive)

    def test_embedded_sbom_must_match(self):
        self.build({"SBOM.cdx.json": b"{}"})
        with self.assertRaisesRegex(ValueError, "SBOM differ"):
            verify(self.archive)


if __name__ == "__main__":
    unittest.main()
