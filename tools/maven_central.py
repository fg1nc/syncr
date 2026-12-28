"""Send the libraries staged by `./gradlew stageLibraries` to Maven Central and wait for them.

    python3 tools/maven_central.py --check     # only check that build/maven is complete and signed
    python3 tools/maven_central.py             # check, upload, wait until they are published

The upload needs a user token from https://central.sonatype.com/account in MAVEN_CENTRAL_USERNAME
and MAVEN_CENTRAL_PASSWORD. A published version can never be changed or removed.
"""
import argparse
import base64
import io
import json
import os
from pathlib import Path
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile

import version

ROOT = Path(__file__).resolve().parents[1]
STAGING = ROOT / "build" / "maven"
GROUP = Path("io/fginc/syncr")
API = "https://central.sonatype.com/api/v1/publisher/"
SUFFIXES = (".pom", ".module", ".jar", "-sources.jar", "-javadoc.jar")


def expected_modules(root=ROOT):
    """The modules whose build file applies the publishing convention."""
    return sorted(path.parent.name for path in root.glob("syncr-*/build.gradle.kts")
                  if 'id("syncr.library")' in path.read_text(encoding="utf-8"))


def files(staging, modules, release):
    """Every file to send, or an error naming what is missing."""
    found, missing = [], []
    for module in modules:
        folder = staging / GROUP / module / release
        for suffix in SUFFIXES:
            name = f"{module}-{release}{suffix}"
            for part in (name, name + ".asc", name + ".md5", name + ".sha1"):
                (found if (folder / part).is_file() else missing).append(folder / part)
    if missing:
        names = ", ".join(path.name for path in missing[:5])
        raise ValueError(f"{len(missing)} files are missing from {staging}, among them {names}. "
                         "Run ./gradlew stageLibraries with a signing key")
    return found


def bundle(staging, paths):
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w", zipfile.ZIP_DEFLATED) as archive:
        for path in paths:
            archive.write(path, path.relative_to(staging).as_posix())
    return data.getvalue()


def post(path, query, body=b"", content_type="application/octet-stream"):
    login = f"{os.environ['MAVEN_CENTRAL_USERNAME']}:{os.environ['MAVEN_CENTRAL_PASSWORD']}"
    request = urllib.request.Request(API + path + "?" + urllib.parse.urlencode(query), data=body, method="POST", headers={
        "Authorization": "Bearer " + base64.b64encode(login.encode()).decode(), "Content-Type": content_type})
    try:
        with urllib.request.urlopen(request, timeout=300) as response:
            return response.read().decode()
    except urllib.error.HTTPError as error:
        raise ValueError(f"Maven Central answered {error.code}: {error.read().decode(errors='replace')[:500]}") from None


def upload(name, archive):
    boundary = uuid.uuid4().hex
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="bundle"; filename="bundle.zip"\r\n'
            "Content-Type: application/octet-stream\r\n\r\n").encode() + archive + f"\r\n--{boundary}--\r\n".encode()
    return post("upload", {"name": name, "publishingType": "AUTOMATIC"}, body,
                f"multipart/form-data; boundary={boundary}").strip()


def wait(deployment, attempts=120, pause=15):
    state = "PENDING"
    for _ in range(attempts):
        status = json.loads(post("status", {"id": deployment}))
        state = status["deploymentState"]
        if state == "PUBLISHED":
            return
        if state == "FAILED":
            raise ValueError("Maven Central refused the libraries: " + json.dumps(status.get("errors"), indent=2))
        time.sleep(pause)
    raise ValueError(f"Still {state}. Follow deployment {deployment} on https://central.sonatype.com/publishing")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="do not upload anything")
    args = parser.parse_args()
    release = version.read()
    modules = expected_modules()
    paths = files(STAGING, modules, release)
    print(f"{len(modules)} libraries at {release}, {len(paths)} files", flush=True)
    if args.check:
        return
    deployment = upload(f"syncr {release}", bundle(STAGING, paths))
    print(f"Uploaded as {deployment}. Waiting for Maven Central.", flush=True)
    wait(deployment)
    print(f"Published https://central.sonatype.com/artifact/io.fginc.syncr/syncr-engine/{release}")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError) as error:
        sys.exit(f"Missing {error}" if isinstance(error, KeyError) else str(error))
