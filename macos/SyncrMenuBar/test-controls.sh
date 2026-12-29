#!/bin/sh
# Use a private registry and the exact binary under test. Never start the menu app at login.
set -eu
umask 077
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
binary=$(CDPATH= cd -- "$(dirname -- "$1")" && pwd)/$(basename -- "$1")
test -x "$binary"
tmp=$(mktemp -d /tmp/syncr-menu.XXXXXXXX)
tmp=$(cd "$tmp" && pwd -P)
src="$here/Sources/SyncrMenuBar"
cleanup() {
    if [ -f "$tmp/config/daemon.pid" ]; then "$binary" daemon stop || return; fi
    rm -rf "$tmp"
}
trap cleanup EXIT
swiftc -parse-as-library "$src/DaemonClient.swift" "$src/DaemonStatus.swift" "$src/SyncrBinary.swift" \
    "$src/LastRun.swift" "$here/Tests/Controls.swift" -o "$tmp/controls"
ln -s "$binary" "$tmp/syncr"
export SYNCR_CONFIG="$tmp/config" HOME="$tmp" XDG_CONFIG_HOME="$tmp/xdg"
unset JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS JAVA_OPTS SYNCR_OPTS
mkdir "$tmp/managed folder" "$tmp/store"
printf 'temporary menu test secret\n' > "$tmp/pass"
"$binary" peer identity | grep -F "$SYNCR_CONFIG/" >/dev/null
"$binary" init "$tmp/managed folder" --backend filesystem --location "$tmp/store" --passphrase-file "$tmp/pass" >/dev/null
"$tmp/controls" "$tmp/managed folder"
