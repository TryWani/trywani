#!/usr/bin/env bash
# Downloads the offline wake-word model into app assets (needed before building).
# Vosk small English model, Apache-2.0: https://alphacephei.com/vosk/models
set -euo pipefail
cd "$(dirname "$0")/.."
dest=app/src/main/assets/vosk-en
expected_sha256="30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498"
[ -f "$dest/am/final.mdl" ] && { echo "model already present"; exit 0; }
sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | awk '{print $1}'
  else shasum -a 256 "$1" | awk '{print $1}'; fi
}
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
curl -sSfL -o "$tmp/m.zip" https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip
actual_sha256="$(sha256_of "$tmp/m.zip")"
if [ "$actual_sha256" != "$expected_sha256" ]; then
  echo "checksum mismatch for vosk model (expected $expected_sha256, got $actual_sha256)" >&2
  exit 1
fi
unzip -q "$tmp/m.zip" -d "$tmp"
mkdir -p "$dest"
cp -r "$tmp"/vosk-model-small-en-us-0.15/. "$dest"/
echo "model ready in $dest"
