#!/system/bin/sh
# Full build only: the "Fan curve" quick-settings tile. Adds the tile, taps it twice (stop -> start),
# then checks that a Smart picked on Retroid's own Fan tile is respected and Off hands control back.
. "$(dirname "$0")/common.sh"
TILE=$PKG/.FanTileService   # short form: click-tile does not match the fully-qualified class name
cmd statusbar add-tile $TILE; sleep 2
s before
cmd statusbar click-tile $TILE; sleep 6; s "tile tap 1"
cmd statusbar click-tile $TILE; sleep 6; s "tile tap 2"
settings put system fan_mode 4; sleep 12; s "Retroid tile Smart"
settings put system fan_mode 0; sleep 12; s "Retroid tile Off"
echo "--- app log ---"; applog 8
