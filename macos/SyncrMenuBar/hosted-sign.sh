#!/bin/bash
# Called only by the protected GitHub-hosted signing job. Never alter a user's keychain.
set -euo pipefail
umask 077
[[ "${RUNNER_ENVIRONMENT:-}" == github-hosted && "${RUNNER_OS:-}" == macOS ]] || exit 2
: "${APPLE_CERTIFICATE_P12_BASE64:?Missing Developer ID certificate}"
: "${APPLE_CERTIFICATE_PASSWORD:?Missing export password}"
: "${APPLE_API_KEY_P8_BASE64:?Missing App Store Connect team key}"
: "${APPLE_API_KEY_ID:?Missing key ID}"
: "${APPLE_API_ISSUER_ID:?Missing issuer ID}"

here="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d "$RUNNER_TEMP/apple.XXXXXXXX")"
keychain="$work/signing.keychain-db"
original=()
while IFS= read -r path; do
    original+=("$path")
done < <(security list-keychains -d user | sed -E 's/^[[:space:]]*"//; s/"$//')
[[ ${#original[@]} -gt 0 ]]
cleanup() {
    security list-keychains -d user -s "${original[@]}" || true
    security delete-keychain "$keychain" || true
    rm -rf "$work"
}
trap cleanup EXIT
password="$(openssl rand -hex 32)"
printf '%s' "$APPLE_CERTIFICATE_P12_BASE64" | base64 -D > "$work/identity.p12"
printf '%s' "$APPLE_API_KEY_P8_BASE64" | base64 -D > "$work/AuthKey.p8"
unset APPLE_CERTIFICATE_P12_BASE64 APPLE_API_KEY_P8_BASE64
security create-keychain -p "$password" "$keychain"
security set-keychain-settings -lut 5400 "$keychain"
security unlock-keychain -p "$password" "$keychain"
security import "$work/identity.p12" -k "$keychain" -P "$APPLE_CERTIFICATE_PASSWORD" -T /usr/bin/codesign
unset APPLE_CERTIFICATE_PASSWORD
security set-key-partition-list -S apple-tool:,apple:,codesign: -s -k "$password" "$keychain" >/dev/null
unset password
security list-keychains -d user -s "$keychain" "${original[@]}"
identity=$(security find-identity -v -p codesigning "$keychain" | awk '/Developer ID Application:/ {print $2}')
if [[ ! "$identity" =~ ^[0-9A-Fa-f]{40}$ ]]; then
    echo "Expected exactly one valid Developer ID Application identity with its private key" >&2
    exit 1
fi
export SYNCR_SIGN_IDENTITY="$identity" SYNCR_NOTARY_PROFILE=syncr-ci SYNCR_CI_KEYCHAIN="$keychain"
xcrun notarytool store-credentials "$SYNCR_NOTARY_PROFILE" --keychain "$keychain" \
    --key "$work/AuthKey.p8" --key-id "$APPLE_API_KEY_ID" --issuer "$APPLE_API_ISSUER_ID"
unset APPLE_API_KEY_ID APPLE_API_ISSUER_ID
rm -f "$work/identity.p12" "$work/AuthKey.p8"
"$here/build-app.sh" release --archive --prebuilt-cli --notarize
"$here/build-dmg.sh" --notarize
