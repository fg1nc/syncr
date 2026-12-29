#!/bin/bash
# Build Syncr.app, with the native syncr inside it.
#
# SwiftPM produces a bare executable; a menu bar app needs a bundle so macOS
# reads LSUIElement and keeps it out of the Dock. Assembling that by hand is
# what this does, because the repository builds with Command Line Tools and
# has no Xcode project to keep in step.
#
#   ./build-app.sh                 release, with the native syncr bundled
#   ./build-app.sh debug           debug build
#   ./build-app.sh release --no-cli   skip the native image (much faster)
#   ./build-app.sh release --archive  also write the release zip and checksum
#   ./build-app.sh release --archive --notarize   and send it to Apple
#
# Bundling needs a GraalVM JDK matching the project's Java version, with
# native-image on it. Without one, pass --no-cli: the app then falls back to a
# syncr already installed on the machine, which is enough to develop against.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
configuration=release
bundle_cli=1
archive=0
notarize=0
prebuilt=0
ad_hoc=0
require_id=0
for arg in "$@"; do
    case "$arg" in
        release|debug) configuration="$arg" ;;
        --prebuilt-cli) prebuilt=1 ;;
        --ad-hoc) ad_hoc=1 ;;
        --no-cli) bundle_cli=0 ;;
        --archive) archive=1 ;;
        --require-developer-id) require_id=1 ;;
        --notarize) notarize=1; require_id=1 ;;
        *) echo "error: unknown argument $arg" >&2; exit 2 ;;
    esac
done
if (( notarize && !archive )); then
    echo "error: --notarize requires --archive" >&2
    exit 2
fi
if (( ad_hoc && require_id )); then
    echo "error: --ad-hoc cannot provide a Developer ID" >&2
    exit 2
fi
if (( notarize )) && [ -z "${SYNCR_NOTARY_PROFILE:-}" ]; then
    echo "error: --notarize requires SYNCR_NOTARY_PROFILE" >&2
    exit 2
fi
if (( archive && !bundle_cli )); then
    echo "error: --archive requires the bundled CLI" >&2
    exit 2
fi
target="$here/build/Syncr.app"

echo "building the app ($configuration)…"
swift build --package-path "$here" -c "$configuration"
binary="$(swift build --package-path "$here" -c "$configuration" --show-bin-path)/SyncrMenuBar"

native=""
if [ "$bundle_cli" = 1 ]; then
    if [ "$prebuilt" = 0 ]; then
        echo "building the native syncr (slow; --no-cli skips it)…"
        (cd "$repo" && ./gradlew :syncr-cli:nativeCompile --console=plain -q)
    fi
    native="$repo/syncr-cli/build/native/nativeCompile/syncrn"
    if [ ! -x "$native" ]; then
        echo "error: expected the native image at $native" >&2
        exit 1
    fi
    # nativeCompile writes the licenses of what the image contains.
    notices="$repo/syncr-cli/build/native/THIRD-PARTY-NOTICES.txt"
    if [ ! -s "$notices" ]; then
        echo "error: expected the third-party notices at $notices" >&2
        exit 1
    fi
fi

# A developer may already be running the last successful build from this path.
# Leave it intact until the new bundle, signature and optional archive are ready.
mkdir -p "$here/build"
staging="$(mktemp -d "$here/build/.stage.XXXXXXXX")"
trap 'rm -rf "$staging"' EXIT
app="$staging/Syncr.app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp "$binary" "$app/Contents/MacOS/SyncrMenuBar"
cp "$here/Info.plist" "$app/Contents/Info.plist"
cp "$here/Resources/"* "$app/Contents/Resources/"
cp "$repo/LICENSE" "$app/Contents/Resources/LICENSE.txt"
cp "$repo/NOTICE" "$app/Contents/Resources/NOTICE.txt"
version="${SYNCR_APP_VERSION:-$(python3 "$repo/tools/version.py")}"
plutil -replace CFBundleShortVersionString -string "$version" "$app/Contents/Info.plist"

if [ -n "$native" ]; then
    # Named `syncr` inside the bundle: it is the command, and the image name
    # syncrn only distinguishes it from the JVM launcher on a PATH.
    cp "$native" "$app/Contents/MacOS/syncr"
    chmod +x "$app/Contents/MacOS/syncr"
    cp "$notices" "$app/Contents/Resources/THIRD-PARTY-NOTICES.txt"
    bundled=$("$app/Contents/MacOS/syncr" --version | head -1)
    if [ "$bundled" != "syncr $version [native]" ]; then
        echo "error: expected syncr $version [native], got $bundled" >&2
        exit 1
    fi
    echo "bundled $bundled"
else
    echo "note: no syncr bundled; the app will use one already on this machine"
fi

# Sign nested code first. Never downgrade a failed Developer ID signature.
identity="${SYNCR_SIGN_IDENTITY:-}"
if (( ad_hoc )); then
    identity=""
elif [ -z "$identity" ]; then
    identity="$(security find-identity -v -p codesigning \
        | sed -n 's/.*"\(Developer ID Application: .*\)"/\1/p' | sed -n '1p')"
fi
if [ -n "$identity" ]; then
    signing=(--options runtime --timestamp --sign "$identity")
elif (( require_id )); then
    echo "error: no Developer ID Application identity" >&2
    exit 1
else
    signing=(--sign -)
    echo "using ad-hoc signing for local testing"
fi
sign_code() {
    codesign --force "${signing[@]}" "$1"
    if [ -n "$identity" ]; then
        codesign --verify --strict -R='anchor apple generic and certificate leaf[field.1.2.840.113635.100.6.1.13] exists' "$1"
    fi
}
if [ -n "$native" ]; then
    sign_code "$app/Contents/MacOS/syncr"
fi
sign_code "$app"
codesign --verify --deep --strict "$app"

if (( archive )); then
    cd "$staging"
    name="syncr-$version-macos-aarch64-app.zip"
    if (( notarize )); then
        # The submission is never a release artifact. Only package the validated app.
        ditto -c -k --keepParent "$app" "$staging/submission.zip"
        "$here/notarize.sh" "$staging/submission.zip" "$app"
    fi
    ditto -c -k --keepParent "$app" "$name"
    if (( notarize )); then
        # The cask installs the extracted ZIP. Check it before replacing the local app.
        ditto -x -k "$name" "$staging/check"
        installed="$staging/check/Syncr.app"
        codesign --verify --deep --strict "$installed"
        xcrun stapler validate "$installed"
        spctl --assess --type execute "$installed"
    fi
    shasum -a 256 "$name" > "$name.sha256"
fi

if [ -e "$target" ]; then
    # A launcher may point into the app. Swap on the same volume in one operation.
    swift - "$app" "$target" <<'SWIFT'
import Darwin
if renamex_np(CommandLine.arguments[1], CommandLine.arguments[2], UInt32(RENAME_SWAP)) != 0 {
    perror("replacing Syncr.app")
    exit(1)
}
SWIFT
else
    mv "$app" "$target"
fi
echo "built $target"
echo "run it with: open \"$target\""
if (( archive )); then
    mv "$name" "$name.sha256" "$here/build/"
    cd "$here/build"
    echo "wrote $here/build/$name"
    cat "$name.sha256"
fi
