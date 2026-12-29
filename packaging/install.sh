#!/bin/sh
# Install an already verified, extracted release. No root privileges or external Java.
set -eu
umask 077

fail() { printf '%s\n' "syncr install: $*" >&2; exit 1; }
usage() {
    printf '%s\n' 'Usage: sh install.sh [--home DIRECTORY] [--rollback VERSION]'
    printf '%s\n' 'Stop the daemon/service before an update. Old versions and external data are retained.'
}
source_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
install_home=${SYNCR_HOME:-"$HOME/.local/share/syncr"}
rollback=
while [ "$#" -gt 0 ]; do
    case "$1" in
        --home|--rollback)
            [ "$#" -ge 2 ] || fail "$1 requires a value"
            if [ "$1" = --home ]; then install_home=$2; else rollback=$2; fi
            shift 2 ;;
        --help|-h) usage; exit 0 ;;
        *) fail "unknown argument: $1" ;;
    esac
done
case "$install_home" in /*) ;; *) install_home="$PWD/$install_home" ;; esac
mkdir -p "$install_home"
install_home=$(CDPATH= cd -- "$install_home" && pwd)
case "$install_home/" in "$source_dir/"*) fail 'installation directory must be outside the extracted release' ;; esac
lock="$install_home/.install-lock"
mkdir "$lock" 2>/dev/null || fail "another installation is active (lock: $lock)"
stage=
cleanup() { [ -z "$stage" ] || rm -rf -- "$stage"; rmdir "$lock"; }
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

daemon_running() {
    # Ignore the invoking folder. Before --all, status was always global (usage exit 2).
    "$install_home/bin/syncr" status --all >/dev/null 2>&1 && return 0
    [ "$?" -eq 2 ] && "$install_home/bin/syncr" status >/dev/null 2>&1
}
require_stopped() {
    if daemon_running; then
        fail 'daemon is running; stop it with service.sh stop (or syncr daemon stop), then retry'
    fi
}
if [ -x "$install_home/bin/syncr" ]; then
    require_stopped
    # A shell override can select a different registry from the installed login service.
    if [ -f "$install_home/service/config-directory" ]; then
        IFS= read -r registered < "$install_home/service/config-directory"
        if [ "$registered" != "${SYNCR_CONFIG:-}" ]; then
            (export SYNCR_CONFIG="$registered"; require_stopped)
        fi
    fi
fi
if [ -n "$rollback" ]; then
    version=$rollback
else
    [ -f "$source_dir/VERSION" ] || fail 'VERSION is missing; run the installer from an extracted release'
    IFS= read -r version < "$source_dir/VERSION" || [ -n "${version:-}" ]
fi
case "$version" in ''|.*|*[!A-Za-z0-9._+-]*) fail 'invalid release version' ;; esac
destination="$install_home/versions/$version"
mkdir -p "$install_home/versions" "$install_home/bin"
if [ -n "$rollback" ]; then
    [ -d "$destination" ] || fail "version $version is not installed"
else
    [ ! -e "$destination" ] || fail "version $version already exists; release versions are immutable (use --rollback $version to select it)"
    [ -x "$source_dir/bin/syncr" ] && [ -x "$source_dir/runtime/bin/java" ] || fail 'release lacks an executable bundled launcher/runtime'
    stage="$install_home/versions/.staging-$$"
    mkdir "$stage"
    cp -R "$source_dir/." "$stage/"
    "$stage/bin/syncr" --version || fail 'bundled runtime validation failed; current installation was not changed'
    mv "$stage" "$destination"
    stage=
fi
[ -x "$destination/bin/syncr" ] || fail 'installed version lacks a launcher'
"$destination/bin/syncr" --version >/dev/null || fail 'selected version failed validation'

# This shim resolves its own location, including spaces, without embedding shell code from paths.
cat > "$install_home/bin/.syncr-new" <<'SHIM'
#!/bin/sh
set -eu
base=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
IFS= read -r version < "$base/current-version"
case "$version" in ''|.*|*[!A-Za-z0-9._+-]*) printf '%s\n' 'syncr: invalid current-version' >&2; exit 1 ;; esac
exec "$base/versions/$version/bin/syncr" "$@"
SHIM
chmod 700 "$install_home/bin/.syncr-new"
mv -f "$install_home/bin/.syncr-new" "$install_home/bin/syncr"
for helper in service.sh service.ps1 syncr.png; do
    [ ! -f "$destination/$helper" ] || cp "$destination/$helper" "$install_home/$helper"
done
[ ! -f "$install_home/service.sh" ] || chmod 700 "$install_home/service.sh"
if [ -f "$install_home/current-version" ]; then
    cp "$install_home/current-version" "$install_home/.previous-version-new"
    mv -f "$install_home/.previous-version-new" "$install_home/previous-version"
fi
printf '%s\n' "$version" > "$install_home/.current-version-new"
mv -f "$install_home/.current-version-new" "$install_home/current-version"
# The version selector resolves its own directory. A short wrapper in ~/.local/bin
# calls it by its stable path, so upgrades and rollbacks need no PATH edits.
if [ "$install_home" = "$HOME/.local/share/syncr" ]; then
    bin="$HOME/.local/bin"
    mkdir -p "$bin"
    if [ ! -e "$bin/syncr" ] && [ ! -L "$bin/syncr" ] && ! command -v syncr >/dev/null 2>&1; then
        (set -C; cat > "$bin/syncr" <<'ENTRY'
#!/bin/sh
exec "$HOME/.local/share/syncr/bin/syncr" "$@"
ENTRY
        )
        chmod 700 "$bin/syncr"
        printf 'Installed %s/syncr. Include %s in PATH.\n' "$bin" "$bin"
    fi
fi
if [ "$(uname -s)" = Linux ]; then
    applications="${XDG_DATA_HOME:-"$HOME/.local/share"}/applications"
    shortcut="$applications/io.fginc.syncr.desktop"
    mkdir -p "$applications"
    if [ ! -e "$shortcut" ] && [ ! -L "$shortcut" ]; then
        executable=$(printf '%s' "$install_home/bin/syncr" | sed 's/\\/\\\\\\\\/g; s/"/\\\\"/g; s/%/%%/g; s/[$`]/\\\\&/g')
        (set -C; cat > "$shortcut" <<DESKTOP
[Desktop Entry]
Type=Application
Name=Syncr
Comment=Synchronize folders
Exec="$executable" tray
Icon=$install_home/syncr.png
Terminal=false
Categories=Utility;
DESKTOP
        )
    fi
fi
printf 'Installed syncr %s at %s\n' "$version" "$install_home"
printf 'Add %s/bin to PATH. Run %s/service.sh install to enable login startup.\n' "$install_home" "$install_home"
printf '%s\n' 'Configuration, registered folders, and their .syncr state were not moved or deleted.'
