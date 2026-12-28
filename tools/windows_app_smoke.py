#!/usr/bin/env python3
"""Drive the Windows app archive: the icon, the native syncr beside it, and the daemon they share.

The icon cannot be clicked from here, but its window takes the same commands as its menu and carries the text of
its tooltip, so everything behind the menu is exercised. Needs a signed-in desktop session.

Usage: python tools/windows_app_smoke.py [--login] ARCHIVE.zip

--login also registers the login task of this user, runs it, and removes it. It refuses to when one exists.
"""
from __future__ import annotations

import ctypes
from ctypes import wintypes
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import time
import zipfile

import native_notices

FILES = {"Syncr/SyncrTray.exe", "Syncr/syncr.exe", "Syncr/LICENSE.txt", "Syncr/NOTICE.txt",
         "Syncr/THIRD-PARTY-NOTICES.txt"}
PAUSE_ALL, RESUME_ALL, START, STOP, QUIT = 101, 102, 103, 104, 105  # the Command enum of SyncrTray.cpp
WM_COMMAND = 0x0111


def extract(archive: Path, destination: Path) -> Path:
    with zipfile.ZipFile(archive) as bundle:
        names = {name for name in bundle.namelist() if not name.endswith("/")}
        if names != FILES:
            raise ValueError(f"archive must hold exactly {sorted(FILES)}, not {sorted(names)}")
        bundle.extractall(destination)
    native_notices.check(destination / "Syncr", "LICENSE.txt", "NOTICE.txt")
    return destination / "Syncr"


def subsystem(executable: Path) -> int:
    """2 is a windowed program, 3 a console one."""
    data = executable.read_bytes()[:4096]
    header = struct.unpack_from("<I", data, 0x3C)[0]
    if data[header:header + 4] != b"PE\0\0":
        raise ValueError(f"{executable.name} is not a Windows program")
    return struct.unpack_from("<H", data, header + 24 + 68)[0]


def windows(directory: Path) -> list[tuple[int, str, str, bool]]:
    """(handle, class, title, visible) of every top-level window owned by a program in this directory."""
    user, kernel = ctypes.WinDLL("user32"), ctypes.WinDLL("kernel32")
    kernel.OpenProcess.restype = wintypes.HANDLE
    kernel.QueryFullProcessImageNameW.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.LPWSTR, ctypes.POINTER(wintypes.DWORD)]
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    for name in ("GetClassNameW", "GetWindowTextW"):
        getattr(user, name).argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
    user.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    user.IsWindowVisible.argtypes = [wintypes.HWND]
    found: list[tuple[int, str, str, bool]] = []

    @ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    def visit(handle, _):
        pid = wintypes.DWORD()
        user.GetWindowThreadProcessId(handle, ctypes.byref(pid))
        process = kernel.OpenProcess(0x1000, False, pid.value)
        if process:
            path, size = ctypes.create_unicode_buffer(32768), wintypes.DWORD(32768)
            known = kernel.QueryFullProcessImageNameW(process, 0, path, ctypes.byref(size))
            kernel.CloseHandle(process)
            if known and Path(path.value).parent == directory:
                kind, title = ctypes.create_unicode_buffer(256), ctypes.create_unicode_buffer(512)
                user.GetClassNameW(handle, kind, 256)
                user.GetWindowTextW(handle, title, 512)
                found.append((handle, kind.value, title.value, bool(user.IsWindowVisible(handle))))
        return True

    user.EnumWindows(visit, 0)
    return found


class App:
    def __init__(self, directory: Path, config: Path):
        self.directory = directory
        self.config = config
        self.env = {**os.environ, "SYNCR_CONFIG": str(config), "JAVA_HOME": str(directory / "no-java")}

    def syncr(self, *arguments: str, code: int | None = 0) -> str:
        # Through a file: a daemon left behind may hold on to a pipe, and reading it would never end.
        with tempfile.TemporaryFile() as output:
            result = subprocess.run([str(self.directory / "syncr.exe"), *arguments], env=self.env, stdin=subprocess.DEVNULL,
                                    stdout=output, stderr=subprocess.STDOUT, timeout=90)
            output.seek(0)
            said = output.read().decode("utf-8", "replace").strip()
        if code is not None and result.returncode != code:
            raise SystemExit(f"syncr {' '.join(arguments)} ended with {result.returncode}: {said}")
        return said

    def tray(self, *arguments: str) -> subprocess.Popen:
        return subprocess.Popen([str(self.directory / "SyncrTray.exe"), *arguments, "--config", str(self.config)])

    def icons(self) -> list[tuple[int, str]]:
        return [(handle, title) for handle, kind, title, _ in windows(self.directory) if kind.startswith("SyncrTray-")]

    def says(self, words: str, seconds: int = 60) -> int:
        """Waits until the icon says this, and returns its window."""
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            for handle, title in self.icons():
                if title == "Syncr · " + words:
                    return handle
            time.sleep(0.2)
        log = self.config / "daemon.log"
        tail = log.read_text(encoding="utf-8", errors="replace")[-2000:] if log.exists() else "no daemon.log"
        raise SystemExit(f"the icon never said {words!r}: {self.icons()}\n{tail}")

    def press(self, command: int) -> None:
        user = ctypes.WinDLL("user32")
        user.PostMessageW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
        user.PostMessageW(self.icons()[0][0], WM_COMMAND, command, 0)

    def running(self) -> bool:
        return subprocess.run([str(self.directory / "syncr.exe"), "status", "--all"], env=self.env, stdin=subprocess.DEVNULL,
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=60).returncode == 0

    def pid(self) -> str:
        try:
            return (self.config / "daemon.pid").read_text().strip()
        except OSError:
            return ""

    def wait(self, what: str, condition, seconds: int = 60) -> None:
        end = time.monotonic() + seconds
        while not condition():
            if time.monotonic() > end:
                raise SystemExit("timed out: " + what)
            time.sleep(0.3)

    def nothing_on_screen(self) -> None:
        shown = [w for w in windows(self.directory) if w[3]]
        if shown:
            raise SystemExit(f"a window is on screen: {shown}")


def menu(app: App) -> None:
    icon = app.tray("--login")
    app.says("Up to date")
    app.nothing_on_screen()
    if app.tray("--login").wait(20) != 0 or len(app.icons()) != 1:
        raise SystemExit("a second start must leave one icon")
    print("Passed start, one icon, no console window")
    app.press(PAUSE_ALL)
    app.says("Paused")
    app.press(RESUME_ALL)
    app.says("Up to date")
    app.press(STOP)
    app.says("Stopped")
    app.press(START)
    app.says("Up to date")
    # A daemon that closes its folders still owns the socket, and the next one refuses to start meanwhile.
    for _ in range(3):
        before = app.pid()
        app.press(STOP)
        app.press(START)
        app.wait("another daemon after a stop and a start in a row", lambda: app.pid() not in ("", before))
        app.says("Up to date")
    print("Passed pause, resume, stop, start")
    app.press(QUIT)
    if icon.wait(20) != 0 or app.icons():
        raise SystemExit("the icon did not quit")
    if not app.running():
        raise SystemExit("quitting the icon must leave the daemon running")
    app.syncr("daemon", "stop")
    app.wait("the daemon to stop", lambda: not app.running())
    print("Passed quitting the icon alone")


def background(app: App) -> None:
    process = app.tray("--background")
    app.wait("the background daemon", app.running)
    app.nothing_on_screen()
    if app.icons():
        raise SystemExit("--background must show no icon")
    app.syncr("daemon", "stop")
    if process.wait(60) != 0:
        raise SystemExit("a deliberate stop must end with 0, or the login task would start the daemon again")
    print("Passed background start and stop")


def login(app: App) -> None:
    if app.syncr("daemon", "login") != "off":
        raise SystemExit("this user already starts syncr at login; not touching that")
    sid = subprocess.run(["whoami", "/user", "/fo", "csv", "/nh"], check=True, capture_output=True, text=True).stdout.split('"')[3]
    schedule = [str(Path(os.environ["SystemRoot"]) / "System32" / "schtasks.exe")]
    run = [*schedule, "/Run", "/TN", "syncr-" + sid]
    try:
        for mode in ("desktop", "background"):
            if app.syncr("daemon", "login", mode) != mode or app.syncr("daemon", "login") != mode:
                raise SystemExit("the login mode was not kept: " + mode)
            subprocess.run(run, check=True, capture_output=True)
            if mode == "desktop":
                app.says("Up to date")
                app.press(QUIT)
                app.wait("the icon to quit", lambda: not app.icons())
                time.sleep(3)
            app.wait("the daemon", app.running, 1 if mode == "desktop" else 60)
            app.nothing_on_screen()
            app.syncr("daemon", "stop")
            app.wait("the daemon to stop", lambda: not app.running())
    finally:
        app.syncr("daemon", "login", "off", code=None)
    if app.syncr("daemon", "login") != "off":
        raise SystemExit("the login task is still there")
    print("Passed both login modes, and their removal")


def main(argv: list[str]) -> int:
    arguments = [a for a in argv if a != "--login"]
    if len(arguments) != 1 or sys.platform != "win32":
        print(__doc__, file=sys.stderr)
        return 2
    # Short names: under a service account's temp directory the daemon's socket path nears its limit of 106 bytes.
    with tempfile.TemporaryDirectory(prefix="syncr-", ignore_cleanup_errors=True) as temporary:
        base = Path(temporary).resolve()
        directory = extract(Path(arguments[0]), base / "with space é")
        if subsystem(directory / "SyncrTray.exe") != 2 or subsystem(directory / "syncr.exe") != 3:
            raise SystemExit("the icon must be a windowed program and syncr a console one")
        app = App(directory, base / "é")
        version = app.syncr("--version").splitlines()[0]
        if "[native]" not in version:
            raise SystemExit("not the native image: " + version)
        folder, store, passphrase = base / "notes", base / "store", base / "pass"
        folder.mkdir()
        store.mkdir()
        (folder / "hello.txt").write_text("hello", encoding="utf-8")
        passphrase.write_text("disposable passphrase\n", encoding="utf-8")
        app.syncr("init", str(folder), "--backend", "filesystem", "--location", str(store), "--passphrase-file", str(passphrase))
        try:
            menu(app)
            background(app)
            if "--login" in argv:
                login(app)
        finally:
            for handle, _ in app.icons():
                app.press(QUIT)
            app.syncr("daemon", "stop", code=None)
        print(f"{version}: Windows app ok")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
