"""Record OS evidence without host names, account names or local paths."""
import os
import platform


def version():
    system = platform.system()
    if system == "Darwin":
        return "macOS " + platform.mac_ver()[0]
    if system == "Windows":
        return "Windows " + platform.win32_ver()[1]
    return platform.freedesktop_os_release()["PRETTY_NAME"] + " " + platform.release()


if __name__ == "__main__":
    line = f"{version()} ({platform.machine()}) at {os.environ['GITHUB_SHA']}"
    print(line)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        print(line, file=summary)
