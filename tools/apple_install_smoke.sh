#!/bin/bash
# Hosted, single-use Mac only. Never replace an installed copy.
set -euo pipefail
[[ "${RUNNER_ENVIRONMENT:-}" == github-hosted && "$(uname -s)" == Darwin ]]
app=/Applications/Syncr.app
[[ ! -e "$app" && ! -L "$app" ]]
version=$(python3 tools/version.py)
zip="$PWD/candidate/syncr-$version-macos-aarch64-app.zip"
image="$PWD/candidate/syncr-$version-macos-aarch64.dmg"
(cd candidate && shasum -a 256 -c ./*.sha256)
case "$1" in
    dmg)
        xcrun stapler validate "$image"
        spctl --assess --type open --context context:primary-signature "$image"
        mount="$RUNNER_TEMP/syncr-dmg"
        hdiutil attach -quiet -readonly -nobrowse -mountpoint "$mount" "$image"
        trap 'hdiutil detach -quiet "$mount"' EXIT
        ditto "$mount/Syncr.app" "$app"
        ;;
    cask)
        # Keep the app stanza and requirements. Substitute only transport and
        # candidate metadata, since there is deliberately no GitHub release.
        export HOMEBREW_NO_AUTO_UPDATE=1
        brew tap-new syncr/rehearsal
        cask="$(brew --repository syncr/rehearsal)/Casks/syncr-app.rb"
        mkdir -p "$(dirname "$cask")"
        python3 - "$zip" "$version" "$cask" <<'PY'
import hashlib
from pathlib import Path
import re
import sys
archive, version, target = sys.argv[1:]
template = Path("Casks/syncr-app.rb").read_text()
tail = template[template.index('  name "Syncr"'):]
# The checked-in cask describes the published archive. The candidate holds the current bundle.
tail = re.sub(r'app "[^"]+"', 'app "Syncr.app"', tail)
digest = hashlib.sha256(Path(archive).read_bytes()).hexdigest()
Path(target).write_text(f'''cask "syncr-app" do
  version "{version}"
  sha256 "{digest}"
  url "{Path(archive).as_uri()}"
{tail}''')
PY
        brew install --cask syncr/rehearsal/syncr-app
        ;;
    *) exit 2 ;;
esac
codesign --verify --deep --strict "$app"
xcrun stapler validate "$app"
spctl --assess --type execute --verbose=2 "$app"
"$app/Contents/MacOS/syncr" --version
python3 tools/native_upgrade_smoke.py "$zip"
SYNCR_TEST_APP="$app" bash macos/SyncrMenuBar/test-login.sh
if [[ "$1" == cask ]]; then
    brew uninstall --cask syncr/rehearsal/syncr-app
else
    mv "$app" "$RUNNER_TEMP/removed.app"
fi
[[ ! -e "$app" ]]
