package io.github.drakfix.g2fancurve;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.PowerManager;
import android.provider.Settings;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Charge limiter for the Retroid Pocket G2: holds the battery at a chosen level while a charger is plugged in.
 *
 * The G2's charger chip has two world-writable switches (like the fan, this only works because SELinux is
 * permissive): charging_enable and charger_set_separation. Retroid's "bypass charging" is
 * en=0 sep=1 (the charger powers the console, the battery idles). Retroid's own code flips both to
 * en=1 sep=0 about 3 s after the screen turns off, so the battery charges to 100% whenever the screen is off.
 * To hold a limit we write en=0 sep=1 whenever the battery is at or above the limit, and we re-check every
 * second for a few seconds after every screen event, because that is when Retroid rewrites them.
 *
 * Retroid never charges below the limit differently from before: below the limit we put the switches
 * back the way Retroid would have them (its is_charging_separation setting + screen state).
 */
class ChargeLimiter {
    static final String Q = "/sys/class/qcom-battery/";
    static final String EN = Q + "charging_enable", SEP = Q + "charger_set_separation";
    static final String CAP = "/sys/class/power_supply/battery/capacity";
    static final int MIN_PCT = 50, MAX_PCT = 95, DEF_PCT = 80;
    static final int HYST = 5;     // resume charging this far below the limit (only matters after a discharge)
    static final int FLOOR = 20;   // below this charging is never held back

    // ---------- settings (device-protected prefs shared with FanService) ----------
    static boolean isOn(Context c) { return FanService.prefs(c).getBoolean("lim_on", false); }
    static void setOn(Context c, boolean on) { FanService.prefs(c).edit().putBoolean("lim_on", on).apply(); }
    static int limit(Context c) {
        return Math.max(MIN_PCT, Math.min(MAX_PCT, FanService.prefs(c).getInt("lim_pct", DEF_PCT)));
    }
    static void setLimit(Context c, int pct) { FanService.prefs(c).edit().putInt("lim_pct", pct).apply(); }
    /** "Charge to 100% once": ignore the limit until full or unplugged. */
    static boolean once(Context c) { return FanService.prefs(c).getBoolean("lim_once", false); }
    static void setOnce(Context c, boolean on) { FanService.prefs(c).edit().putBoolean("lim_once", on).apply(); }

    /** The part of a limiter status line after "Charge limit N%: ". */
    static String body(String status) {
        int i = status.indexOf(": ");
        return i >= 0 ? status.substring(i + 2) : status;
    }
    /** One word for the tile / pill: Holding, Charging, Waiting, or "". */
    static String shortState(String status) {
        String l = body(status).toLowerCase();
        return l.startsWith("holding") ? "Holding" : l.startsWith("charging") ? "Charging" : l.startsWith("waiting") ? "Waiting" : "";
    }

    static boolean supported() { return new File(EN).exists() && new File(SEP).exists(); }

    /** "health 100% · 145 cycles" from the fuel gauge, or "" when unreadable. */
    static String health() {
        int soh = FanService.readInt(Q + "soh"), cycles = FanService.readInt("/sys/class/power_supply/battery/cycle_count");
        if (soh <= 0 && cycles <= 0) return "";
        return "Battery health " + (soh > 0 ? soh + "%" : "?") + " · " + cycles + " cycles";
    }

    private final Context ctx;
    private boolean holding, forced, plugged, blocked, unsupportedLogged, wasOn;
    private long lastErrLog = -FanService.ERR_LOG_MS;
    private int level;
    private String status = "";

    ChargeLimiter(Context c) { ctx = c; }

    boolean plugged() { return plugged; }
    String status() { return status; }

    /** One evaluation; called from the service thread. Reads sensors, decides, writes the switches if needed. */
    void check() {
        String before = status;
        evaluate();
        if (!status.equals(before) && !status.isEmpty()) log(status);
    }

    private void evaluate() {
        if (wasOn != isOn(ctx)) { wasOn = isOn(ctx); log(wasOn ? "on, limit " + limit(ctx) + "%" : "off"); }
        if (!isOn(ctx)) {
            if (forced) release("limiter off");
            holding = false;
            if (once(ctx)) setOnce(ctx, false);
            status = "";
            return;
        }
        if (!supported()) {
            status = "Charge limit: not supported on this device";
            if (!unsupportedLogged) { unsupportedLogged = true; log("charge switches not found: limiter inactive"); }
            return;
        }
        readState();
        int pct = limit(ctx);
        if (level <= pct - HYST || level < FLOOR) holding = false;
        else if (level >= pct) holding = true;
        String tag = "Charge limit " + pct + "%: ";

        if (!plugged) {
            if (once(ctx)) { setOnce(ctx, false); log("charge-to-100% request cancelled (unplugged)"); }
            status = tag + "waiting for a charger · battery " + level + "%";
            return;
        }
        if (once(ctx)) {
            if (level >= 100) { setOnce(ctx, false); log("charged to 100%: limit applies again"); }
            else {
                ensure(1, 0, "charge to 100% once (" + level + "%)");
                status = tag + "charging to 100% once · " + level + "%";
                return;
            }
        }
        if (level < FLOOR) {
            if (forced) release("below " + FLOOR + "%");
            status = tag + "charging (battery low) · " + level + "%";
        } else if (holding) {
            ensure(0, 1, "hold at " + level + "%");
            status = tag + "holding at " + level + "% (charger bypasses the battery)";
        } else {
            if (forced) release("below the limit");
            status = tag + "charging · " + level + "%";
        }
        // Never claim to hold or release when the switches refused the write.
        if (blocked) status = tag + "no access to the charge switches (permission denied)";
    }

    /** Give the switches back to Retroid (service stopping). */
    void shutdown() { if (forced) release("service stopped"); }

    // ---------- internals ----------
    private void readState() {
        Intent i = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        plugged = i != null && i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        int l = FanService.readInt(CAP);
        if (l <= 0 && i != null) l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / Math.max(1, i.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
        level = l;
    }

    /** Make sure the switches read en/sep; write them (and log) only when they differ. */
    private void ensure(int en, int sep, String why) {
        if (en == FanService.readInt(EN) && sep == FanService.readInt(SEP)) { forced = true; blocked = false; return; }
        put(EN, String.valueOf(en));
        put(SEP, String.valueOf(sep));
        forced = true;
        try { Thread.sleep(300); } catch (InterruptedException ignored) { }   // the charger driver applies a write a moment later
        boolean ok = en == FanService.readInt(EN) && sep == FanService.readInt(SEP);
        log((en == 0 ? "charging stopped: " : "charging allowed: ") + why + (ok ? "" : " (write did not stick)"));
    }

    /** Put the switches where Retroid would have them: bypass only with its setting on and the screen on. */
    private void release(String why) {
        boolean setting = Settings.System.getInt(ctx.getContentResolver(), "is_charging_separation", 0) == 1;
        boolean bypass = setting && ctx.getSystemService(PowerManager.class).isInteractive();
        put(EN, bypass ? "0" : "1");
        put(SEP, bypass ? "1" : "0");
        forced = false;
        log("released (" + why + "): switches back to Retroid's state en=" + (bypass ? 0 : 1) + " sep=" + (bypass ? 1 : 0));
    }

    private void put(String path, String v) {
        try (FileOutputStream o = new FileOutputStream(path)) {
            o.write(v.getBytes());
            if (blocked) { blocked = false; log("switch writes work again"); }
        } catch (IOException e) {
            blocked = true;
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastErrLog >= FanService.ERR_LOG_MS) { lastErrLog = now; log("write failed: " + path + ": " + e); }
        }
    }

    private void log(String m) { FanService.logStatic(ctx, "limiter: " + m); }
}
