#!/usr/bin/env bash
# Send one command to Updraft on the connected device and print the result (debug builds only).
#   scripts/ud.sh read
#   scripts/ud.sh "tap 4"
#   scripts/ud.sh stop | resume | allow | deny
#   scripts/ud.sh ask "turn on dark mode"      (needs a model key; follow with: adb logcat -s Updraft)
set -euo pipefail
case "${1:-}" in
  "") echo "usage: $0 <command>" >&2; exit 2 ;;
  stop)   adb shell am broadcast -a ai.updraft.STOP -p ai.updraft.app >/dev/null ;;
  resume) adb shell am broadcast -a ai.updraft.RESUME -p ai.updraft.app >/dev/null ;;
  allow)  adb shell am broadcast -a ai.updraft.ALLOW -p ai.updraft.app >/dev/null; exit 0 ;;
  deny)   adb shell am broadcast -a ai.updraft.DENY -p ai.updraft.app >/dev/null; exit 0 ;;
  ask)    shift; esc=${*//\'/\'\\\'\'}; adb shell am broadcast -a ai.updraft.ASK -p ai.updraft.app --es goal "'$esc'" >/dev/null ;;
  *) esc=${*//\'/\'\\\'\'}; adb shell am broadcast -a ai.updraft.CMD -p ai.updraft.app --es cmd "'$esc'" >/dev/null ;;
esac
adb shell run-as ai.updraft.app cat files/last_result.txt
