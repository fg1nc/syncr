"""Transactional publication using disposable outputs and no real signing identity."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import zipfile

SOURCE = Path(__file__).resolve().parents[1] / "windows/SyncrTray"
POWERSHELL = ["powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass"]

# Only the disposable copy has doubles. The packaging script, ZIP reader, hashing, promotion and
# rollback are unmodified. Keep the tests independent of the Visual Studio and certificate stores.
DOUBLES = r"""
function Confirm-SigningIdentity($thumbprint) {}
function Build-Tray($objects, $app, $numbers, $Version) {
    if ($env:BREAK_BUILD -eq 'compile') { throw 'compile fixture failed' }
    [IO.File]::WriteAllText((Join-Path $app 'SyncrTray.exe'), $env:FIXTURE_GENERATION)
    [IO.File]::WriteAllText((Join-Path $objects 'signtool.txt'), (Join-Path $PSScriptRoot 'tool.cmd'))
}
if ($env:BREAK_BUILD -eq 'archive') {
    function Write-AppArchive($archive, $stage) {
        [IO.File]::WriteAllText($archive, 'partial download')
        throw 'archive fixture failed'
    }
}
"""

# The CLI stub runs after extraction too, so checking the version tests the previous installation.
MAKE_CLI = r"""
$ErrorActionPreference = 'Stop'
Add-Type -OutputType ConsoleApplication -OutputAssembly $env:FIXTURE_CLI -TypeDefinition @'
using System;
public class Fixture {
    public static void Main(string[] args) {
        if (args.Length != 1 || args[0] != "--version") Environment.Exit(2);
        Console.WriteLine("syncr 1.0.0 [native]");
        if (Environment.GetEnvironmentVariable("BREAK_BUILD") == "version") Environment.Exit(1);
    }
}
'@
"""


@unittest.skipUnless(os.name == "nt", "Windows PowerShell and tar.exe")
class WindowsPublicationTest(unittest.TestCase):
    def test_build_replacement_and_rollback(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            source = root / "windows/SyncrTray"
            source.mkdir(parents=True)
            out = root / "local builds"
            archive = out / "syncr-1.0.0-windows-x86_64-app.zip"
            checksum = archive.with_suffix(".zip.sha256")
            cli = root / "fixture.exe"
            notices = root / "notices.txt"
            notices.write_text("notices", encoding="ascii")
            for name in ("LICENSE", "NOTICE"):
                (root / name).write_text(name, encoding="ascii")
            shutil.copyfile(SOURCE / "build-app.ps1", source / "build-app.ps1")
            (source / "build-tools.ps1").write_text(
                (SOURCE / "build-tools.ps1").read_text(encoding="ascii") + DOUBLES, encoding="ascii")
            (source / "tool.cmd").write_text(
                '@echo off\n'
                'if "%1"=="sign" if "%BREAK_BUILD%"=="sign" exit /b 2\n'
                'if "%1"=="verify" if "%BREAK_BUILD%"=="timestamp" exit /b 1\n'
                'exit /b 0\n', encoding="ascii")
            (root / "make-cli.ps1").write_text(MAKE_CLI, encoding="ascii")
            subprocess.run([*POWERSHELL, "-File", root / "make-cli.ps1"], check=True,
                           env=dict(os.environ, FIXTURE_CLI=str(cli)))

            def build(generation, fail=""):
                return subprocess.run(
                    [*POWERSHELL, "-File", source / "build-app.ps1", "-Cli", cli, "-Notices", notices, "-Version", "1.0.0",
                     "-OutDir", out], capture_output=True, timeout=60,
                    env=dict(os.environ, FIXTURE_GENERATION=generation, BREAK_BUILD=fail,
                             SYNCR_WINDOWS_CERT_THUMBPRINT="0" * 40,
                             SYNCR_WINDOWS_TIMESTAMP_URL="https://invalid.invalid/fixture"))

            def snapshot():
                return {path.relative_to(out): path.read_bytes() for path in out.rglob("*") if path.is_file()}

            def verify(generation):
                self.assertEqual((out / "Syncr/SyncrTray.exe").read_text(encoding="ascii"), generation)
                self.assertEqual(checksum.read_bytes(),
                                 f"{hashlib.sha256(archive.read_bytes()).hexdigest()}  {archive.name}\n".encode())
                with zipfile.ZipFile(archive) as release:
                    self.assertIsNone(release.testzip())
                    self.assertEqual(b"notices", release.read("Syncr/THIRD-PARTY-NOTICES.txt"))
                    for file in (out / "Syncr").iterdir():
                        self.assertEqual(file.read_bytes(), release.read(f"Syncr/{file.name}"))
                self.assertEqual(subprocess.check_output([out / "Syncr/syncr.exe", "--version"]).strip(),
                                 b"syncr 1.0.0 [native]")
                self.assertFalse(list(out.glob(".stage-*")))
                self.assertFalse((out / ".syncr-build.lock").exists())

            failed = build("first", "compile")
            self.assertNotEqual(failed.returncode, 0)
            self.assertEqual(list(out.iterdir()), [])
            first = build("first")
            self.assertEqual(first.returncode, 0, first.stderr)
            verify("first")
            (out / "unrelated.txt").write_bytes(b"keep")
            original = snapshot()
            for step, expected in [("compile", b"compile fixture failed"), ("sign", b"Signing syncr.exe failed"),
                                   ("timestamp", b"Invalid or missing timestamped signature"),
                                   ("version", b"Expected syncr 1.0.0"), ("archive", b"archive fixture failed")]:
                with self.subTest(step=step):
                    failed = build("second", step)
                    self.assertNotEqual(failed.returncode, 0)
                    self.assertIn(expected, failed.stderr)
                    self.assertEqual(snapshot(), original)
                    verify("first")
            # Windows denies renaming an open file. These failures occur after publishing one and
            # two replacements respectively and must restore the matching previous set.
            for locked in (archive, checksum):
                with self.subTest(locked=locked.name):
                    with locked.open("rb"):
                        failed = build("second")
                    self.assertNotEqual(failed.returncode, 0)
                    self.assertEqual(snapshot(), original)
                    verify("first")
            second = build("second")
            self.assertEqual(second.returncode, 0, second.stderr)
            verify("second")
            self.assertNotEqual(archive.read_bytes(), original[archive.relative_to(out)])
            self.assertEqual((out / "unrelated.txt").read_bytes(), b"keep")
