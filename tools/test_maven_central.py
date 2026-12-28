import base64
from http.server import BaseHTTPRequestHandler, HTTPServer
import io
import json
import os
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch
import zipfile

import maven_central

ROOT = Path(__file__).resolve().parents[1]


class MavenCentralTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.staging = Path(temporary.name)
        self.folder = self.staging / maven_central.GROUP / "syncr-model" / "1.2.3"
        self.folder.mkdir(parents=True)
        for suffix in maven_central.SUFFIXES:
            for extra in ("", ".asc", ".md5", ".sha1"):
                (self.folder / f"syncr-model-1.2.3{suffix}{extra}").write_text("x")

    def files(self):
        return maven_central.files(self.staging, ["syncr-model"], "1.2.3")

    def test_the_bundle_holds_this_version_only(self):
        old = self.folder.parent / "1.2.2"
        old.mkdir()
        (old / "syncr-model-1.2.2.jar").write_text("x")
        (self.folder.parent / "maven-metadata.xml").write_text("x")
        names = zipfile.ZipFile(io.BytesIO(maven_central.bundle(self.staging, self.files()))).namelist()
        self.assertEqual(20, len(names))
        self.assertTrue(all(n.startswith("io/fginc/syncr/syncr-model/1.2.3/syncr-model-1.2.3") for n in names), names)

    def test_an_unsigned_library_is_refused(self):
        (self.folder / "syncr-model-1.2.3.jar.asc").unlink()
        with self.assertRaisesRegex(ValueError, "syncr-model-1.2.3.jar.asc"):
            self.files()

    def test_the_programs_are_not_published(self):
        modules = maven_central.expected_modules()
        self.assertIn("syncr-engine", modules)
        self.assertFalse({"syncr-cli", "syncr-ui", "syncr-relay"} & set(modules))

    def test_the_release_publishes_only_when_asked_to(self):
        release = (ROOT / ".github/workflows/release.yml").read_text(encoding="utf-8")
        job = release.split("\n  libraries:\n", 1)[1]
        self.assertIn("vars.SYNCR_MAVEN_CENTRAL == 'true'", job)
        self.assertIn("environment: maven-central", job)
        self.assertIn("needs: publish", job)

    def serve(self, states):
        calls = []

        class Portal(BaseHTTPRequestHandler):
            def do_POST(self):
                body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
                calls.append((self.path, self.headers["Authorization"], body))
                answer = "id-1" if "/upload" in self.path else json.dumps(states.pop(0))
                self.send_response(201 if "/upload" in self.path else 200)
                self.end_headers()
                self.wfile.write(answer.encode())

            def log_message(self, *args):
                pass

        server = HTTPServer(("127.0.0.1", 0), Portal)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        for patcher in (patch.object(maven_central, "API", f"http://127.0.0.1:{server.server_port}/"),
                        patch.dict(os.environ, MAVEN_CENTRAL_USERNAME="me", MAVEN_CENTRAL_PASSWORD="secret")):
            patcher.start()
            self.addCleanup(patcher.stop)
        return calls

    def test_upload_then_wait_until_published(self):
        calls = self.serve([{"deploymentState": "VALIDATING"}, {"deploymentState": "PUBLISHED"}])
        deployment = maven_central.upload("syncr 1.2.3", b"the bundle")
        maven_central.wait(deployment, pause=0)
        self.assertEqual("id-1", deployment)
        path, authorization, body = calls[0]
        self.assertEqual("/upload?name=syncr+1.2.3&publishingType=AUTOMATIC", path)
        self.assertEqual("Bearer " + base64.b64encode(b"me:secret").decode(), authorization)
        self.assertIn(b"the bundle", body)
        self.assertEqual("/status?id=id-1", calls[1][0])

    def test_a_refusal_gives_its_reason(self):
        self.serve([{"deploymentState": "FAILED", "errors": {"syncr-model": ["Namespace not allowed"]}}])
        with self.assertRaisesRegex(ValueError, "Namespace not allowed"):
            maven_central.wait("id-1", pause=0)


if __name__ == "__main__":
    unittest.main()
