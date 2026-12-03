package io.github.drakfix.g2fancurve;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.ArrayDeque;

/** Small status screen: current state, start/stop, and the tail of the log. */
public class MainActivity extends Activity {
    private TextView statusView, logView, limLabel, healthView;
    private SeekBar limSeek;
    private CheckBox limOnBox;
    private Button limOnce;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override public void run() { update(); h.postDelayed(this, 2000); }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        // Android 15 draws apps edge-to-edge: pad for the status/navigation bars and cutout.
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets i = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(pad + i.left, pad + i.top, pad + i.right, pad + i.bottom);
            return WindowInsets.CONSUMED;
        });

        TextView title = new TextView(this);
        title.setText("G2 Fan Curve");   // fan curve + charge limit
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setTextSize(20);
        root.addView(statusView);

        boolean full = FanService.canWriteMode(this);
        String curve = "• Curve: fan off until ~47 °C SoC or 41 °C skin, then 12–50%; up to 70% only above 50 °C skin\n"
                + "• Battery: 50% from 37 °C, 70% at 39 °C\n";
        TextView help = new TextView(this);
        help.setText(full
                ? "Switch it with the \"Fan curve\" quick-settings tile (or the buttons below).\n" + curve
                  + "• Stop puts Retroid's previous fan mode (Smart) back. Picking any mode on Retroid's own fan tile "
                  + "also hands control to Retroid; picking Off there gives it back to the curve."
                : "Retroid's quick-settings Fan tile is the switch: set it to Off and this curve runs the fan; "
                  + "any other mode = stock Retroid control. Tap Start once; it then starts by itself after reboots.\n"
                  + curve
                  + "• Plugging in a charger makes Retroid switch the tile to Smart — set it back to Off to keep the curve.\n"
                  + "• Stop turns the curve off and leaves the fan at 24% — then set the Fan tile to Smart.");
        help.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(help);

        LinearLayout row = new LinearLayout(this);
        Button start = new Button(this);
        start.setText("Start curve");
        start.setOnClickListener(v -> {
            FanService.setEnabled(this, true);
            startForegroundService(new Intent(this, FanService.class).putExtra(FanService.EXTRA_TAKE_OVER, true));
        });
        Button stop = new Button(this);
        stop.setText(full ? "Stop (back to Smart)" : "Stop");
        stop.setOnClickListener(v -> {
            FanService.setEnabled(this, false);
            if (FanService.running)
                startService(new Intent(this, FanService.class).setAction(FanService.ACTION_STOP));
        });
        row.addView(start);
        row.addView(stop);
        root.addView(row);

        CheckBox charger = new CheckBox(this);
        charger.setText("Keep the curve when a charger is plugged in (otherwise Retroid's Smart takes over while charging)");
        charger.setChecked(FanService.keepOnCharger(this));
        charger.setOnCheckedChangeListener((v, on) -> FanService.setKeepOnCharger(this, on));
        if (full) root.addView(charger);

        // ---- charge limiter ----
        TextView limTitle = new TextView(this);
        limTitle.setText("Charge limit");
        limTitle.setTextSize(18);
        limTitle.setTypeface(Typeface.DEFAULT_BOLD);
        limTitle.setPadding(0, pad, 0, 0);
        root.addView(limTitle);
        TextView limHelp = new TextView(this);
        limHelp.setText("Holds the battery at the limit while a charger is plugged in (bypass: the charger powers the console). "
                + "Retroid normally charges to 100% whenever the screen is off; this stops that. Below 20% it always charges.");
        root.addView(limHelp);
        limLabel = new TextView(this);
        limLabel.setTextSize(16);
        SeekBar sb = new SeekBar(this);
        limSeek = sb;
        sb.setMax((ChargeLimiter.MAX_PCT - ChargeLimiter.MIN_PCT) / 5);
        sb.setProgress((ChargeLimiter.limit(this) - ChargeLimiter.MIN_PCT) / 5);
        CheckBox limOn = new CheckBox(this);
        limOnBox = limOn;
        limOn.setChecked(ChargeLimiter.isOn(this));
        limOn.setOnCheckedChangeListener((v, on) -> { ChargeLimiter.setOn(this, on); limiterChanged(); });
        limOn.setText("Limit charging");
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                limLabel.setText("Limit: " + (ChargeLimiter.MIN_PCT + p * 5) + "%");
                if (user) ChargeLimiter.setLimit(MainActivity.this, ChargeLimiter.MIN_PCT + p * 5);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { limiterChanged(); }
        });
        limLabel.setText("Limit: " + ChargeLimiter.limit(this) + "%");
        Button once = new Button(this);
        limOnce = once;
        once.setText("Charge to 100% once");
        once.setOnClickListener(v -> {
            ChargeLimiter.setOnce(this, true);
            if (!ChargeLimiter.isOn(this)) limOn.setChecked(true); else limiterChanged();
        });
        root.addView(limOn);
        root.addView(limLabel);
        root.addView(sb);
        root.addView(once);
        healthView = new TextView(this);
        healthView.setText(ChargeLimiter.health());
        root.addView(healthView);

        logView = new TextView(this);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextSize(11);
        logView.setPadding(0, pad, 0, 0);
        ScrollView sv = new ScrollView(this);
        sv.addView(logView);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);

        handleExtras(getIntent());
        // adb: am start -n io.github.drakfix.g2fancurve/.MainActivity --ez start true   (same as the Start button)
        if (getIntent().getBooleanExtra("start", false)) start.performClick();
    }

    @Override protected void onNewIntent(Intent in) { super.onNewIntent(in); setIntent(in); handleExtras(in); }

    /** adb: am start --activity-single-top -n io.github.drakfix.g2fancurve/.MainActivity --ei limit 80 --ez limiter true [--ez once true] */
    private void handleExtras(Intent in) {
        if (in.hasExtra("limit") || in.hasExtra("limiter") || in.hasExtra("once")) FanService.logStatic(this, "ui: charge-limit extras " + in.getExtras());
        if (in.hasExtra("limit")) { ChargeLimiter.setLimit(this, in.getIntExtra("limit", ChargeLimiter.DEF_PCT)); limSeek.setProgress((ChargeLimiter.limit(this) - ChargeLimiter.MIN_PCT) / 5); limiterChanged(); }
        if (in.hasExtra("limiter")) { limOnBox.setChecked(in.getBooleanExtra("limiter", false)); }
        if (in.getBooleanExtra("once", false)) limOnce.performClick();
    }

    /** Tell the service the charge-limit settings changed (starts it if needed). */
    private void limiterChanged() {
        if (ChargeLimiter.isOn(this) || FanService.running)
            startForegroundService(new Intent(this, FanService.class).setAction(FanService.ACTION_LIMITER));
    }

    @Override protected void onResume() { super.onResume(); h.post(refresh); }
    @Override protected void onPause() { super.onPause(); h.removeCallbacks(refresh); }

    private void update() {
        String state = FanService.running ? FanService.composite() : (FanService.isEnabled(this) ? "Enabled, not running" : "Stopped");
        statusView.setText(state);
        healthView.setText(ChargeLimiter.health());
        ArrayDeque<String> tail = new ArrayDeque<>();
        try (BufferedReader r = new BufferedReader(new FileReader(FanService.logFile(this)))) {
            String l;
            while ((l = r.readLine()) != null) { tail.addFirst(l); if (tail.size() > 40) tail.removeLast(); }
        } catch (Exception ignored) { }
        logView.setText(String.join("\n", tail));
    }
}
