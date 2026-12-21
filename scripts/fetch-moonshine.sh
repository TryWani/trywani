#!/usr/bin/env bash
# Downloads the on-device speech-to-text model into app assets (needed before building).
# Moonshine Tiny Streaming, English (MIT): https://github.com/moonshine-ai/moonshine
# The fastest Moonshine model (34M params, ~92 ms on a Pixel 10a). ~45 MB, kept out of git.
set -euo pipefail
cd "$(dirname "$0")/.."
dest=app/src/main/assets/moonshine-en
base=https://download.moonshine.ai/model/tiny-streaming-en/quantized_26_11_02
# Pinned SHA-256 hashes matching app/src/main/java/ai/updraft/app/voice/ModelStore.kt.
entries="
adapter.ort:c5f9f7cc98c27a965d8e200816f7e5c07b892712bb30cf07444bbde4ffd38199
cross_kv.ort:5f68900da4ea20f40fbe67bbec36399f0d47faedbd7198b29abd9dc5f472ef9f
decoder_kv.ort:6564f2c9a19de44195a53e336e07d05108f14babab57105d623bb68b79572d75
encoder.ort:617e403b2aae48f2474e0b148bf835deb9510bc8692efeabfe27203959a3256e
frontend.model.ort:5662679f0e5758646d8eade3bc4b5d9ebda875feb6e696c0cc5f1a08fea2219e
frontend.weights.ort:55c91d7efab9f7506d7d753131cba72145ff016be3447319fe414a31e13f25b4
streaming_config.json:74fe5ddebd63b17caf59e8a3b18c17547ff7bce1642050edbb1c3962674f8950
tokenizer.bin:6884b35fd6377d4c4d32336a0bc152f36b64d1e45b6503683cdc238250a8472d
"
sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | awk '{print $1}'
  else shasum -a 256 "$1" | awk '{print $1}'; fi
}
mkdir -p "$dest"
for entry in $entries; do
  f="${entry%%:*}"
  expected="${entry##*:}"
  if [ -s "$dest/$f" ] && [ "$(sha256_of "$dest/$f")" = "$expected" ]; then continue; fi
  rm -f "$dest/$f" "$dest/$f.part"
  curl -sSfL -o "$dest/$f.part" "$base/$f"
  actual="$(sha256_of "$dest/$f.part")"
  if [ "$actual" != "$expected" ]; then
    rm -f "$dest/$f.part"
    echo "checksum mismatch for $f (expected $expected, got $actual)" >&2
    exit 1
  fi
  mv "$dest/$f.part" "$dest/$f"
done
echo "model ready in $dest"
