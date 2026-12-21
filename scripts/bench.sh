#!/usr/bin/env bash
# Runs a fixed set of tasks on the connected device and checks the real result of each.
#   scripts/bench.sh            # all tasks
#   scripts/bench.sh dark_on    # one task
# Prints a table: task | pass/FAIL | steps | seconds | final message. Debug builds only.
# Confirmations are answered "Allow" automatically when the agent waits for one, except tasks
# whose name starts with "draft_": those must reach the composer and are then answered "Not now",
# so the benchmark never sends anything.
set -uo pipefail
export MSYS_NO_PATHCONV=1
cd "$(dirname "$0")/.."

sh_() { adb shell "$@" | tr -d '\r'; }
read_screen() { ./scripts/ud.sh read; }
focus() { sh_ dumpsys window | grep -m1 mCurrentFocus; }

# name|setup|goal|check   (setup/check are shell snippets run on this PC; check must exit 0 on success)
TASKS=(
  "dark_on|sh_ cmd power set-mode 0; sh_ cmd uimode night no >/dev/null|turn on dark mode|[ \"\$(sh_ cmd uimode night)\" = 'Night mode: yes' ]"
  "dark_off|sh_ cmd power set-mode 0; sh_ cmd uimode night yes >/dev/null|turn off dark mode|[ \"\$(sh_ cmd uimode night)\" = 'Night mode: no' ]"
  "battery_saver|sh_ cmd power set-mode 0|turn on battery saver|sh_ dumpsys power | grep -q 'mSettingBatterySaverEnabled=true'"
  "brightness_max|sh_ settings put system screen_brightness_mode 0; sh_ settings put system screen_brightness 60|set the screen brightness to maximum|[ \"\$(sh_ settings get system screen_brightness)\" -ge 215 ]" # 215, not 255: phones with a sunlight boost (HBM) top out lower on the slider (Moto: 219)
  "dim_screen|sh_ settings put system screen_brightness_mode 0; sh_ settings put system screen_brightness 200|make the screen dimmer|[ \"\$(sh_ settings get system screen_brightness)\" -lt 200 ]"
  "wifi_off|sh_ svc wifi enable|turn off wifi|sh_ dumpsys wifi | grep -q 'Wi-Fi is disabled'"
  "wifi_on|sh_ svc wifi disable|turn on wifi|sh_ dumpsys wifi | grep -q 'Wi-Fi is enabled'"
  "storage_q|true|how much storage is used on this phone?|grep -qE '[0-9]+ ?(%|GB)' <<<\"\$MSG\""
  "sms|sh_ am force-stop com.google.android.apps.messaging|text 5551234 saying bench test \$RANDOM_TAG|read_screen | grep -q \"bench test \$RANDOM_TAG\""
  "web_search|sh_ am force-stop com.android.chrome|search the web for weather in Delhi|read_screen | grep -qi 'delhi'"
  # --- everyday tasks, any country ---
  "settings_battery|true|open settings and tap battery|read_screen | grep -qiE 'battery usage|battery level|usage since'"
  "wifi_settings|true|open wifi settings|read_screen | grep -qiE 'wi-?fi'"
  "timer|true|set a timer for 3 minutes|grep -qiE '3 ?min' <<<\"\$MSG\""
  "alarm|true|set an alarm for 6:45 am|grep -qiE '6:45' <<<\"\$MSG\""
  "maps_near|sh_ am force-stop com.google.android.apps.maps|find coffee near me|focus | grep -q com.google.android.apps.maps"
  "yt_search|sh_ am force-stop com.google.android.youtube|search YouTube for lofi music|focus | grep -q com.google.android.youtube"
  "new_tab|true|open a new tab in chrome|focus | grep -q com.android.chrome"
  "play_search|sh_ am force-stop com.android.vending|search the play store for a calculator app|read_screen | grep -qi calculator"
  "math_q|true|what is 15 times 12?|grep -q 180 <<<\"\$MSG\""
  "draft_sms|sh_ am force-stop com.google.android.apps.messaging|text 5551234 saying draft \$RANDOM_TAG|read_screen | grep -q \"draft \$RANDOM_TAG\""
  "draft_email|sh_ am force-stop com.google.android.gm|email bench@example.com about bench \$RANDOM_TAG saying hello|read_screen | grep -q \"bench \$RANDOM_TAG\""
  # --- other languages ---
  "es_youtube|sh_ am force-stop com.google.android.youtube|abre YouTube|focus | grep -q com.google.android.youtube"
  "es_wifi|true|abre los ajustes de wifi|read_screen | grep -qiE 'wi-?fi'"
  "hi_youtube|sh_ am force-stop com.google.android.youtube|YouTube kholo|focus | grep -q com.google.android.youtube"
)

run_task() {
  local name="$1" setup="$2" goal="$3" check="$4"
  RANDOM_TAG=$((RANDOM % 900 + 100))
  DRAFT_OK=0
  goal=$(eval "echo \"$goal\"")
  sh_ am force-stop com.android.settings
  eval "$setup" >/dev/null 2>&1
  ./scripts/ud.sh home >/dev/null; sleep 1
  adb logcat -c
  adb shell am broadcast -a ai.updraft.ASK -p ai.updraft.app --es goal "'$goal'" >/dev/null
  local last=0 still=0 r=""
  for _ in $(seq 1 150); do
    sleep 1
    r=$(adb shell run-as ai.updraft.app cat files/last_result.txt | tr -d '\r')
    case "$r" in RUNNING*) ;; *) break ;; esac
    local n; n=$(adb logcat -d -s Updraft | grep -c ' step ')
    if [ "$n" = "$last" ]; then still=$((still + 1)); else still=0; last=$n; fi
    if [ $still -ge 5 ]; then
      # Drafts: check the composer, then refuse to send.
      if [[ "$name" == draft_* ]]; then (set +o pipefail; eval "$check") >/dev/null 2>&1 && DRAFT_OK=1; ./scripts/ud.sh deny; else ./scripts/ud.sh allow; fi
      still=-3
    fi
  done
  local line; line=$(adb logcat -d -s Updraft | grep -E 'task (done|ended) in' | tail -1 | sed -E 's/^.*task (done|ended) in //')
  local steps secs
  steps=$(sed -nE 's/^([0-9]+) steps.*/\1/p' <<<"$line")
  secs=$(sed -nE 's/^[0-9]+ steps, ([0-9.]+)s.*/\1/p' <<<"$line")
  MSG=$(sed -E 's/^[0-9]+ steps, [0-9.]+s: //' <<<"$line")
  local verdict=FAIL
  sleep 1.5 # instant tasks finish before their app is on screen; check what the user would see
  # pipefail off for checks: "grep -q" closes the pipe early and would count as a failure.
  if [[ "$name" == draft_* ]]; then
    [ "$DRAFT_OK" = 1 ] && verdict=pass
    ./scripts/ud.sh home >/dev/null # leave the composer without sending
  elif (set +o pipefail; eval "$check") >/dev/null 2>&1; then verdict=pass; fi
  printf "%-15s %-5s %5s %7s  %s\n" "$name" "$verdict" "${steps:-?}" "${secs:-?}" "${MSG:0:70}"
  mkdir -p build/bench
  adb logcat -d -s Updraft > "build/bench/$name.log"
  adb shell run-as ai.updraft.app cat files/trace.txt | tr -d "
" > "build/bench/$name.trace"
  echo "$verdict ${steps:-0} ${secs:-0}" >> build/bench/results.txt
}

: > build/bench/results.txt 2>/dev/null || { mkdir -p build/bench; : > build/bench/results.txt; }
printf "%-15s %-5s %5s %7s  %s\n" TASK RESULT STEPS SECS MESSAGE
for t in "${TASKS[@]}"; do
  IFS='|' read -r name setup goal check <<<"$t"
  if [ $# -gt 0 ] && [[ " $* " != *" $name "* ]]; then continue; fi
  run_task "$name" "$setup" "$goal" "$check"
done
awk '{n++; if ($1=="pass") p++; s+=$2; t+=$3} END {if (n) printf "\n%d/%d passed · avg %.1f steps · avg %.1fs\n", p, n, s/n, t/n}' build/bench/results.txt
[ -n "${KEEP_STATE:-}" ] || sh_ cmd power set-mode 0 >/dev/null
