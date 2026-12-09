package io.github.drakfix.g2fancurve;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.ArrayDeque;
import java.util.Locale;

/** G2 Care: fan curve and charge limiter as two cards, light or dark following the system, plus the log. */
public class MainActivity extends Activity {
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override public void run() { update(); h.postDelayed(this, 2000); }
    };

    // palette (set in onCreate from the system light/dark setting)
    private boolean night;
    private int cBg, cCard, cTile, cText, cSub, cAccent, cOnAccent, cLine, cWarn, cHot;

    private TextView fanPill, fanBig, fanSub, limPill, battBig, limBig, limSub, limLabel, healthView, logView;
    private TextView tSoc, tSkin, tBatt;
    private Meter meter;
    private Button fanToggle, limOnce, logToggle;
    private Switch limSwitch, keepSwitch;
    private SeekBar limSeek;
    private boolean syncing, full;

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        full = FanService.canWriteMode(this);
        night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        cBg = night ? 0xFF0F1214 : 0xFFF2F4F6;
        cCard = night ? 0xFF1A1F23 : 0xFFFFFFFF;
        cTile = night ? 0xFF242B30 : 0xFFEEF1F3;
        cText = night ? 0xFFE8ECEF : 0xFF1B1F23;
        cSub = night ? 0xFF9AA5AE : 0xFF5F6872;
        cAccent = night ? 0xFF4FC3A9 : 0xFF1F7A68;
        cOnAccent = night ? 0xFF06201B : 0xFFFFFFFF;
        cLine = night ? 0xFF2A3136 : 0xFFE1E5E9;
        cWarn = night ? 0xFFFFB74D : 0xFFB36B00;
        cHot = night ? 0xFFFF7A70 : 0xFFC62828;
        getWindow().setBackgroundDrawable(new ColorDrawable(cBg));

        int pad = dp(16);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(pad, pad, pad, pad);
        // Android 15 draws apps edge-to-edge: pad for the status/navigation bars and cutout.
        page.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(pad + i.left, pad + i.top, pad + i.right, pad + i.bottom);
            return WindowInsets.CONSUMED;
        });

        page.addView(text("G2 Care", 26, cText, true));
        TextView sub = text("Fan and charging control for the Retroid Pocket G2", 14, cSub, false);
        sub.setPadding(0, 0, 0, dp(14));
        page.addView(sub);

        // The G2 is used in landscape: the two cards sit side by side (same height) there, stacked in portrait.
        final boolean land = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        LinearLayout cols = new LinearLayout(this);
        cols.setOrientation(land ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        cols.setBaselineAligned(false);
        page.addView(cols, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---------- fan card ----------
        LinearLayout fan = card();
        LinearLayout fanHead = row();
        fanHead.addView(text("FAN CURVE", 12, cSub, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        fanPill = pill();
        fanHead.addView(fanPill);
        fan.addView(fanHead);
        fanBig = text("", 22, cText, true);
        fanBig.setPadding(0, dp(6), 0, 0);
        fan.addView(fanBig);
        fanSub = text("", 14, cSub, false);
        fan.addView(fanSub);

        LinearLayout tiles = row();
        tSoc = new TextView(this); tSkin = new TextView(this); tBatt = new TextView(this);
        tiles.addView(stat("SoC", tSoc), tileParams(false));
        tiles.addView(stat("Skin", tSkin), tileParams(true));
        tiles.addView(stat("Battery", tBatt), tileParams(true));
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = dp(12);
        fan.addView(tiles, tp);

        TextView fanHelp = text(full
                ? "Off while cool, then 12–50% as SoC, skin or battery heat up. 70% only when skin passes 50 °C or the battery nears 39 °C. "
                  + "Stop hands the fan back to Retroid's Smart mode."
                : "Set Retroid's Fan tile to Off to run this curve; any other mode hands the fan back to Retroid. "
                  + "Plugging in a charger resets that tile to Smart.",
                12, cSub, false);
        fanHelp.setPadding(0, dp(12), 0, dp(12));
        fan.addView(fanHelp);
        fan.addView(new View(this), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));   // pushes the buttons down
        fanToggle = button("Start curve", true);
        fanToggle.setOnClickListener(v -> {
            if (FanService.curveOn) {
                FanService.setEnabled(this, false);
                if (FanService.running) startService(new Intent(this, FanService.class).setAction(FanService.ACTION_STOP));
            } else {
                FanService.setEnabled(this, true);
                startForegroundService(new Intent(this, FanService.class).putExtra(FanService.EXTRA_TAKE_OVER, true));
            }
        });
        fan.addView(fanToggle, fullWidth(dp(48)));
        if (full) {
            keepSwitch = new Switch(this);
            LinearLayout keepRow = switchRow("Keep the curve while charging", keepSwitch);
            keepSwitch.setChecked(FanService.keepOnCharger(this));
            keepSwitch.setOnCheckedChangeListener((v, on) -> { if (!syncing) FanService.setKeepOnCharger(this, on); });
            keepRow.setPadding(0, dp(12), 0, 0);
            fan.addView(keepRow);
        }
        placeCard(cols, fan, land, true);

        // ---------- charge limit card ----------
        LinearLayout lim = card();
        LinearLayout limHead = row();
        limHead.addView(text("CHARGE LIMIT", 12, cSub, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        limPill = pill();
        limHead.addView(limPill);
        lim.addView(limHead);

        LinearLayout battRow = new LinearLayout(this);
        battRow.setOrientation(LinearLayout.HORIZONTAL);
        battRow.setGravity(Gravity.BOTTOM);
        battBig = text("–", 34, cText, true);
        battRow.addView(battBig);
        TextView battLbl = text("battery", 14, cSub, false);
        battLbl.setPadding(dp(8), 0, 0, dp(6));
        battRow.addView(battLbl);
        battRow.setPadding(0, dp(4), 0, dp(6));
        lim.addView(battRow);
        meter = new Meter(this);
        lim.addView(meter, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(24)));

        limBig = text("", 18, cText, true);
        limBig.setPadding(0, dp(8), 0, 0);
        lim.addView(limBig);
        limSub = text("", 14, cSub, false);
        lim.addView(limSub);
        TextView limHelp = text("Stops charging at the limit so the battery isn't parked at 100%, also with the screen off "
                + "(Retroid charges to 100% then). Below 20% it always charges.", 12, cSub, false);
        limHelp.setPadding(0, dp(10), 0, dp(6));
        lim.addView(limHelp);

        limSwitch = new Switch(this);
        LinearLayout limRow = switchRow("Limit charging", limSwitch);
        limSwitch.setChecked(ChargeLimiter.isOn(this));
        limSwitch.setOnCheckedChangeListener((v, on) -> { if (!syncing) { ChargeLimiter.setOn(this, on); limiterChanged(); } });
        lim.addView(limRow);

        limLabel = text("", 16, cText, true);
        limLabel.setPadding(0, dp(8), 0, 0);
        lim.addView(limLabel);
        limSeek = new SeekBar(this);
        limSeek.setMax((ChargeLimiter.MAX_PCT - ChargeLimiter.MIN_PCT) / 5);
        limSeek.setProgress((ChargeLimiter.limit(this) - ChargeLimiter.MIN_PCT) / 5);
        limSeek.setProgressTintList(ColorStateList.valueOf(cAccent));
        limSeek.setThumbTintList(ColorStateList.valueOf(cAccent));
        limSeek.setProgressBackgroundTintList(ColorStateList.valueOf((cSub & 0x00FFFFFF) | 0x66000000));
        limSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                limLabel.setText("Limit  " + (ChargeLimiter.MIN_PCT + p * 5) + "%");
                if (user) ChargeLimiter.setLimit(MainActivity.this, ChargeLimiter.MIN_PCT + p * 5);
                meter.limit = ChargeLimiter.MIN_PCT + p * 5;
                meter.invalidate();
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { limiterChanged(); }
        });
        limLabel.setText("Limit  " + ChargeLimiter.limit(this) + "%");
        lim.addView(limSeek);

        limOnce = button("Charge to 100% once", false);
        limOnce.setOnClickListener(v -> {
            ChargeLimiter.setOnce(this, true);
            if (!ChargeLimiter.isOn(this)) limSwitch.setChecked(true); else limiterChanged();
        });
        LinearLayout.LayoutParams once = fullWidth(dp(48));
        once.topMargin = dp(10);
        lim.addView(limOnce, once);
        healthView = text("", 12, cSub, false);
        healthView.setPadding(0, dp(10), 0, 0);
        lim.addView(healthView);
        placeCard(cols, lim, land, false);

        // ---------- log ----------
        logToggle = button("Show log", false);
        logToggle.setOnClickListener(v -> {
            boolean show = logView.getVisibility() != View.VISIBLE;
            logView.setVisibility(show ? View.VISIBLE : View.GONE);
            logToggle.setText(show ? "Hide log" : "Show log");
            update();
        });
        page.addView(logToggle, fullWidth(dp(44)));
        logView = text("", 11, cSub, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setVisibility(View.GONE);
        logView.setPadding(dp(4), dp(10), dp(4), 0);
        logView.setTextIsSelectable(true);
        page.addView(logView);

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.addView(page);
        setContentView(sv);
        getWindow().setStatusBarColor(cBg);        // the full build (targetSdk 22) is not edge-to-edge: match the bars to the page
        getWindow().setNavigationBarColor(cBg);
        WindowInsetsController wic = getWindow().getInsetsController();   // dark icons on the light theme
        if (wic != null) {
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            wic.setSystemBarsAppearance(night ? 0 : light, light);
        }

        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);

        handleExtras(getIntent());
        // adb: am start -n io.github.drakfix.g2fancurve/.MainActivity --ez start true   (same as the Start button)
        if (getIntent().getBooleanExtra("start", false)) fanToggle.performClick();
    }

    // ---------- view helpers ----------
    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable();
        g.setColor(cCard);
        g.setCornerRadius(dp(16));
        g.setStroke(dp(1), cLine);
        c.setBackground(g);
        c.setPadding(dp(16), dp(14), dp(16), dp(16));
        return c;
    }

    private void placeCard(LinearLayout cols, LinearLayout c, boolean land, boolean first) {
        LinearLayout.LayoutParams lp = land
                ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)   // same height as the other card
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        if (land) { if (first) lp.rightMargin = dp(6); else lp.leftMargin = dp(6); }
        cols.addView(c, lp);
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private LinearLayout.LayoutParams tileParams(boolean gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (gap) lp.leftMargin = dp(8);
        return lp;
    }

    /** A temperature tile: big number, small label; the number is coloured by update(). */
    private LinearLayout stat(String label, TextView value) {
        LinearLayout t = new LinearLayout(this);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        GradientDrawable g = new GradientDrawable();
        g.setColor(cTile);
        g.setCornerRadius(dp(12));
        t.setBackground(g);
        t.setPadding(dp(6), dp(10), dp(6), dp(10));
        value.setText("–");
        value.setTextSize(28);
        value.setTextColor(cText);
        value.setTypeface(Typeface.DEFAULT_BOLD);
        value.setGravity(Gravity.CENTER);
        t.addView(value);
        TextView l = text(label, 12, cSub, false);
        l.setGravity(Gravity.CENTER);
        t.addView(l);
        return t;
    }

    private LinearLayout switchRow(String label, Switch sw) {
        LinearLayout r = row();
        r.addView(text(label, 16, cText, false), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sw.setThumbTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{cAccent, cSub}));
        sw.setTrackTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{(cAccent & 0x00FFFFFF) | 0x66000000, cLine}));
        r.addView(sw);
        return r;
    }

    private LinearLayout.LayoutParams fullWidth(int height) {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height);
    }

    private TextView pill() {
        TextView t = text("", 12, cAccent, true);
        t.setPadding(dp(10), dp(3), dp(10), dp(3));
        return t;
    }

    private void setPill(TextView t, String s, boolean active) {
        int c = active ? cAccent : cSub;
        t.setText(s);
        t.setTextColor(c);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(12));
        g.setColor((c & 0x00FFFFFF) | 0x26000000);
        t.setBackground(g);
    }

    private Button button(String label, boolean filled) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(filled ? cOnAccent : cAccent);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(12));
        if (filled) g.setColor(cAccent); else { g.setColor(Color.TRANSPARENT); g.setStroke(dp(1), cAccent); }
        b.setBackground(new RippleDrawable(ColorStateList.valueOf((cAccent & 0x00FFFFFF) | 0x33000000), g, null));
        b.setStateListAnimator(null);
        return b;
    }

    /** Battery level bar with a tick at the charge limit. */
    private class Meter extends View {
        int level, limit = ChargeLimiter.limit(MainActivity.this);
        boolean limitOn;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Meter(Context c) { super(c); }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), bh = dp(12), top = (getHeight() - bh) / 2f, r = bh / 2f;
            p.setColor((cSub & 0x00FFFFFF) | 0x40000000);
            c.drawRoundRect(new RectF(0, top, w, top + bh), r, r, p);
            p.setColor(level < ChargeLimiter.FLOOR ? cHot : cAccent);
            c.drawRoundRect(new RectF(0, top, Math.max(bh, w * level / 100f), top + bh), r, r, p);
            if (limitOn) {
                p.setColor(cText);
                float x = Math.min(w - dp(2), Math.max(dp(2), w * limit / 100f));
                float d = getResources().getDisplayMetrics().density;
                c.drawRoundRect(new RectF(x - 1.5f * d, 0, x + 1.5f * d, getHeight()), d, d, p);
            }
        }
    }

    // ---------- behaviour ----------
    @Override protected void onNewIntent(Intent in) { super.onNewIntent(in); setIntent(in); handleExtras(in); }

    /** adb: am start --activity-single-top -n io.github.drakfix.g2fancurve/.MainActivity --ei limit 80 --ez limiter true [--ez once true] */
    private void handleExtras(Intent in) {
        if (in.hasExtra("limit") || in.hasExtra("limiter") || in.hasExtra("once")) FanService.logStatic(this, "ui: charge-limit extras " + in.getExtras());
        if (in.hasExtra("limit")) { ChargeLimiter.setLimit(this, in.getIntExtra("limit", ChargeLimiter.DEF_PCT)); limSeek.setProgress((ChargeLimiter.limit(this) - ChargeLimiter.MIN_PCT) / 5); limiterChanged(); }
        if (in.hasExtra("limiter")) { limSwitch.setChecked(in.getBooleanExtra("limiter", false)); }
        if (in.getBooleanExtra("once", false)) limOnce.performClick();
    }

    /** Tell the service the charge-limit settings changed (starts it if needed). */
    private void limiterChanged() {
        if (ChargeLimiter.isOn(this) || FanService.running)
            startForegroundService(new Intent(this, FanService.class).setAction(FanService.ACTION_LIMITER));
        ChargeTileService.refresh(this);
    }

    @Override protected void onResume() { super.onResume(); h.post(refresh); }
    @Override protected void onPause() { super.onPause(); h.removeCallbacks(refresh); }

    private static String cap(String s) { return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    /** Colour a temperature: normal, amber from `warn`, red from `hot` (°C). */
    private void temp(TextView t, float c, boolean decimal, float warn, float hot) {
        t.setText(c <= 0 ? "–" : String.format(Locale.US, decimal ? "%.1f°" : "%.0f°", c));
        t.setTextColor(c >= hot ? cHot : c >= warn ? cWarn : cText);
    }

    private void update() {
        // fan curve
        String fs;
        if (FanService.running) fs = FanService.status;
        else fs = FanService.isEnabled(this) ? "Enabled, not running" : "Stopped";
        String[] p = fs.split(" · ", 2);
        fanBig.setText(p[0]);
        boolean temps = p[0].startsWith("Fan ") && p.length > 1;   // the temperatures are shown as tiles
        fanSub.setText(p.length > 1 && !temps ? cap(p[1]) : "");
        fanSub.setVisibility(fanSub.getText().length() > 0 ? View.VISIBLE : View.GONE);
        if (FanService.curveOn && FanService.inControl && FanService.fanBlocked) setPill(fanPill, "No access", false);
        else if (FanService.curveOn) setPill(fanPill, FanService.inControl ? "In control" : "Stock control", FanService.inControl);
        else setPill(fanPill, "Off", false);
        fanToggle.setText(FanService.curveOn ? (full ? "Stop (back to Smart)" : "Stop") : "Start curve");

        // temperatures and battery (read directly, so they show with the curve stopped too)
        Intent bi = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int level = 0, bt = 0;
        if (bi != null) {
            level = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / Math.max(1, bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
            bt = bi.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        }
        temp(tSoc, FanService.socTemp() / 1000f, false, 55, 70);
        temp(tSkin, FanService.skinTemp() / 1000f, false, 41, 46);
        temp(tBatt, bt / 10f, true, 37, 39);
        battBig.setText(level + "%");
        battBig.setTextColor(level < ChargeLimiter.FLOOR ? cHot : cText);
        meter.level = level;
        meter.limit = ChargeLimiter.limit(this);
        meter.limitOn = ChargeLimiter.isOn(this);
        meter.invalidate();

        // charge limit
        boolean on = ChargeLimiter.isOn(this);
        syncing = true;
        if (limSwitch.isChecked() != on) limSwitch.setChecked(on);
        if (keepSwitch != null && keepSwitch.isChecked() != FanService.keepOnCharger(this)) keepSwitch.setChecked(FanService.keepOnCharger(this));
        syncing = false;
        String ls = FanService.limiterStatus;
        if (!on) {
            limBig.setText("Limit off");
            limSub.setText("Charging is left to Retroid");
            setPill(limPill, "Off", false);
        } else if (!FanService.running || ls.isEmpty()) {
            limBig.setText("Starting…");
            limSub.setText("");
            setPill(limPill, "On", true);
        } else {
            String body = ChargeLimiter.body(ls), extra = "";
            int open = body.indexOf(" (");
            if (open > 0) { extra = body.substring(open + 2).replace(")", ""); body = body.substring(0, open); }
            int dot = body.indexOf(" · ");
            if (dot > 0) { extra = body.substring(dot + 3) + (extra.isEmpty() ? "" : " · " + extra); body = body.substring(0, dot); }
            if (body.startsWith("waiting") || body.startsWith("charging (")) extra = "";   // the battery level is shown above
            limBig.setText(cap(body));
            limSub.setText(cap(extra));
            String st = ChargeLimiter.shortState(ls);
            setPill(limPill, st.isEmpty() ? "On" : st, true);
        }
        limSub.setVisibility(limSub.getText().length() > 0 ? View.VISIBLE : View.GONE);
        healthView.setText(ChargeLimiter.health());
        healthView.setVisibility(healthView.getText().length() > 0 ? View.VISIBLE : View.GONE);

        // log
        if (logView.getVisibility() == View.VISIBLE) {
            ArrayDeque<String> tail = new ArrayDeque<>();
            try (BufferedReader r = new BufferedReader(new FileReader(FanService.logFile(this)))) {
                String l;
                while ((l = r.readLine()) != null) { tail.addFirst(l); if (tail.size() > 60) tail.removeLast(); }
            } catch (Exception ignored) { }
            logView.setText(String.join("\n", tail));
        }
    }
}
