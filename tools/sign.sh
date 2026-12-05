#!/bin/bash
# Naki OS: re-sign a built APK with the Naki OS release key, keeping the old debug key in the signing lineage
# (APK Signature Scheme v3.1 key rotation), so the TV accepts it as an update of the apps it already has.
#
#   tools/sign.sh <in.apk> <out.apk>
#
# The key never lives in the repository: NAKI_KEYS (default ~/.naki-keys) holds release.jks, release.pass (its
# password, one line) and lineage.bin (debug key -> release key, made once with `apksigner rotate`). Back that
# folder up: an app signed with this key can only be updated by an APK signed with the same key.
set -euo pipefail
in="${1:?usage: tools/sign.sh <in.apk> <out.apk>}"
out="${2:?usage: tools/sign.sh <in.apk> <out.apk>}"
keys="${NAKI_KEYS:-$HOME/.naki-keys}"
debug="${ANDROID_DEBUG_KEYSTORE:-$HOME/.android/debug.keystore}"
for f in "$keys/release.jks" "$keys/release.pass" "$keys/lineage.bin" "$debug"; do
    [ -f "$f" ] || { echo "sign.sh: missing $f" >&2; exit 1; }
done
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-${LOCALAPPDATA:-}/Android/Sdk}}"
bt=$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)
apksigner="$bt/apksigner"; [ -f "$apksigner.bat" ] && apksigner="$apksigner.bat"
w() { if command -v cygpath > /dev/null; then cygpath -w "$1"; else printf '%s' "$1"; fi; }
# apksigner.bat on Windows reads JAVA_HOME as a Windows path; Git Bash scripts often set it as /c/...
if [ -n "${JAVA_HOME:-}" ] && command -v cygpath > /dev/null; then export JAVA_HOME="$(cygpath -w "$JAVA_HOME")"; fi

# first signer: the original debug key (v1/v2 and v3.0 for Android < 13); next signer: the release key (v3.1)
"$apksigner" sign \
    --ks "$(w "$debug")" --ks-pass pass:android --ks-key-alias androiddebugkey \
    --next-signer --ks "$(w "$keys/release.jks")" --ks-pass "file:$(w "$keys/release.pass")" --ks-key-alias naki \
    --lineage "$(w "$keys/lineage.bin")" --v2-signing-enabled true \
    --in "$(w "$in")" --out "$(w "$out")"
"$apksigner" verify --min-sdk-version 33 "$(w "$out")"
echo "signed: $out"
