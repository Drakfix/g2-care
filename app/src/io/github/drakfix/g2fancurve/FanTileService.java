package io.github.drakfix.g2fancurve;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * "Fan curve" quick-settings tile.
 * Active = the curve drives the fan (service running, Retroid's fan mode Off).
 * Tap when active   -> stop the curve and put Retroid's previous mode (usually Smart) back.
 * Tap when inactive -> start the curve and switch Retroid's fan mode to Off.
 */
public class FanTileService extends TileService {

    static void refresh(Context c) {
        try {
            TileService.requestListeningState(c, new ComponentName(c, FanTileService.class));
        } catch (Exception ignored) { }
    }

    @Override public void onStartListening() { update(); }
    @Override public void onTileAdded() { update(); }

    @Override
    public void onClick() {
        if (FanService.inControl) {
            FanService.setEnabled(this, false);
            startService(new Intent(this, FanService.class).setAction(FanService.ACTION_STOP));
        } else {
            FanService.setEnabled(this, true);
            startForegroundService(new Intent(this, FanService.class).putExtra(FanService.EXTRA_TAKE_OVER, true));
        }
        // Optimistic flip; the service refreshes the tile with the real state a moment later.
        Tile t = getQsTile();
        if (t != null) {
            t.setState(FanService.inControl ? Tile.STATE_INACTIVE : Tile.STATE_ACTIVE);
            t.setSubtitle(FanService.inControl ? "Stopping…" : "Starting…");
            t.updateTile();
        }
    }

    private void update() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = FanService.inControl;
        t.setLabel("Fan curve");
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setSubtitle(on ? shortStatus(FanService.status) : (FanService.running ? "Stock control" : "Off · stock fan"));
        t.updateTile();
    }

    /** "Fan 24% · 52 °C · skin …" -> "Fan 24% · 52 °C" (the tile subtitle is short). */
    private static String shortStatus(String s) {
        String[] p = s.split(" · ");
        return p.length >= 2 ? p[0] + " · " + p[1] : s;
    }
}
