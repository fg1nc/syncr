"""Exercise installer failure boundaries and service definitions without real services."""
import os
from pathlib import Path
import plistlib
import re
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
WINDOWS = os.name == "nt"


class DistributionInstallerTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="syncr installers ")
        self.addCleanup(self.temporary.cleanup)
        self.base = Path(self.temporary.name)
        self.home = self.base / "installed with spaces"
        self.config = self.base / "external config"
        self.config.mkdir()
        (self.config / "roots.properties").write_text("preserve registered roots\n")
        self.env = os.environ.copy()
        self.env["SYNCR_CONFIG"] = str(self.config)
        self.env["HOME"] = str(self.base / "isolated user")
        self.env["XDG_DATA_HOME"] = str(self.base / "isolated data")
        self.env["XDG_CONFIG_HOME"] = str(self.base / "isolated xdg")
        self.powershell = shutil.which("powershell.exe") if WINDOWS else None

    def release(self, version, *, broken=False):
        package = self.base / ("release " + version.replace("/", "_"))
        package.mkdir()
        for script in (ROOT / "packaging").iterdir():
            if script.is_file():
                shutil.copy(script, package / script.name)
        (package / "VERSION").write_text(version + "\n")
        (package / "bin").mkdir()
        (package / "runtime" / "bin").mkdir(parents=True)
        if WINDOWS:
            launcher = package / "bin" / "syncr.bat"
            launcher.write_text('@echo off\nif "%1"=="status" (\n'
                                '  if exist "%SYNCR_CONFIG%\\running" exit /b 0\n'
                                '  echo no daemon is running 1>&2\n'
                                '  exit /b 1\n)\n'
                                'if "%1"=="--version" (\n'
                                '  echo syncr test fixture\n'
                                f'  exit /b {1 if broken else 0}\n)\nexit /b 0\n')
            (package / "runtime" / "bin" / "java.exe").touch()
        else:
            launcher = package / "bin" / "syncr"
            launcher.write_text('#!/bin/sh\ncase "$1" in\n'
                                'status) test -e "$SYNCR_CONFIG/running" ;;\n'
                                f'--version) echo syncr-test-fixture; exit {1 if broken else 0} ;;\n'
                                '*) printf "%s\\n" "$@" ;;\nesac\n')
            launcher.chmod(0o700)
            java = package / "runtime" / "bin" / "java"
            java.write_text("#!/bin/sh\nexit 0\n")
            java.chmod(0o700)
        return package

    def command(self, script, *arguments, env=None):
        command = ([self.powershell, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", script]
                   if WINDOWS else ["sh", script])
        return subprocess.run([str(item) for item in [*command, *arguments]], env=env or self.env,
                              text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=30)

    def install(self, package, rollback=None):
        arguments = ["-HomeDirectory" if WINDOWS else "--home", self.home]
        if rollback:
            arguments.extend(["-Rollback" if WINDOWS else "--rollback", rollback])
        return self.command(package / ("install.ps1" if WINDOWS else "install.sh"), *arguments)

    def assert_success(self, result):
        self.assertEqual(0, result.returncode, result.stdout)

    def test_updates_and_rollback_keep_immutable_versions_and_external_data(self):
        old, new = self.release("0.1.0"), self.release("0.2.0")
        self.assert_success(self.install(old))
        installed_old = self.home / "versions" / "0.1.0" / "VERSION"
        before = installed_old.read_bytes()
        self.assert_success(self.install(new))
        self.assertEqual("0.2.0", (self.home / "current-version").read_text().strip())
        self.assertEqual("0.1.0", (self.home / "previous-version").read_text().strip())
        self.assertEqual(before, installed_old.read_bytes())
        self.assertEqual("preserve registered roots\n", (self.config / "roots.properties").read_text())
        self.assert_success(self.install(new, rollback="0.1.0"))
        self.assertEqual("0.1.0", (self.home / "current-version").read_text().strip())

    def test_failed_runtime_keeps_current_version_and_removes_staging(self):
        self.assert_success(self.install(self.release("0.1.0")))
        result = self.install(self.release("0.2.0", broken=True))
        self.assertNotEqual(0, result.returncode)
        self.assertIn("validation failed", result.stdout.lower())
        self.assertEqual("0.1.0", (self.home / "current-version").read_text().strip())
        self.assertEqual(["0.1.0"], sorted(path.name for path in (self.home / "versions").iterdir()))
        self.assertFalse((self.home / ".install-lock").exists())

    def test_live_daemon_refuses_activation(self):
        self.assert_success(self.install(self.release("0.1.0")))
        (self.config / "running").touch()
        result = self.install(self.release("0.2.0"))
        self.assertNotEqual(0, result.returncode)
        self.assertIn("daemon is running", result.stdout.lower())
        self.assertFalse((self.home / "versions" / "0.2.0").exists())

    def test_service_config_is_used_to_detect_running_daemon(self):
        self.assert_success(self.install(self.release("0.1.0")))
        (self.home / "service").mkdir()
        (self.home / "service" / "config-directory").write_text(str(self.config) + "\n")
        (self.config / "running").touch()
        del self.env["SYNCR_CONFIG"]
        result = self.install(self.release("0.2.0"))
        self.assertNotEqual(0, result.returncode)
        self.assertIn("daemon is running", result.stdout.lower())

    def test_shell_override_does_not_hide_a_running_login_service(self):
        self.assert_success(self.install(self.release("0.1.0")))
        (self.home / "service").mkdir()
        (self.home / "service" / "config-directory").write_text(str(self.config) + "\n")
        (self.config / "running").touch()
        self.env["SYNCR_CONFIG"] = str(self.base / "other profile")
        result = self.install(self.release("0.2.0"))
        self.assertNotEqual(0, result.returncode)
        self.assertIn("daemon is running", result.stdout.lower())
        self.assertEqual("0.1.0", (self.home / "current-version").read_text().strip())

    @unittest.skipIf(WINDOWS, "Unix launcher")
    def test_default_command_survives_upgrade_and_preserves_a_replacement(self):
        home = Path(self.env["HOME"])
        self.home = home / ".local/share/syncr"
        bin_dir = home / ".local/bin"
        self.env["PATH"] = str(bin_dir) + ":/usr/bin:/bin"
        self.assert_success(self.install(self.release("0.1.0")))
        launcher = bin_dir / "syncr"
        self.assertTrue(os.access(launcher, os.X_OK))
        self.assert_success(self.install(self.release("0.2.0")))
        result = subprocess.run(["syncr", "history", "name with spaces"], env=self.env,
                                text=True, capture_output=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["history", "name with spaces"], result.stdout.splitlines())
        launcher.write_text("#!/bin/sh\nexit 42\n")
        self.assert_success(self.install(self.release("0.3.0")))
        self.assertEqual("#!/bin/sh\nexit 42\n", launcher.read_text())

    @unittest.skipIf(WINDOWS, "Unix launcher")
    def test_old_global_status_is_used_when_all_is_unsupported(self):
        package = self.release("0.1.0")
        launcher = package / "bin/syncr"
        launcher.write_text(launcher.read_text().replace('status) test', 'status) [ "$2" != --all ] || exit 2; test'))
        self.assert_success(self.install(package))
        (self.config / "running").touch()
        result = self.install(self.release("0.2.0"))
        self.assertNotEqual(0, result.returncode)
        self.assertIn("daemon is running", result.stdout.lower())

    def test_existing_versions_cannot_be_overwritten(self):
        package = self.release("0.1.0")
        self.assert_success(self.install(package))
        result = self.install(package)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("immutable", result.stdout.lower())
        self.assertFalse((self.home / ".install-lock").exists())

    def test_invalid_version_and_existing_lock_are_rejected(self):
        result = self.install(self.release("../escape"))
        self.assertNotEqual(0, result.returncode)
        self.assertIn("invalid release version", result.stdout.lower())
        (self.home / ".install-lock").mkdir()
        result = self.install(self.release("0.1.0"))
        self.assertNotEqual(0, result.returncode)
        self.assertIn("another installation", result.stdout.lower())
        self.assertTrue((self.home / ".install-lock").is_dir())

    @unittest.skipIf(WINDOWS, "Unix manifest formats")
    def test_service_manifests_quote_paths_and_run_without_secret_arguments(self):
        self.home = self.base / 'install "quotes" $cash %percent & apostrophe\''
        self.assert_success(self.install(self.release("0.1.0")))
        helper = self.home / "service.sh"
        self.assert_success(self.command(helper, "render", "--platform", "linux", "--config", self.config))
        unit = (self.home / "service" / "syncr.service").read_text()
        self.assertIn('\\"quotes\\" $$cash %%percent', unit)
        self.assertIn('" run\n', unit)
        self.assertNotIn("passphrase", unit)
        self.assert_success(self.command(helper, "render", "--platform", "macos", "--config", self.config))
        plist = plistlib.loads((self.home / "service" / "io.fginc.syncr.plist").read_bytes())
        self.assertEqual([str(helper), "run"], plist["ProgramArguments"])
        self.assertEqual({"SuccessfulExit": False}, plist["KeepAlive"])
        self.assert_success(self.command(helper, "run"))
        self.assertEqual(["daemon", "run", "--no-prompt"], (self.home / "logs" / "daemon.log").read_text().splitlines())

    @unittest.skipIf(WINDOWS, "Unix service-manager interception")
    def test_linux_service_actions_use_only_user_manager(self):
        self.assert_success(self.install(self.release("0.1.0")))
        fake_bin = self.base / "fake commands"
        fake_bin.mkdir()
        calls = self.base / "service calls"
        for name, body in {
            "uname": "printf 'Linux\\n'",
            "systemctl": 'printf "%s\\n" "$*" >> "$SYNCR_TEST_CALLS"',
        }.items():
            executable = fake_bin / name
            executable.write_text("#!/bin/sh\n" + body + "\n")
            executable.chmod(0o700)
        self.env["PATH"] = str(fake_bin) + os.pathsep + self.env.get("PATH", "")
        self.env["SYNCR_TEST_CALLS"] = str(calls)
        for action in ("install", "start", "stop", "uninstall"):
            self.assert_success(self.command(self.home / "service.sh", action))
        self.assertEqual([
            "--user daemon-reload", "--user enable syncr.service", "--user start syncr.service",
            "--user stop syncr.service", "--user disable --now syncr.service", "--user daemon-reload",
        ], calls.read_text().splitlines())
        self.assertFalse((Path(self.env["XDG_CONFIG_HOME"]) / "systemd/user/syncr.service").exists())
        self.assertTrue((self.home / "current-version").exists())

    @unittest.skipIf(WINDOWS, "Unix desktop login")
    def test_login_modes_do_not_start_or_stop_the_current_session(self):
        self.assert_success(self.install(self.release("0.1.0")))
        fake_bin = self.base / "commands"
        fake_bin.mkdir()
        self.env["PATH"] = str(fake_bin) + os.pathsep + self.env.get("PATH", "")
        self.env["CHECK"] = str(self.base / "enabled")
        for name, body in {
            "uname": "echo Linux",
            "systemctl": """case "$*" in
                "--user enable syncr.service") touch "$CHECK" ;;
                "--user disable syncr.service") rm -f "$CHECK" ;;
                "--user is-enabled --quiet syncr.service") test -f "$CHECK" ;;
                "--user daemon-reload") exit 0 ;;
                *) exit 99 ;;
                esac""",
        }.items():
            program = fake_bin / name
            program.write_text("#!/bin/sh\n" + body + "\n")
            program.chmod(0o700)
        helper = self.home / "service.sh"
        icon = Path(self.env["XDG_CONFIG_HOME"]) / "autostart/io.fginc.syncr.desktop"
        for mode in ("desktop", "background", "off"):
            self.assert_success(self.command(helper, "login-" + mode))
            self.assertEqual(self.command(helper, "login-status").stdout.strip(), mode)
            self.assertEqual(icon.exists(), mode == "desktop")
            if icon.exists():
                self.assertIn('Exec="' + str(helper) + '" tray', icon.read_text())

    @unittest.skipIf(WINDOWS, "macOS service-manager interception")
    def test_macos_service_actions_use_only_login_domain(self):
        self.assert_success(self.install(self.release("0.1.0")))
        fake_bin = self.base / "fake commands"
        fake_bin.mkdir()
        calls = self.base / "service calls"
        for name, body in {
            "uname": "printf 'Darwin\\n'", "id": "printf '12345\\n'",
            "launchctl": 'printf "%s\\n" "$*" >> "$SYNCR_TEST_CALLS"\n[ "$1" != print ]',
        }.items():
            executable = fake_bin / name
            executable.write_text("#!/bin/sh\n" + body + "\n")
            executable.chmod(0o700)
        self.env["PATH"] = str(fake_bin) + os.pathsep + self.env.get("PATH", "")
        self.env["SYNCR_TEST_CALLS"] = str(calls)
        for action in ("install", "start", "stop", "uninstall"):
            self.assert_success(self.command(self.home / "service.sh", action))
        commands = calls.read_text().splitlines()
        self.assertEqual("enable gui/12345/io.fginc.syncr", commands[0])
        self.assertTrue(any(line.startswith("bootstrap gui/12345 ") for line in commands))
        self.assertFalse((Path(self.env["HOME"]) / "Library/LaunchAgents/io.fginc.syncr.plist").exists())

    @unittest.skipUnless(WINDOWS, "Windows scheduled-task format")
    def test_windows_task_uses_interactive_user_and_no_credentials(self):
        self.assert_success(self.install(self.release("0.1.0")))
        result = self.command(self.home / "service.ps1", "render", "-ConfigDirectory", self.config)
        self.assert_success(result)
        task = ET.parse(self.home / "service" / "syncr-task.xml")
        ns = {"t": "http://schemas.microsoft.com/windows/2004/02/mit/task"}
        self.assertEqual("InteractiveToken", task.findtext(".//t:LogonType", namespaces=ns))
        self.assertEqual("LeastPrivilege", task.findtext(".//t:RunLevel", namespaces=ns))
        self.assertEqual("PT0S", task.findtext(".//t:ExecutionTimeLimit", namespaces=ns))
        args = task.findtext(".//t:Arguments", namespaces=ns)
        script_argument = re.search(r' -File "([^"]+)" run$', args)
        self.assertIsNotNone(script_argument, args)
        # PowerShell expands an 8.3 TEMP prefix such as RUNNER~1 to its long
        # profile name. Both spellings must identify the installed helper.
        self.assertTrue(Path(script_argument.group(1)).samefile(self.home / "service.ps1"))
        self.assertNotIn("passphrase", args)
        result = self.command(self.home / "service.ps1", "render", "-ConfigDirectory", self.config, "-WithTray")
        self.assert_success(result)
        desktop = ET.parse(self.home / "service" / "syncr-task.xml")
        self.assertEqual(args + " -WithTray", desktop.findtext(".//t:Arguments", namespaces=ns))

    @unittest.skipUnless(WINDOWS, "Windows scheduled-task login choices")
    def test_windows_login_modes_only_change_future_logins(self):
        self.assert_success(self.install(self.release("0.1.0")))
        self.env["SYNCR_TEST_HELPER"] = str(self.home / "service.ps1")
        script = r'''
$ErrorActionPreference = 'Stop'
$global:registration = $null
function Register-ScheduledTask {
    param($TaskName, $Xml, [switch]$Force)
    $arguments = ([xml]$Xml).Task.Actions.Exec.Arguments
    if ($arguments -notmatch ' -File ".+service.ps1" run( -WithTray)?$') { throw $arguments }
    $saved = Join-Path (Split-Path $env:SYNCR_TEST_HELPER) 'service\syncr-task.xml'
    if ($Xml -ne [IO.File]::ReadAllText($saved)) { throw 'Saved task disagrees with registered task' }
    $global:registration = @{ State = 'Ready'; Actions = @{ Arguments = $arguments } }
}
function Get-ScheduledTask { param($TaskName, $ErrorAction) $global:registration }
function Unregister-ScheduledTask { param($TaskName, [bool]$Confirm) $global:registration = $null }
function Start-ScheduledTask { throw 'Started the task unexpectedly' }
function Stop-ScheduledTask { throw 'Stopped the task unexpectedly' }
function Start-Process { throw 'Started an icon unexpectedly' }
foreach ($mode in @('desktop', 'background', 'off')) {
    $result = & $env:SYNCR_TEST_HELPER ('login-' + $mode)
    if ($result -ne $mode) { throw "Setting $mode returned $result" }
    $read = & $env:SYNCR_TEST_HELPER login-status
    if ($read -ne $mode) { throw "Expected $mode but got $read" }
}
'''
        result = subprocess.run([self.powershell, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                                 "-Command", script], env=self.env, text=True,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=45)
        self.assert_success(result)

    @unittest.skipUnless(WINDOWS, "Windows scheduled-task interception")
    def test_windows_service_actions_are_scoped_to_current_user(self):
        self.assert_success(self.install(self.release("0.1.0")))
        calls = self.base / "service calls"
        self.env["SYNCR_TEST_CALLS"] = str(calls)
        self.env["SYNCR_TEST_HELPER"] = str(self.home / "service.ps1")
        # Functions in the calling scope intercept the real scheduled-task cmdlets.
        script = r'''
$ErrorActionPreference = 'Stop'
function Register-ScheduledTask {
    param($TaskName, $Xml, [switch]$Force)
    if (([xml]$Xml).Task.Actions.Exec.Arguments -notmatch ' run -WithTray$') { throw 'Missing icon' }
    Add-Content -LiteralPath $env:SYNCR_TEST_CALLS -Value ("register " + $TaskName)
}
function Start-ScheduledTask {
    param($TaskName)
    Add-Content -LiteralPath $env:SYNCR_TEST_CALLS -Value ("start " + $TaskName)
}
function Unregister-ScheduledTask {
    param($TaskName, [bool]$Confirm)
    if ($Confirm) { throw 'Unexpected confirmation request' }
    Add-Content -LiteralPath $env:SYNCR_TEST_CALLS -Value ("unregister " + $TaskName)
}
& $env:SYNCR_TEST_HELPER install -WithTray -ConfigDirectory $env:SYNCR_CONFIG
foreach ($action in @('start', 'stop', 'uninstall')) {
    & $env:SYNCR_TEST_HELPER $action -ConfigDirectory $env:SYNCR_CONFIG
}
'''
        result = subprocess.run([self.powershell, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                                 "-Command", script], env=self.env, text=True,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=45)
        self.assert_success(result)
        commands = calls.read_text().splitlines()
        self.assertEqual(3, len(commands))
        task = commands[0].split(" ", 1)[1]
        self.assertTrue(task.startswith("syncr-S-1-"))
        self.assertEqual(["register " + task, "start " + task, "unregister " + task], commands)


if __name__ == "__main__":
    unittest.main()
