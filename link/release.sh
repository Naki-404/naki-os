#!/bin/bash
# Builds Naki Link for an update over the air (Updater.java): app-release.apk is copied as
# link/build/naki-link-<versionCode>.apk, the name the TV looks for in GitHub releases of Naki-404/naki-os.
# Publishing stays a separate, deliberate step (the command is printed, not run):
#   gh release create link-<versionName> link/build/naki-link-<versionCode>.apk --title "Naki Link <versionName>"
# The APK is re-signed by tools/sign.sh with the Naki OS release key (~/.naki-keys), whose lineage starts at the old
# debug key, so the TV accepts it as an update; an APK signed any other way is refused by Android.
set -euo pipefail
cd "$(dirname "$0")"
CODE=$(sed -n 's/^[[:space:]]*versionCode[[:space:]]\+\([0-9]\+\).*/\1/p' app/build.gradle | head -n1)
NAME=$(sed -n "s/^[[:space:]]*versionName[[:space:]]\+'\([^']*\)'.*/\1/p" app/build.gradle | head -n1)
./gradlew -q assembleRelease --console=plain
mkdir -p build
../tools/sign.sh app/build/outputs/apk/release/app-release.apk "build/naki-link-$CODE.apk" > /dev/null
echo "built link/build/naki-link-$CODE.apk (Naki Link $NAME)"
echo "publish: gh release create link-$NAME link/build/naki-link-$CODE.apk --title \"Naki Link $NAME\" --notes \"...\""
