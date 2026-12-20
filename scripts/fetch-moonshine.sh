#!/usr/bin/env bash
# Downloads the on-device speech-to-text model into app assets (needed before building).
# Moonshine Tiny Streaming, English (MIT): https://github.com/moonshine-ai/moonshine
# The fastest Moonshine model (34M params, ~92 ms on a Pixel 10a). ~45 MB, kept out of git.
set -euo pipefail
cd "$(dirname "$0")/.."
dest=app/src/main/assets/moonshine-en
base=https://download.moonshine.ai/model/tiny-streaming-en/quantized_26_11_02
files="adapter.ort cross_kv.ort decoder_kv.ort encoder.ort frontend.model.ort frontend.weights.ort streaming_config.json tokenizer.bin"
mkdir -p "$dest"
for f in $files; do
  [ -s "$dest/$f" ] && continue
  curl -sSfL -o "$dest/$f.part" "$base/$f"
  mv "$dest/$f.part" "$dest/$f"
done
echo "model ready in $dest"
