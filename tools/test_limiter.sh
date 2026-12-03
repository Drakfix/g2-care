#!/system/bin/sh
# Charge limiter test (needs a charger plugged in). Uses the current battery level as the limit, so it holds right away:
#   1. limit = floor(level) -> bypass, 2. screen off 40 s (Retroid flips the switches; the app must flip them back),
#   3. screen on, limit raised above the level -> released, 4. limiter off.
# Run: sh test_limiter.sh   (restores the limiter to off at the end)
. "$(dirname "$0")/common.sh"
Q=/sys/class/qcom-battery; B=/sys/class/power_supply/battery
c() { echo "$(date +%H:%M:%S) $1 awake=$(dumpsys power | grep -o 'mWakefulness=[A-Za-z]*' | head -1) cap=$(cat $B/capacity) st=$(cat $B/status) cur=$(cat $B/current_now) en=$(cat $Q/charging_enable) sep=$(cat $Q/charger_set_separation)"; }
run() { n=$1; tag=$2; while [ $n -gt 0 ]; do c $tag; sleep 2; n=$((n-1)); done; }
L=$(cat $B/capacity); LIM=$(( (L / 5) * 5 )); [ $LIM -lt 50 ] && { echo "battery below 50%, nothing to test"; exit 1; }
[ "$(cat /sys/class/power_supply/usb/online)" = 1 ] || { echo "plug in a charger first"; exit 1; }
input keyevent KEYCODE_WAKEUP; sleep 1
echo "== level $L, limit $LIM"
am start --activity-single-top -n $PKG/.MainActivity --ei limit $LIM --ez limiter true >/dev/null; sleep 4; run 3 hold
echo "== screen off 40 s (Retroid flips the switches, the app flips them back)"
input keyevent KEYCODE_SLEEP; run 20 off
input keyevent KEYCODE_WAKEUP; sleep 2
echo "== limit above the level: released"
am start --activity-single-top -n $PKG/.MainActivity --ei limit 95 >/dev/null; sleep 4; run 3 released
input keyevent KEYCODE_SLEEP; run 6 released_off
input keyevent KEYCODE_WAKEUP; sleep 2
echo "== limiter off"
am start --activity-single-top -n $PKG/.MainActivity --ez limiter false >/dev/null; sleep 4; run 2 off_end
echo "--- app log ---"; applog 25
