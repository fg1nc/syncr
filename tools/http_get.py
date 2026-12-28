#!/usr/bin/env python3
"""Print one HTTP response body, or fail.

The relay's health and metrics endpoints are the only HTTP this repository's smoke
scripts read, and a self-hosted runner is not guaranteed to carry curl. Python is
already what every step here uses.

    python3 tools/http_get.py http://127.0.0.1:8444/metrics
"""
import sys
import urllib.error
import urllib.request


def main(argv):
    if len(argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    try:
        with urllib.request.urlopen(argv[1], timeout=10) as response:
            sys.stdout.write(response.read().decode("utf-8", "replace"))
        return 0
    except (urllib.error.URLError, OSError, ValueError) as error:
        print(f"{argv[1]}: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
