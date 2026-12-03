package io.github.drakfix.g2fancurve;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the curve and/or the charge limiter after boot (and after the app is updated) unless the user stopped them. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (!FanService.isEnabled(ctx) && !ChargeLimiter.isOn(ctx)) return;
        try {
            ctx.startForegroundService(new Intent(ctx, FanService.class));
        } catch (Exception e) {
            FanService.logStatic(ctx, "boot start failed: " + e);
        }
    }
}
