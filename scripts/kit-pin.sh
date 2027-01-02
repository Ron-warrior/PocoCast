#!/usr/bin/env bash
# Print the android-kit pin from scripts/android-kit.sh.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
pin=$(sed -n 's/^ANDROID_KIT_REF="\([^"]*\)"$/\1/p' "$root/scripts/android-kit.sh" | head -n 1)
if [ -z "$pin" ]; then
    echo "kit-pin: ANDROID_KIT_REF not found in scripts/android-kit.sh" >&2
    exit 1
fi
if [[ ! "$pin" =~ ^v[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z]+)*$ && ! "$pin" =~ ^[0-9a-f]{40}$ ]]; then
    echo "kit-pin: bad android-kit pin: $pin" >&2
    exit 1
fi
printf 'android-kit %s\n' "$pin"
