#!/bin/bash
# Submit a ZIP or DMG, then attach the ticket to the enclosed app or the DMG itself.
set -euo pipefail
profile=(--keychain-profile "$SYNCR_NOTARY_PROFILE")
if [[ -n "${SYNCR_CI_KEYCHAIN:-}" ]]; then
    profile+=(--keychain "$SYNCR_CI_KEYCHAIN")
fi
xcrun notarytool submit "$1" "${profile[@]}" \
    --wait --output-format json | python3 -c '
import json, sys
submission = json.load(sys.stdin)
print("Apple submission", submission["id"], submission["status"])
sys.exit(0 if submission["status"] == "Accepted" else 1)'
xcrun stapler staple "$2"
