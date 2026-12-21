#!/usr/bin/env bash
# Feed a WAV file to Updraft as if it was spoken into the mic bubble. Debug builds only.
#   scripts/voice.sh path/to/command.wav     (16 kHz mono 16-bit)
set -uo pipefail
export MSYS_NO_PATHCONV=1
adb push "$1" /data/local/tmp/updraft-voice.wav >/dev/null
adb shell "run-as ai.updraft.app sh -c 'cat /data/local/tmp/updraft-voice.wav > files/voice.wav'"
adb logcat -c
adb shell am broadcast -a ai.updraft.VOICE -p ai.updraft.app >/dev/null
for _ in $(seq 1 120); do
  r=$(adb shell run-as ai.updraft.app cat files/last_result.txt)
  case "$r" in RUNNING*) sleep 1 ;; *) break ;; esac
done
adb logcat -d -s Updraft | grep -E 'heard|transcribe| step |task (done|ended)' | sed -E 's/^.*Updraft *: //' | cut -c1-200
echo "RESULT: $r"
