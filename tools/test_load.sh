#!/system/bin/sh
# 40 s of 4-core CPU load -> the fan should start (20% kick), ramp toward the 50% cap, then after the load
# ease down to 12% and switch off after its 120 s minimum run + 60 s of cool readings.
. "$(dirname "$0")/common.sh"
z() { echo "z0=$(cat /sys/class/thermal/thermal_zone0/temp)"; }
for i in 1 2 3 4; do timeout 40 sh -c 'while :; do :; done' & done
for i in $(seq 1 8); do echo "$(s load) $(z)"; sleep 5; done
wait
for i in $(seq 1 44); do echo "$(s cool) $(z)"; sleep 5; done
echo "--- app log ---"; applog 8
