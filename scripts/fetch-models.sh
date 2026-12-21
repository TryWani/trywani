#!/usr/bin/env bash
# Downloads the offline wake-word model into app assets (needed before building).
# Vosk small English model, Apache-2.0: https://alphacephei.com/vosk/models
set -euo pipefail
cd "$(dirname "$0")/.."
dest=app/src/main/assets/vosk-en
[ -f "$dest/am/final.mdl" ] && { echo "model already present"; exit 0; }
tmp=$(mktemp -d)
curl -sSL -o "$tmp/m.zip" https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip
unzip -q "$tmp/m.zip" -d "$tmp"
mkdir -p "$dest"
cp -r "$tmp"/vosk-model-small-en-us-0.15/. "$dest"/
rm -rf "$tmp"
echo "model ready in $dest"
