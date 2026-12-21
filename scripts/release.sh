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
# One APK per ABI (most phones: arm64-v8a) plus a universal one that runs everywhere.
out=app/build/outputs/apk/release
"${ANDROID_HOME:-$HOME/AppData/Local/Android/Sdk}"/build-tools/*/apksigner verify --print-certs "$out/app-universal-release.apk" | head -3
cp "$out/app-universal-release.apk" "$out/updraft.apk"
for abi in arm64-v8a armeabi-v7a x86_64; do cp "$out/app-$abi-release.apk" "$out/updraft-$abi.apk"; done
(cd "$out" && sha256sum updraft*.apk > updraft.apk.sha256)
echo "ready: $out/updraft.apk (universal) and updraft-<abi>.apk (+ updraft.apk.sha256)"
