#!/system/bin/sh
# Simulated battery temperature (dumpsys battery set temp, tenths of °C; always reset on exit).
# Expect: 37.5 °C -> ~55%, 39.5 °C -> 70%, 36.5 °C -> still on at 12%, 30 °C -> off after 120 s minimum run + 60 s.
. "$(dirname "$0")/common.sh"
trap 'dumpsys battery reset; s reset' EXIT
s before
dumpsys battery set temp 375; sleep 8; s "37.5C"
dumpsys battery set temp 395; sleep 8; s "39.5C"
dumpsys battery set temp 365; sleep 8; s "36.5C"
dumpsys battery set temp 300
for i in $(seq 1 12); do sleep 15; s "30C"; done
echo "--- app log ---"; applog 6
