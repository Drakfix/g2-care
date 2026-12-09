package io.github.drakfix.g2fancurve;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Custom fan curve for the Retroid Pocket G2 (port of scripts/fan_curve.sh).
 *
 * The quick-settings fan tile is the switch: tile = Off  -> this curve drives the fan;
 * any other mode (Smart, Sport, charger-forced Smart, ...) -> RPSettings drives it and we step aside.
 * The fan is driven through /sys/class/gpio5_pwm2 (duty in ns of a 50000 ns period: 5000 = 10%).
 */
public class FanService extends Service {
    static final String TAG = "FanCurve";
    static final String ACTION_STOP = "io.github.drakfix.g2fancurve.STOP";
    static final String EXTRA_TAKE_OVER = "take_over";
    static final String ACTION_LIMITER = "io.github.drakfix.g2fancurve.LIMITER";   // charge-limiter settings changed
    static final String KEY_MODE = "fan_mode";
    static final String CHANNEL = "fan";
    static final int NOTIF_ID = 1;

    static final String F = "/sys/class/gpio5_pwm2/";
    static final String Z0 = "/sys/class/thermal/thermal_zone0/temp";   // the sensor RPSettings Smart uses

    // --- curve (m°C / duty ns), same numbers as fan_curve.sh ---
    static final long INTERVAL_MS = 3000, IDLE_INTERVAL_MS = 10000;
    static final int ON_Z = 47000, ON_SKIN = 41000;       // fan starts when smoothed zone0 or skin reach these
    static final int OFF_Z = 44000, OFF_SKIN = 39000;     // fan may stop when both are below these ...
    static final long OFF_HOLD_MS = 60000, MIN_ON_MS = 120000;   // ... for 60 s, after at least 120 s running
    static final int KICK = 10000; static final long KICK_MS = 2000;   // 20% for 2 s to start from rest
    static final int MIN_DUTY = 6000;                     // 12%: lowest running duty (stalls at <= 8%)
    static final int MAX_DUTY = 25000;                    // 50%: normal ceiling, like stock Smart
    static final int HOT_DUTY = 35000;                    // 70%: only when skin passes 50 °C (stock Custom's max)
    static final int FAILSAFE = 25000;                    // sensor unreadable
    static final int EMERG_Z = 85000, EMERG_SKIN = 46000;
    static final int ON_BATT = 37000, OFF_BATT = 36000;   // battery: >= 37 °C forces at least 50%, 39 °C -> 70%
    static final int STOCK_IDLE = 12000;                  // 24%: what stock Smart runs at idle; used as a safe fallback

    static volatile String status = "Not running";
    static volatile boolean running;      // the service is up (curve and/or charge limiter)
    static volatile boolean curveOn;      // the fan curve loop is active
    static volatile String limiterStatus = "";
    /** The last write to the fan's control files failed (e.g. Android denied access): the curve can't drive it. */
    static volatile boolean fanBlocked;
    static final long ERR_LOG_MS = 300000;   // repeat a still-failing write in the log every 5 min
    static final String NO_ACCESS = "No fan access · permission denied · set Retroid's Fan tile to Smart";

    private HandlerThread thread;
    private Handler h;
    private PowerManager pm;
    private NotificationManager nm;
    private final List<String> skinZones = new ArrayList<>();
    private boolean fanOn, yielding, screenOn = true, userStop, readErrLogged, handedBack;
    private long lastWriteErrLog = -ERR_LOG_MS;
    private int ema = -1, duty;
    private long onSince, coolSince, lastLog = -100000, startedAt, pluggedAt = -100000;
    private boolean plugged, battInit;
    private int battTemp;
    static final long CHARGER_RECLAIM_MS = 15000;   // a switch to Smart this soon after plug-in = charger-forced
    static final long STARTUP_RECLAIM_MS = 20000;   // ... or this soon after our start (boot with charger in), once
    private boolean startupReclaimUsed;
    static final long GRACE_MS = 90000;
    private String shownStatus = "";
    private ChargeLimiter lim;
    private int curveGen, limGen;
    private long fastUntil;
    private PowerManager.WakeLock wl;
    private BroadcastReceiver rec;

    // ---------- persistent state (device-protected storage so it works before first unlock) ----------
    static SharedPreferences prefs(Context c) {
        return c.createDeviceProtectedStorageContext().getSharedPreferences("state", MODE_PRIVATE);
    }
    static boolean isEnabled(Context c) { return prefs(c).getBoolean("enabled", false); }
    static void setEnabled(Context c, boolean on) { prefs(c).edit().putBoolean("enabled", on).apply(); }
    /** Keep the curve when a charger is plugged in (undo RPSettings' charger-forced Smart). */
    static boolean keepOnCharger(Context c) { return prefs(c).getBoolean("keep_on_charger", true); }
    static void setKeepOnCharger(Context c, boolean on) { prefs(c).edit().putBoolean("keep_on_charger", on).apply(); }
    /**
     * Full build (targetSdk 22): can write Retroid's fan_mode, so it has its own tile, a Stop that restores
     * Smart and charger/boot take-over. Basic build (targetSdk 35): Android blocks that write, so Retroid's
     * fan tile is the switch (Off = curve).
     */
    static boolean canWriteMode(Context c) { return c.getApplicationInfo().targetSdkVersion <= 22; }
    /** True when the service is running and the fan tile is Off (= curve in control). */
    static volatile boolean inControl;

    static File logFile(Context c) {
        return new File(c.createDeviceProtectedStorageContext().getFilesDir(), "fan_curve.log");
    }
    static synchronized void logStatic(Context c, String msg) {
        Log.i(TAG, msg);
        try {
            File f = logFile(c);
            if (f.length() > 1_000_000) f.renameTo(new File(f.getPath() + ".1"));
            try (FileWriter w = new FileWriter(f, true)) {
                w.write(new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date()) + " " + msg + "\n");
            }
        } catch (IOException ignored) { }
    }
    private void log(String m) { logStatic(this, m); }

    // ---------- service lifecycle ----------
    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        pm = getSystemService(PowerManager.class);
        nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Fan curve", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);

        lim = new ChargeLimiter(this);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "g2fancurve:limiter");
        wl.setReferenceCounted(false);
        // Retroid rewrites the charge switches ~3 s after a screen event: look closely right after each one.
        rec = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (h == null || i.getAction() == null) return;
                // fan curve: don't wait out the 10 s screen-off interval after the screen comes back
                if (Intent.ACTION_SCREEN_ON.equals(i.getAction()) && curveOn) h.post(() -> { if (curveOn) { curveGen++; tick(); } });
                if (!ChargeLimiter.isOn(c)) return;
                if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                    try { wl.acquire(20000); } catch (Exception ignored) { }   // keep the CPU up for the fast checks
                }
                h.post(() -> { fastUntil = SystemClock.elapsedRealtime() + 15000; limKick(); });
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_POWER_CONNECTED);
        f.addAction(Intent.ACTION_POWER_DISCONNECTED);
        registerReceiver(rec, f, Context.RECEIVER_EXPORTED);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIF_ID, buildNotification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        String action = intent == null ? null : intent.getAction();
        boolean takeOver = intent != null && intent.getBooleanExtra(EXTRA_TAKE_OVER, false);
        if (takeOver) setEnabled(this, true);   // an explicit start also enables auto-start at boot

        if (ACTION_STOP.equals(action)) {
            if (h != null) h.post(this::stopCurve); else stopSelf();
            return ChargeLimiter.isOn(this) ? START_STICKY : START_NOT_STICKY;
        }
        if (thread == null) {
            thread = new HandlerThread("fan-curve");
            thread.start();
            h = new Handler(thread.getLooper());
            h.post(() -> begin(takeOver));
        } else if (takeOver) {
            h.post(() -> { if (curveOn) takeOver(); else startCurve(true); });
        } else if (ACTION_LIMITER.equals(action)) {
            h.post(this::limKick);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (h != null) h.removeCallbacksAndMessages(null);
        if (thread != null) thread.quitSafely();
        try { unregisterReceiver(rec); } catch (Exception ignored) { }
        if (wl != null && wl.isHeld()) wl.release();
        lim.shutdown();
        if (curveOn && !userStop && readMode() == 0) {
            // Killed without a user stop and the tile is on Off: never leave the fan stopped and uncontrolled.
            fanWriteRaw(1, STOCK_IDLE);
            log("destroyed without stop: fan set to 24% as a safety fallback");
        }
        running = false;
        curveOn = false;
        inControl = false;
        status = "Not running";
        limiterStatus = "";
        FanTileService.refresh(this);
        super.onDestroy();
    }

    // ---------- control ----------
    private void begin(boolean takeOver) {
        running = true;
        startedAt = SystemClock.elapsedRealtime();
        findSkinZones();
        readBattery(startedAt);
        log("start pid=" + android.os.Process.myPid() + " fan_mode=" + readMode() + " plugged=" + plugged
                + " charge_limit=" + (ChargeLimiter.isOn(this) ? ChargeLimiter.limit(this) + "%" : "off") + " skin_zones=" + skinZones);
        if (takeOver || isEnabled(this)) startCurve(takeOver);
        else { status = "Fan curve off"; refreshNotif(); }
        limKick();
    }

    /** Start the fan-curve loop (the service may already be running for the charge limiter alone). */
    private void startCurve(boolean takeOver) {
        curveOn = true; userStop = false; yielding = false; fanOn = false; ema = -1; coolSince = 0; curveGen++;
        startedAt = SystemClock.elapsedRealtime();
        handedBack = false;
        // Retroid's boot script makes the fan files writable for apps; if that didn't happen, say so up front.
        // A later successful write clears this again.
        fanBlocked = !new File(F + "duty").canWrite() || !new File(F + "state").canWrite();
        if (fanBlocked) log("no write access to " + F + "duty/state: the curve can't drive the fan");
        int mode = readMode();
        if (takeOver) {
            takeOver();
        } else if (mode != 0 && canWriteMode(this) && wantControl(this) && (!plugged || keepOnCharger(this))) {
            // The curve was in control before this (re)start, e.g. a reboot with the charger plugged in,
            // where RPSettings forces Smart at boot. A Smart the user picked would have cleared want_control.
            log("restart: curve was in control before -> taking it back");
            takeOver();
        }
        tick();
    }

    /** Whether the curve should be in control (persists across reboots; cleared when the user picks another mode). */
    static boolean wantControl(Context c) { return prefs(c).getBoolean("want_control", false); }
    private boolean wantCache;
    private void setWant(boolean on) {
        if (wantCache != on || wantControl(this) != on) { prefs(this).edit().putBoolean("want_control", on).apply(); wantCache = on; }
    }

    /** Explicit start from the app: remember the current tile mode and switch the tile to Off. */
    private void takeOver() {
        int mode = readMode();
        if (mode > 0 && !canWriteMode(this)) {
            log("fan tile is " + modeName(mode) + ": set Retroid's Fan tile to Off to hand control to the curve");
        } else if (mode > 0) {
            prefs(this).edit().putInt("orig_mode", mode).apply();
            if (writeMode(0)) log("fan_mode " + mode + " -> 0 (curve in control)");
            else log("could not set fan_mode; set the fan tile to Off to hand control to the curve");
        }
    }

    private void stopCurve() {
        userStop = true;
        setEnabled(this, false);
        setWant(false);
        boolean wasOn = curveOn;
        curveGen++;
        if (wasOn && readMode() == 0) {
            int orig = prefs(this).getInt("orig_mode", 4);
            if (orig <= 0) orig = 4;
            if (canWriteMode(this) && writeMode(orig)) {
                log("stop: restored fan_mode=" + orig);
            } else {
                fanWriteRaw(1, STOCK_IDLE);
                log("stop: fan left at 24%; set the fan tile to Smart for stock control");
            }
        } else if (wasOn) {
            log("stop: fan_mode already " + readMode());
        }
        curveOn = false;
        inControl = false;
        status = "Fan curve off";
        FanTileService.refresh(this);
        if (ChargeLimiter.isOn(this)) { refreshNotif(); return; }   // the charge limiter keeps the service up
        running = false;
        new Handler(Looper.getMainLooper()).post(() -> {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        });
    }

    private void tick() {
        if (!curveOn) return;
        long now = SystemClock.elapsedRealtime();
        readBattery(now);
        int mode = readMode();
        // RPSettings forces Smart on every plug-in and when it finds a charger at boot; it accepts Off again
        // while charging (shows a tip). Treat a switch to Smart right after a plug-in or our start-up as forced.
        boolean chargerForced = mode == 4 && plugged
                && (now - pluggedAt < CHARGER_RECLAIM_MS
                    || (now - startedAt < STARTUP_RECLAIM_MS && !startupReclaimUsed && wantControl(this)));
        if (chargerForced && !yielding && keepOnCharger(this) && canWriteMode(this)) {
            if (now - pluggedAt >= CHARGER_RECLAIM_MS) startupReclaimUsed = true;
            if (writeMode(0)) { log("charger forced Smart -> back to curve"); mode = 0; }
        }
        if (mode > 0) {
            if (!yielding) {
                log("yield: fan_mode=" + mode + (chargerForced ? " (charger)" : " (user)") + ", stock control");
                yielding = true;
                if (!chargerForced) setWant(false);   // the user picked another mode: don't take it back after a reboot
            }
            fanOn = false; ema = -1; inControl = false;
            setStatus("Stock control (fan tile: " + modeName(mode) + ")"
                    + (fanBlocked ? " · no fan access (permission denied)"
                       : canWriteMode(this) ? "" : " · set the Fan tile to Off for the curve"));
            postTick(IDLE_INTERVAL_MS);
            return;
        }
        if (yielding) { log("resume: fan_mode back to 0"); yielding = false; }
        inControl = true;
        setWant(true);

        if (!pm.isInteractive()) {
            if (screenOn) { log("screen off -> fan off"); fanWrite(0); }
            screenOn = false; fanOn = false; ema = -1;
            setStatus("Screen off · fan off");
            postTick(IDLE_INTERVAL_MS);
            return;
        }
        if (!screenOn) log("screen on");
        screenOn = true;

        int z = readInt(Z0);
        int s = skin();
        int b = battTemp;
        int target;
        String why;
        if (z <= 0) {
            target = FAILSAFE; why = "failsafe";
        } else {
            // ~20 s smoothing at 3 s ticks. Seed at most at OFF_Z so a start-up/wake spike (boot, app
            // install, screen on) can't start the fan by itself; real heat still gets through in ~15 s.
            ema = ema < 0 ? Math.min(z, OFF_Z) : ema + (z - ema) * 15 / 100;
            if (ema >= EMERG_Z || s >= EMERG_SKIN || b >= ON_BATT) {
                target = Math.max(MAX_DUTY, runDuty(s, b)); why = b >= ON_BATT ? "battery" : "max";
            } else if (!fanOn) {
                // Start-up grace: boot load holds zone0 at 70+ °C for a while; only skin (or the max
                // limit above) can start the fan in the first GRACE_MS after the service starts.
                boolean grace = now - startedAt < GRACE_MS;
                if ((!grace && ema >= ON_Z) || s >= ON_SKIN) { target = runDuty(s, b); why = "on"; }
                else { target = 0; why = "off"; }
            } else {
                if (ema < OFF_Z && s < OFF_SKIN && b < OFF_BATT) { if (coolSince == 0) coolSince = now; }
                else coolSince = 0;
                if (coolSince != 0 && now - coolSince >= OFF_HOLD_MS && now - onSince >= MIN_ON_MS) {
                    target = 0; why = "off";
                } else {
                    target = runDuty(s, b); why = "run";
                }
            }
        }

        if (target > 0 && !fanOn) {
            fanWriteRaw(1, KICK);
            SystemClock.sleep(KICK_MS);
            fanOn = true; onSince = now; coolSince = 0;
            log("fan ON (" + why + ") z0=" + z + " ema=" + ema + " skin=" + s + " batt=" + b + " duty=" + target);
        } else if (target == 0 && fanOn) {
            fanOn = false;
            log("fan OFF z0=" + z + " ema=" + ema + " skin=" + s + " batt=" + b + " ran=" + (now - onSince) / 1000 + "s");
        }
        fanWrite(target);
        duty = target;

        if (now - lastLog >= 30000) {
            log("z0=" + z + " ema=" + ema + " skin=" + s + " batt=" + b + " duty=" + duty + " rpm=" + readStr(F + "speed") + " " + why
                    + (fanBlocked ? " NO-ACCESS" : ""));
            lastLog = now;
        }
        if (fanBlocked) {
            // Never show a speed we couldn't set. With the tile on Off nothing else runs the fan, so the full
            // build hands control back to Retroid's mode; the basic build can only tell the user.
            if (canWriteMode(this) && !handedBack) {
                handedBack = true;
                int orig = prefs(this).getInt("orig_mode", 4);
                if (orig <= 0) orig = 4;
                if (writeMode(orig)) log("no fan access: fan_mode -> " + modeName(orig) + " (stock control)");
            }
            setStatus(NO_ACCESS);
            postTick(INTERVAL_MS);
            return;
        }
        String temps = Math.round(ema / 1000f) + " °C · skin " + Math.round(s / 1000f) + " °C · battery "
                + (b > 0 ? String.format(Locale.US, "%.1f", b / 1000f) : "?") + " °C";
        setStatus(duty == 0 ? "Fan off · " + temps : "Fan " + duty * 100 / 50000 + "% · " + temps);
        postTick(INTERVAL_MS);
    }

    private void postTick(long delay) {
        final int g = curveGen;
        h.postDelayed(() -> { if (g == curveGen && curveOn) tick(); }, delay);
    }

    // ---------- charge limiter loop ----------
    /** Re-evaluate now and restart the limiter's timer chain (settings changed, screen or plug event). */
    private void limKick() { limGen++; limTick(limGen); }

    private void limTick(int g) {
        if (g != limGen) return;
        lim.check();
        setLimStatus(lim.status());
        if (!ChargeLimiter.isOn(this)) {
            if (!curveOn) {   // nothing left to do: shut the service down
                running = false;
                new Handler(Looper.getMainLooper()).post(() -> { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); });
            }
            return;
        }
        long next = SystemClock.elapsedRealtime() < fastUntil ? 1000 : (lim.plugged() ? 10000 : 30000);
        h.postDelayed(() -> limTick(g), next);
    }

    private int runDuty(int s, int b) {
        // zone0 tops out at 50%; only the skin and battery curves can go above that (up to 70%).
        int d = Math.max(Math.max(curveZ(ema), curveSkin(s)), curveBatt(b));
        return Math.min(HOT_DUTY, Math.max(d, MIN_DUTY));
    }

    // battery: below 37 °C -> 0; 37 -> 50%, 39+ -> 70%
    static int curveBatt(int b) {
        if (b < ON_BATT) return 0;
        return lerp(b, ON_BATT, 39000, 25000, 35000);
    }

    /** Battery temperature (m°C, 0 if unknown) and plug state from the sticky BATTERY_CHANGED broadcast. */
    private void readBattery(long now) {
        try {
            Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int t = i == null ? Integer.MIN_VALUE : i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            battTemp = t == Integer.MIN_VALUE ? 0 : t * 100;   // tenths of °C -> m°C
            boolean p = i != null && i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
            if (p && !plugged && battInit) pluggedAt = now;   // a plug-in seen while running (not at start-up)
            plugged = p;
            battInit = true;
        } catch (Exception e) {
            battTemp = 0;
        }
    }

    static int lerp(int x, int x0, int x1, int y0, int y1) {
        if (x <= x0) return y0;
        if (x >= x1) return y1;
        return y0 + (int) ((long) (y1 - y0) * (x - x0) / (x1 - x0));
    }
    // zone0: 47 °C -> 12%, 55 -> 24%, 70+ -> 50%
    static int curveZ(int t) {
        if (t < 55000) return lerp(t, 47000, 55000, 6000, 12000);
        if (t < 70000) return lerp(t, 55000, 70000, 12000, 25000);
        return 25000;
    }
    // skin: below 41 °C -> 0; 41 -> 12%, 44 -> 24%, 46..50 -> 50%, then hot step 50 -> 50%, 53+ -> 70%
    static int curveSkin(int s) {
        if (s < 41000) return 0;
        if (s < 44000) return lerp(s, 41000, 44000, 6000, 12000);
        if (s < 50000) return lerp(s, 44000, 46000, 12000, 25000);
        return lerp(s, 50000, 53000, 25000, 35000);
    }

    // ---------- sensors / fan / settings ----------
    private void findSkinZones() {
        skinZones.clear();
        File[] zones = new File("/sys/class/thermal").listFiles();
        if (zones == null) return;
        for (File z : zones) {
            if (!z.getName().startsWith("thermal_zone")) continue;
            String type = readStr(z.getPath() + "/type");
            if (type.startsWith("sys-therm-") && readInt(z.getPath() + "/temp") > 0) skinZones.add(z.getPath() + "/temp");
        }
    }
    // temperatures for the app screen, readable without the curve running
    private static volatile List<String> uiSkin;
    static int socTemp() { return readInt(Z0); }
    static int skinTemp() {
        List<String> zs = uiSkin;
        if (zs == null) {
            zs = new ArrayList<>();
            File[] zones = new File("/sys/class/thermal").listFiles();
            if (zones != null) for (File z : zones) {
                if (z.getName().startsWith("thermal_zone") && readStr(z.getPath() + "/type").startsWith("sys-therm-")
                        && readInt(z.getPath() + "/temp") > 0) zs.add(z.getPath() + "/temp");
            }
            uiSkin = zs;
        }
        int m = 0;
        for (String f : zs) m = Math.max(m, readInt(f));
        return m;
    }
    private int skin() {
        int m = 0;
        for (String f : skinZones) m = Math.max(m, readInt(f));
        return m;
    }

    private void fanWrite(int target) {
        if (target == 0) {
            if (!"0".equals(readStr(F + "state"))) fanWriteRaw(0, 0);
        } else {
            if (!"1".equals(readStr(F + "state"))) writeFile(F + "state", "1");
            if (!String.valueOf(target).equals(readStr(F + "duty"))) writeFile(F + "duty", String.valueOf(target));
        }
    }
    private void fanWriteRaw(int state, int d) {
        if (state == 0) { writeFile(F + "duty", "0"); writeFile(F + "state", "0"); }
        else { writeFile(F + "state", "1"); writeFile(F + "duty", String.valueOf(d)); }
    }
    private boolean writeFile(String path, String v) {
        try (FileOutputStream o = new FileOutputStream(path)) {
            o.write(v.getBytes());
            if (fanBlocked) { fanBlocked = false; log("fan writes work again"); }
            return true;
        } catch (IOException e) {
            fanBlocked = true;
            long now = SystemClock.elapsedRealtime();
            if (now - lastWriteErrLog >= ERR_LOG_MS) { log("fan write failed: " + path + ": " + e); lastWriteErrLog = now; }
            return false;
        }
    }

    int readMode() {
        try {
            return Settings.System.getInt(getContentResolver(), KEY_MODE, 4);
        } catch (Exception e) {
            if (!readErrLogged) { logStatic(this, "cannot read fan_mode: " + e); readErrLogged = true; }
            return 0;   // assume tile Off
        }
    }
    private boolean writeMode(int v) {
        try {
            return Settings.System.putInt(getContentResolver(), KEY_MODE, v);
        } catch (Exception e) {
            log("cannot write fan_mode: " + e);
            return false;
        }
    }

    static String readStr(String path) {
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String l = r.readLine();
            return l == null ? "" : l.trim();
        } catch (IOException e) {
            return "";
        }
    }
    static int readInt(String path) {
        try { return Integer.parseInt(readStr(path)); } catch (NumberFormatException e) { return 0; }
    }
    static String modeName(int m) {
        switch (m) {
            case 0: return "Off"; case 1: return "Quiet"; case 4: return "Smart";
            case 5: return "Sport"; case 6: return "Custom"; default: return "mode " + m;
        }
    }

    // ---------- notification ----------
    private void setStatus(String s) { status = s; refreshNotif(); }
    private void setLimStatus(String s) { limiterStatus = s; refreshNotif(); }
    static String composite() { return limiterStatus.isEmpty() ? status : status + "\n" + limiterStatus; }
    private void refreshNotif() {
        String t = composite();
        if (!t.equals(shownStatus)) {
            shownStatus = t;
            nm.notify(NOTIF_ID, buildNotification(t));
            FanTileService.refresh(this);
            ChargeTileService.refresh(this);
        }
    }
    private Notification buildNotification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, FanService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(curveOn || !ChargeLimiter.isOn(this)
                        ? getResources().getIdentifier("ic_tile_fan", "drawable", getPackageName())
                        : android.R.drawable.ic_lock_idle_charging)
                .setContentTitle(curveOn || !ChargeLimiter.isOn(this) ? "Fan curve" : "Charge limit")
                .setContentText(text.split("\n")[0])
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if (curveOn)
            b.addAction(new Notification.Action.Builder(null, canWriteMode(this) ? "Stop (back to Smart)" : "Stop", stop).build());
        return b.build();
    }
}
