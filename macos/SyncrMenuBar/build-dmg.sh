#!/bin/bash
# Package the same app we tested for the Homebrew cask, including its ticket.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
version="$(python3 "$here/../../tools/version.py")"
name="syncr-$version-macos-aarch64.dmg"
stage="$(mktemp -d "$here/build/.dmg.XXXXXXXX")"
trap 'rm -rf "$stage"' EXIT
cd "$stage"
ditto -x -k "$here/build/syncr-$version-macos-aarch64-app.zip" contents
app="$stage/contents/SyncrMenuBar.app"
codesign --verify --deep --strict "$app"
ln -s /Applications contents/Applications
hdiutil create -quiet -volname Syncr -srcfolder contents -fs HFS+ -format UDZO "$name"
if [[ "${1:-}" == --notarize ]]; then
    : "${SYNCR_NOTARY_PROFILE:?Set the notarytool profile name}"
    xcrun stapler validate "$app"
    identity="${SYNCR_SIGN_IDENTITY:-}"
    if [[ -z "$identity" ]]; then
        identity="$(security find-identity -v -p codesigning | awk '/Developer ID Application:/ && !found {print $2; found=1}')"
    fi
    : "${identity:?Missing Developer ID Application identity}"
    codesign --sign "$identity" --timestamp --identifier io.fginc.syncr.installer "$name"
    codesign --verify --strict "$name"
    "$here/notarize.sh" "$name" "$name"
    xcrun stapler validate "$name"
    spctl --assess --type open --context context:primary-signature "$name"
elif [[ "$#" != 0 ]]; then
    echo "Usage: build-dmg.sh [--notarize]" >&2
    exit 2
fi
hdiutil verify -quiet "$name"
shasum -a 256 "$name" > "$name.sha256"
mv "$name" "$name.sha256" "$here/build/"
echo "wrote $here/build/$name"
