#!/usr/bin/env bash
# Tested, signed release APK + checksum.
#   UPDRAFT_KEYSTORE=/path/release.jks UPDRAFT_KEY_ALIAS=updraft \
#   UPDRAFT_STORE_PASSWORD=... UPDRAFT_KEY_PASSWORD=... scripts/release.sh
# Bump versionCode / versionName in app/build.gradle.kts first. Never commit the keystore.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${UPDRAFT_KEYSTORE:?set UPDRAFT_KEYSTORE}" "${UPDRAFT_KEY_ALIAS:?}" "${UPDRAFT_STORE_PASSWORD:?}" "${UPDRAFT_KEY_PASSWORD:?}"
[ -f app/src/main/assets/vosk-en/am/final.mdl ] || scripts/fetch-models.sh
[ -f app/src/main/assets/moonshine-en/encoder.ort ] || scripts/fetch-moonshine.sh
./gradlew testDebugUnitTest assembleRelease
apk=app/build/outputs/apk/release/app-release.apk
"${ANDROID_HOME:-$HOME/AppData/Local/Android/Sdk}"/build-tools/*/apksigner verify --print-certs "$apk" | head -3
cp "$apk" app/build/outputs/apk/release/updraft.apk
(cd app/build/outputs/apk/release && sha256sum updraft.apk > updraft.apk.sha256)
echo "ready: app/build/outputs/apk/release/updraft.apk (+ .sha256)"
