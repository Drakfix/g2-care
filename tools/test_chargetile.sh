#!/system/bin/sh
# "Charge limit" quick-settings tile (both builds): adds the tile, taps it twice (off -> on) and reads the app log.
. "$(dirname "$0")/common.sh"
TILE=$PKG/.ChargeTileService   # short form: click-tile does not match the fully-qualified class name
cmd statusbar add-tile $TILE; sleep 2
cmd statusbar click-tile $TILE; sleep 4; echo "after tap 1:"; applog 3
cmd statusbar click-tile $TILE; sleep 4; echo "after tap 2:"; applog 3
