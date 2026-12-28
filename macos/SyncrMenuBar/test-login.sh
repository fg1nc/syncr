#!/bin/bash
# Manual only. Exercise the real GUI domain without logging anyone out.
set -eu
umask 077
here=$(cd "$(dirname "$0")" && pwd -P)
bin="${SYNCR_TEST_APP:-$here/build/SyncrMenuBar.app}/Contents/MacOS"
exe="$bin/syncr"
test -x "$exe" && test -x "$bin/SyncrMenuBar" || { echo "Build the native app first."; exit 1; }
agent=io.fginc.syncr
gui="gui/$(id -u)"
label="$gui/$agent"
real="$HOME/Library/LaunchAgents/$agent.plist"
launchctl print "$gui" >/dev/null
if [ -e "$real" ] || [ -L "$real" ] || launchctl print "$label" >/dev/null 2>&1 ||
    launchctl print-disabled "$gui" | grep -F "\"$agent\" => disabled" >/dev/null; then
    echo "An existing Syncr login setting or job must be left alone."
    exit 1
fi
work=$(mktemp -d /tmp/syncr-login.XXXXXXXX)
work=$(cd "$work" && pwd -P)
export SYNCR_CONFIG="$work/cfg" HOME="$work/home" XDG_CONFIG_HOME="$work/xdg"
unset JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS JAVA_OPTS SYNCR_OPTS
plist="$HOME/Library/LaunchAgents/$agent.plist"
loaded=false
cleanup() {
    if [ -f "$SYNCR_CONFIG/daemon.pid" ]; then "$exe" daemon stop >/dev/null || true; fi
    if "$loaded"; then launchctl bootout "$label" || return; fi
    if [ ! -f "$SYNCR_CONFIG/daemon.pid" ]; then rm -rf "$work"; fi
}
trap cleanup EXIT
login() { "$exe" "-Duser.home=$HOME" daemon login "$@"; }
mkdir -p "$HOME" "$work/root" "$work/store"
swiftc "$here/Tests/QuitMenu.swift" -o "$work/quit"
printf 'temporary login test passphrase\n' > "$work/pass"
"$exe" init "$work/root" --backend filesystem --location "$work/store" --passphrase-file "$work/pass" >/dev/null
for mode in background desktop; do
    test "$(login "$mode")" = "$mode"
    test "$(login)" = "$mode"
    plutil -lint "$plist"
    test ! -f "$SYNCR_CONFIG/daemon.pid"
    # Isolate the app's first-run command link as well as the daemon's registry.
    plutil -insert EnvironmentVariables.HOME -string "$HOME" "$plist"
    launchctl bootstrap "$gui" "$plist"
    loaded=true
    for i in {1..120}; do
        if "$exe" status --all --json 2>/dev/null | grep -q '"opening":0'; then break; fi
        sleep .25
    done
    daemon=$(cat "$SYNCR_CONFIG/daemon.pid")
    "$exe" status --all --json | python3 -c 'import json,sys; s=json.load(sys.stdin); assert len(s["roots"])==1 and not s["unopened"]'
    test "$(login off)" = off
    test ! -f "$plist"
    test "$daemon" = "$(cat "$SYNCR_CONFIG/daemon.pid")"
    if [ "$mode" = desktop ]; then
        menu=$(launchctl print "$label" | awk '$1=="pid" && $2=="=" {print $3; exit}')
        sleep 2
        "$work/quit" "$menu" "$bin/SyncrMenuBar"
        for i in {1..50}; do kill -0 "$menu" 2>/dev/null || break; sleep .2; done
        if kill -0 "$menu" 2>/dev/null; then echo 'Menu still running'; exit 1; fi
        printf 'after quit\n' > "$work/root/after-quit"
        "$exe" sync --folder "$work/root"
        test "$daemon" = "$(cat "$SYNCR_CONFIG/daemon.pid")"
        "$exe" status --all --json >/dev/null
    fi
    "$exe" daemon stop
    for i in {1..50}; do test -f "$SYNCR_CONFIG/daemon.pid" || break; sleep .2; done
    test ! -f "$SYNCR_CONFIG/daemon.pid"
    launchctl bootout "$label"
    loaded=false
    echo "PASS $mode"
done
