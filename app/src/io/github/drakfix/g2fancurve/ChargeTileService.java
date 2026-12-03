package io.github.drakfix.g2fancurve;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * "Charge limit" quick-settings tile (both builds): tap to switch the charge limiter on or off.
 * The limit itself is set in the app.
 */
public class ChargeTileService extends TileService {

    static void refresh(Context c) {
        try {
            TileService.requestListeningState(c, new ComponentName(c, ChargeTileService.class));
        } catch (Exception ignored) { }
    }

    @Override public void onStartListening() { update(); }
    @Override public void onTileAdded() { update(); }

    @Override
    public void onClick() {
        boolean on = !ChargeLimiter.isOn(this);
        ChargeLimiter.setOn(this, on);
        if (on || FanService.running)
            startForegroundService(new Intent(this, FanService.class).setAction(FanService.ACTION_LIMITER));
        update();
    }

    private void update() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = ChargeLimiter.isOn(this);
        t.setLabel("Charge limit");
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        String state = on ? ChargeLimiter.shortState(FanService.limiterStatus) : "";
        t.setSubtitle(on ? ChargeLimiter.limit(this) + "%" + (state.isEmpty() ? "" : " · " + state) : "Off");
        t.updateTile();
    }
}
