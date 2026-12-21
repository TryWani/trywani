#!/usr/bin/env bash
# Run one natural-language task on the device and print each agent step. Debug builds only.
#   scripts/task.sh "turn on dark mode"
set -uo pipefail
adb logcat -c
esc=${*//\'/\'\\\'\'}
adb shell am broadcast -a ai.updraft.ASK -p ai.updraft.app --es goal "'$esc'" >/dev/null
for _ in $(seq 1 120); do
  r=$(adb shell run-as ai.updraft.app cat files/last_result.txt)
  case "$r" in RUNNING*) sleep 1 ;; *) break ;; esac
done
adb logcat -d -s Updraft | grep -E ' step |task (done|ended)' | sed -E 's/^.*Updraft *: //' | cut -c1-240
echo "RESULT: $r"
