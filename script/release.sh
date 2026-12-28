#!/bin/sh
# Compatibility entry point for script/release.sh X.Y.Z.
set -eu
exec "$(dirname "$0")/../release" "$@"
