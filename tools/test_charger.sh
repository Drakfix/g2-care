#!/system/bin/sh
# Simulated charger plug/unplug with `dumpsys battery` (always reset on exit).
# RPSettings forces Smart (fan_mode 4) on plug-in and restores the previous mode on unplug if the screen is on.
# Full build: it switches straight back to the curve on plug-in (if "keep curve on charger" is on).
# Basic build: it steps aside while charging and resumes after unplug.
# Note the order: plug = plugged first, then charging; unplug = stop charging first. The other order makes
# RPSettings see a second plug-in and save Smart as the "previous" mode.
. "$(dirname "$0")/common.sh"
trap 'dumpsys battery reset; s reset' EXIT
s before
dumpsys battery set ac 1; dumpsys battery set status 2
for i in 1 2 3; do sleep 4; s plugged; done
dumpsys battery set status 3; dumpsys battery set ac 0
for i in 1 2 3; do sleep 4; s unplugged; done
echo "--- app log ---"; applog 6
