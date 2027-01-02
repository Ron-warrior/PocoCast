#!/usr/bin/env bash
#
# Run a script from the shared android-kit at the pinned revision.
#
#   scripts/android-kit.sh version name app/build.gradle.kts
#   scripts/android-kit.sh build --app PocoCast --gradle-dir . --mode release
#   scripts/android-kit.sh publish --app PocoCast --version 0.5.5 --tag v0.5.5 \
#       --file dist/PocoCast-0.5.5.apk
#
# The kit is downloaded once from GitHub and cached under
# ${XDG_CACHE_HOME:-$HOME/.cache}/android-kit/<revision>. Set
# ANDROID_KIT_CACHE to change the cache root, or ANDROID_KIT_DIR to use a
# local checkout (for example while testing kit changes).
set -euo pipefail

ANDROID_KIT_REF="v0.5.0"
ANDROID_KIT_URL="https://github.com/Ron-warrior/android-kit/archive/${ANDROID_KIT_REF}.tar.gz"

[ $# -ge 1 ] || {
    echo "usage: $0 <version|build|publish|readiness|keystore-from-env> [args...]" >&2
    exit 2
}
script=$1
shift
case "$script" in
    version) kit_file="version.sh" ;;
    build) kit_file="apk-build.sh" ;;
    publish) kit_file="apk-publish.sh" ;;
    readiness) kit_file="release-readiness.sh" ;;
    keystore-from-env) kit_file="keystore-from-env.sh" ;;
    *) echo "unknown android-kit script: $script" >&2; exit 2 ;;
esac

if [ -n "${ANDROID_KIT_DIR:-}" ]; then
    kit_dir=$ANDROID_KIT_DIR
else
    cache_root="${ANDROID_KIT_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/android-kit}"
    kit_dir="$cache_root/$ANDROID_KIT_REF"
    if [ ! -f "$kit_dir/bin/$kit_file" ]; then
        mkdir -p "$cache_root"
        tmp=$(mktemp -d "$cache_root/.download.XXXXXX")
        trap 'rm -rf "$tmp"' EXIT
        echo "Fetching android-kit @ ${ANDROID_KIT_REF:0:7} ..." >&2
        curl -fsSL "$ANDROID_KIT_URL" -o "$tmp/kit.tar.gz"
        tar -xzf "$tmp/kit.tar.gz" -C "$tmp"
        src=""
        for dir in "$tmp"/android-kit-*; do
            if [ -d "$dir" ]; then
                src="$dir"
                break
            fi
        done
        [ -n "$src" ] || {
            echo "android-kit archive did not unpack a kit folder" >&2
            exit 1
        }
        [ -f "$src/bin/$kit_file" ] || {
            echo "android-kit archive did not contain bin/$kit_file" >&2
            exit 1
        }
        rm -rf "$kit_dir"
        mv "$src" "$kit_dir"
        rm -rf "$tmp"
        trap - EXIT
    fi
fi

kit_script="$kit_dir/bin/$kit_file"
[ -f "$kit_script" ] || { echo "no android-kit script: $kit_script" >&2; exit 1; }
exec bash "$kit_script" "$@"
