#!/usr/bin/env bash
# Says a phrase into the always-on mic loop (Windows TTS -> 16 kHz WAV -> app), e.g.
#   scripts/hear.sh "Hey Updraft, open YouTube"
# Tests wake word + command capture end to end. Debug builds only. Windows host.
set -euo pipefail
export MSYS_NO_PATHCONV=1 # keep /data/... paths as-is on Git Bash
cd "$(dirname "$0")/.."
phrase="$1"
out="build/hear.wav"
mkdir -p build
powershell.exe -NoProfile -Command "
Add-Type -AssemblyName System.Speech
\$s = New-Object System.Speech.Synthesis.SpeechSynthesizer
\$fmt = New-Object System.Speech.AudioFormat.SpeechAudioFormatInfo(16000, [System.Speech.AudioFormat.AudioBitsPerSample]::Sixteen, [System.Speech.AudioFormat.AudioChannel]::Mono)
\$s.SetOutputToWaveFile('$(cygpath -w "$PWD/$out")', \$fmt)
\$s.Speak('$phrase')
\$s.Dispose()" >/dev/null
adb push "$out" /data/local/tmp/hear.wav >/dev/null
adb shell "run-as ai.updraft.app cp /data/local/tmp/hear.wav files/hear.wav"
adb shell am broadcast -a ai.updraft.HEAR -p ai.updraft.app >/dev/null
echo "played: $phrase"
