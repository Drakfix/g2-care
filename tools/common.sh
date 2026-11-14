#!/system/bin/sh
# Shared helpers for the on-device test scripts (run them with: adb push tools /data/local/tmp/g2fc && adb shell sh /data/local/tmp/g2fc/<test>.sh)
PKG=${PKG:-io.github.drakfix.g2fancurve}
F=/sys/class/gpio5_pwm2
s() { echo "$(date +%H:%M:%S) $1 fan_mode=$(settings get system fan_mode) state=$(cat $F/state) duty=$(cat $F/duty) rpm=$(cat $F/speed)"; }
applog() { logcat -d -s FanCurve | tail -${1:-10} | cut -c1-140; }
