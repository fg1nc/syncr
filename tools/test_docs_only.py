import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from docs_only import docs_only


class DocsOnlyTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(os.chdir, Path.cwd())
        os.chdir(tmp.name)
        self.git("init", "-q")
        self.base = self.commit({"Source.java": "code"})

    def git(self, *args):
        return subprocess.check_output(
            ["git", "-c", "user.name=CI", "-c", "user.email=ci@example.org", *args], text=True
        ).strip()

    def commit(self, files):
        for path, text in files.items():
            Path(path).parent.mkdir(parents=True, exist_ok=True)
            Path(path).write_text(text, encoding="utf-8")
        self.git("add", ".")
        self.git("commit", "-qm", "test", "--allow-empty")
        return self.git("rev-parse", "HEAD")

    def test_root_documents_and_markdown_under_docs(self):
        self.commit({"README.md": "a", "ROADMAP.md": "b", "CONTRIBUTING.md": "c", "CLAUDE.md": "d",
                     "docs/two words.md": "e", "docs/probes/SYN-001.md": "f"})
        self.assertTrue(docs_only(self.base))

    def test_one_other_file_is_enough_for_the_full_build(self):
        for path in ("Source.java", "docs/backlog.json", "docs/run.sh", "syncr-cli/README.md", "notes.txt",
                     "syncr-engine/src/test/resources/qr/a.txt", ".github/workflows/build.yml"):
            with self.subTest(path=path):
                base = self.git("rev-parse", "HEAD")
                self.commit({path: "changed", "README.md": path})
                self.assertFalse(docs_only(base))

    def test_source_moved_into_docs(self):
        Path("docs").mkdir()
        Path("Source.java").rename("docs/source.md")
        self.commit({})
        self.assertFalse(docs_only(self.base))

    def test_empty_change_and_unknown_base(self):
        self.commit({})
        self.assertFalse(docs_only(self.base))
        self.commit({"README.md": "changed"})
        self.assertFalse(docs_only(self.base), "not the first parent")
        self.assertFalse(docs_only(""))

    def test_first_parent_of_a_merge(self):
        self.git("checkout", "-q", "-b", "topic")
        self.commit({"docs/guide.md": "guide"})
        self.git("checkout", "-q", "-")
        base = self.commit({"Source.java": "main moved on"})
        self.git("merge", "-q", "--no-ff", "-m", "merge", "topic")
        self.assertTrue(docs_only(base))
