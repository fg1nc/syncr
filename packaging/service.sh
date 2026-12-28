#!/bin/sh
# Optional per-user login service. Never stores passphrases in service definitions.
set -eu
umask 077
fail() { printf '%s\n' "syncr service: $*" >&2; exit 1; }
base=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
action=${1:-help}
[ "$#" -eq 0 ] || shift
config=${SYNCR_CONFIG:-"${XDG_CONFIG_HOME:-"$HOME/.config"}/syncr"}
platform=
while [ "$#" -gt 0 ]; do
    case "$1" in
        --config|--platform)
            [ "$#" -ge 2 ] || fail "$1 requires a value"
            if [ "$1" = --config ]; then config=$2; else platform=$2; fi
            shift 2 ;;
        *) fail "unknown argument: $1" ;;
    esac
done
if [ -z "$platform" ]; then
    case "$(uname -s)" in Linux) platform=linux ;; Darwin) platform=macos ;; *) fail 'use service.ps1 on Windows' ;; esac
elif [ "$action" != render ]; then
    fail '--platform is only supported with render'
fi
case "$platform" in linux|macos) ;; *) fail 'platform must be linux or macos' ;; esac
case "$config" in /*) ;; *) config="$PWD/$config" ;; esac
# Newlines are not representable by the single-line configuration file.
case "$base$config" in *'
'*|*'
'*) fail 'paths must not contain line breaks' ;; esac
label=io.fginc.syncr
unit=syncr.service
service_dir="$base/service"
config_file="$service_dir/config-directory"
linux_dir="${XDG_CONFIG_HOME:-"$HOME/.config"}/systemd/user"
mac_plist="$HOME/Library/LaunchAgents/$label.plist"
domain="gui/$(id -u)"
load_config() {
    [ -f "$config_file" ] || fail 'run service.sh install (or render) first'
    IFS= read -r SYNCR_CONFIG < "$config_file"
    export SYNCR_CONFIG
}
graceful_stop() {
    load_config
    if "$base/bin/syncr" status --all >/dev/null 2>&1; then
        "$base/bin/syncr" daemon stop
        attempts=0
        while [ -f "$SYNCR_CONFIG/daemon.pid" ] || "$base/bin/syncr" status --all >/dev/null 2>&1; do
            attempts=$((attempts + 1))
            [ "$attempts" -lt 30 ] || fail 'daemon did not stop within 30 seconds'
            sleep 1
        done
    fi
}
render() {
    [ -x "$base/bin/syncr" ] || fail 'run the installer first; this helper belongs in the installation directory'
    mkdir -p "$service_dir" "$base/logs"
    printf '%s\n' "$config" > "$config_file"
    if [ "$platform" = linux ]; then
        # systemd parses quoted words, percent specifiers, and dollar expansion.
        executable=$(printf '%s' "$base/service.sh" | sed 's/\\/\\\\/g; s/"/\\"/g; s/%/%%/g; s/\$/$$/g')
        cat > "$service_dir/$unit" <<UNIT
[Unit]
Description=Syncr encrypted folder synchronization
After=network-online.target

[Service]
Type=simple
ExecStart="$executable" run
ExecStop="$executable" graceful-stop
Restart=on-failure
RestartSec=5
TimeoutStopSec=45
UMask=0077

[Install]
WantedBy=default.target
UNIT
        printf '%s\n' "$service_dir/$unit"
    else
        executable=$(printf '%s' "$base/service.sh" | sed 's/\&/\&amp;/g; s/</\&lt;/g; s/>/\&gt;/g; s/"/\&quot;/g; s/'"'"'/\&apos;/g')
        cat > "$service_dir/$label.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>$label</string>
  <key>ProgramArguments</key><array><string>$executable</string><string>run</string></array>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><dict><key>SuccessfulExit</key><false/></dict>
  <key>ThrottleInterval</key><integer>5</integer>
  <key>ExitTimeOut</key><integer>45</integer>
  <key>Umask</key><integer>63</integer>
</dict></plist>
PLIST
        printf '%s\n' "$service_dir/$label.plist"
    fi
}
icon="${XDG_CONFIG_HOME:-$HOME/.config}/autostart/io.fginc.syncr.desktop"
login_status() {
    if [ "$platform" = linux ]; then
        if ! systemctl --user is-enabled --quiet "$unit"; then printf '%s\n' off
        elif [ -f "$icon" ] && grep -q '^X-Syncr-Tray=true$' "$icon"; then printf '%s\n' desktop
        else printf '%s\n' background; fi
    elif [ -f "$mac_plist" ]; then printf '%s\n' background
    else printf '%s\n' off; fi
}
remove_icon() {
    if [ -f "$icon" ] && grep -q '^X-Syncr-Tray=true$' "$icon"; then rm -f "$icon"; fi
}
case "$action" in
    login-status) login_status ;;
    login-off)
        if [ "$platform" = linux ]; then
            if [ -f "$linux_dir/$unit" ]; then systemctl --user disable "$unit"; fi
            remove_icon
        else rm -f "$mac_plist"; fi
        login_status ;;
    login-background|login-desktop)
        if [ "$action" = login-desktop ]; then
            [ "$platform" = linux ] || fail 'use the menu bar app on macOS'
            if [ -e "$icon" ] && ! grep -q '^X-Syncr-Tray=true$' "$icon"; then fail 'another autostart entry exists'; fi
        fi
        "$base/service.sh" install --config "$config" >/dev/null
        if [ "$action" = login-desktop ]; then
            mkdir -p "$(dirname "$icon")"
            executable=$(printf '%s' "$base/service.sh" | sed 's/\\/\\\\\\\\/g; s/"/\\\\"/g; s/%/%%/g; s/[$`]/\\\\&/g')
            cat > "$icon.tmp-$$" <<DESKTOP
[Desktop Entry]
Type=Application
Name=Syncr
Exec="$executable" tray
Terminal=false
X-Syncr-Tray=true
DESKTOP
            mv -f "$icon.tmp-$$" "$icon"
        elif [ "$platform" = linux ]; then remove_icon; fi
        login_status ;;
    tray)
        load_config
        exec "$base/bin/syncr" tray --attach ;;
    render) render ;;
    run)
        load_config
        mkdir -p "$base/logs"
        exec "$base/bin/syncr" daemon run --no-prompt >> "$base/logs/daemon.log" 2>&1 ;;
    graceful-stop) graceful_stop ;;
    install)
        render
        if [ "$platform" = linux ]; then
            mkdir -p "$linux_dir"
            cp "$service_dir/$unit" "$linux_dir/$unit"
            systemctl --user daemon-reload
            systemctl --user enable "$unit"
        else
            mkdir -p "$(dirname -- "$mac_plist")"
            cp "$service_dir/$label.plist" "$mac_plist"
            launchctl enable "$domain/$label"
        fi
        printf '%s\n' 'Enabled startup at user login. Run service.sh start to start now.'
        printf '%s\n' 'Roots without registered passphrase files are skipped; register file paths with syncr daemon add.' ;;
    start)
        load_config
        if [ "$platform" = linux ]; then
            systemctl --user start "$unit"
        elif launchctl print "$domain/$label" >/dev/null 2>&1; then
            launchctl kickstart "$domain/$label"
        else
            launchctl bootstrap "$domain" "$mac_plist"
        fi ;;
    stop)
        if [ "$platform" = linux ]; then
            systemctl --user stop "$unit"
        else
            graceful_stop
            if launchctl print "$domain/$label" >/dev/null 2>&1; then launchctl bootout "$domain/$label"; fi
        fi ;;
    status)
        if [ "$platform" = linux ]; then systemctl --user status "$unit"; else launchctl print "$domain/$label"; fi ;;
    uninstall)
        if [ "$platform" = linux ]; then
            remove_icon
            systemctl --user disable --now "$unit"
            rm -f "$linux_dir/$unit"
            systemctl --user daemon-reload
        else
            graceful_stop
            if launchctl print "$domain/$label" >/dev/null 2>&1; then launchctl bootout "$domain/$label"; fi
            rm -f "$mac_plist"
        fi
        printf '%s\n' 'Removed login service. Installed versions, configuration, and managed folders are retained.' ;;
    help|--help|-h)
        printf '%s\n' 'Usage: service.sh install|render [--config DIRECTORY]'
        printf '%s\n' '       service.sh start|stop|status|uninstall'
        printf '%s\n' 'render writes definitions only; --platform linux|macos selects the definition format.' ;;
    *) fail "unknown action: $action" ;;
esac
