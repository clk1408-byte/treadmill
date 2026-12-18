package ca.clk.treadmill;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

@SuppressLint({"MissingPermission", "SetTextI18n"})
public final class MainActivity extends Activity {
    // colours
    static final int BG = 0xFF101214, CARD = 0xFF1C2026, TEXT = 0xFFF2F4F5, DIM = 0xFF9AA3AB;
    static final int GREEN = 0xFF2BB673, ORANGE = 0xFFFC4C02, RED = 0xFFE5484D, BLUE = 0xFF3B82F6, GREY = 0xFF2E343B;

    enum Screen { HOME, LIVE, SUMMARY, HISTORY, SETTINGS }

    private Screen screen = Screen.HOME;
    private FrameLayout root;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable updater;          // refreshes the numbers on the current screen
    private File summaryFile;          // workout shown on the summary screen
    private boolean summaryFresh;      // summary of a run that just ended
    private volatile String uploadStatus = "";
    private boolean uploading;

    // ---- lifecycle ----

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        setContentView(root);
        handleStravaCallback(getIntent());
        if (!hasPermissions()) requestPermissions(neededPermissions(), 1);
        showHome();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleStravaCallback(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        checkUnfinishedRun();
        ensureService();
        handler.post(refresh);
    }

    @Override
    protected void onStop() {
        super.onStop();
        handler.removeCallbacks(refresh);
        WorkoutService s = WorkoutService.instance;
        // Not recording: let the Bluetooth connections go so the treadmill is free for other apps.
        if (s != null && s.phase == WorkoutService.Phase.IDLE && !isChangingConfigurations()) {
            WorkoutService.send(this, WorkoutService.ACTION_SHUTDOWN);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (hasPermissions()) ensureService();
        else toast("The app needs Bluetooth (\"Nearby devices\") permission to talk to the treadmill.");
        render();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        WorkoutService s = WorkoutService.instance;
        boolean active = s != null && s.phase != WorkoutService.Phase.IDLE;
        if (screen == Screen.LIVE && active) moveTaskToBack(true);
        else if (screen != Screen.HOME) showHome();
        else super.onBackPressed();
    }

    // ---- permissions and the background service ----

    private String[] neededPermissions() {
        List<String> p = new ArrayList<>();
        p.add(Manifest.permission.BLUETOOTH_SCAN);
        p.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS);
        return p.toArray(new String[0]);
    }

    private boolean hasPermissions() {
        return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void ensureService() {
        if (!hasPermissions()) return;
        SharedPreferences p = Store.prefs(this);
        boolean any = !p.getString("treadmill_addr", "").isEmpty() || !p.getString("strap_addr", "").isEmpty();
        if (any || WorkoutService.instance != null) WorkoutService.send(this, WorkoutService.ACTION_CONNECT);
    }

    private void checkUnfinishedRun() {
        File j = Store.activeJournal(this);
        WorkoutService s = WorkoutService.instance;
        if (!j.exists() || (s != null && s.phase != WorkoutService.Phase.IDLE)) return;
        Workout w;
        try { w = Workout.load(j); } catch (Exception e) { j.delete(); return; }
        if (w.samples.size() < 10) { j.delete(); return; }
        new AlertDialog.Builder(this)
                .setTitle("Unfinished run found")
                .setMessage(Workout.hms(w.movingS) + " · " + Workout.km(w.distM) + " km were saved before the app stopped.\n\n"
                        + "If you're still on the treadmill, continue recording.")
                .setCancelable(false)
                .setPositiveButton("Continue recording", (d, x) -> {
                    WorkoutService.send(this, WorkoutService.ACTION_RECOVER);
                    showLive();
                })
                .setNeutralButton("Save it", (d, x) -> {
                    File f = Store.finishJournal(this);
                    if (f != null) showSummary(f, true);
                })
                .setNegativeButton("Discard", (d, x) -> new AlertDialog.Builder(this)
                        .setMessage("Delete this unfinished run?")
                        .setPositiveButton("Delete", (d2, x2) -> j.delete())
                        .setNegativeButton("Keep", (d2, x2) -> checkUnfinishedRun())
                        .show())
                .show();
    }

    /** Twice a second: follow the service (new run, finished run) and refresh the numbers. */
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            WorkoutService s = WorkoutService.instance;
            if (s != null) {
                if (s.justFinished != null) {
                    File f = s.justFinished;
                    s.justFinished = null;
                    uploadStatus = "";
                    showSummary(f, true);
                } else if (s.phase != WorkoutService.Phase.IDLE && screen == Screen.HOME) {
                    showLive();
                } else if (s.phase == WorkoutService.Phase.IDLE && screen == Screen.LIVE) {
                    if (!s.message.isEmpty()) toast(s.message);
                    showHome();
                }
            }
            if (updater != null) updater.run();
            handler.postDelayed(this, 500);
        }
    };

    // ---- screens ----

    private void render() {
        switch (screen) {
            case LIVE: showLive(); break;
            case SUMMARY: if (summaryFile != null) showSummary(summaryFile, summaryFresh); else showHome(); break;
            case HISTORY: showHistory(); break;
            case SETTINGS: showSettings(); break;
            default: showHome(); break;
        }
    }

    private LinearLayout page(Screen s) {
        screen = s;
        updater = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root.removeAllViews();
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        LinearLayout col = vbox();
        col.setPadding(dp(16), dp(20), dp(16), dp(24));
        sv.addView(col);
        root.addView(sv);
        return col;
    }

    // HOME: devices and the workout to start
    private void showHome() {
        LinearLayout col = page(Screen.HOME);
        col.addView(text("Treadmill", 28, TEXT, true));
        SharedPreferences p = Store.prefs(this);

        LinearLayout devices = card(col, "Devices");
        final TextView treadStatus = text("", 15, DIM, false);
        final TextView strapStatus = text("", 15, DIM, false);
        devices.addView(deviceRow("Treadmill", treadStatus,
                p.getString("treadmill_addr", "").isEmpty() ? "Find" : "Change", v -> pickDevice(true)));
        devices.addView(deviceRow("Heart-rate strap", strapStatus,
                p.getString("strap_addr", "").isEmpty() ? "Find" : "Change", v -> pickDevice(false)));
        final TextView liveLine = text("", 15, DIM, false);
        liveLine.setPadding(0, dp(8), 0, 0);
        devices.addView(liveLine);

        LinearLayout plan = card(col, "Workout");
        final Switch control = new Switch(this);
        control.setText("App controls the treadmill");
        control.setTextColor(TEXT);
        control.setTextSize(16);
        control.setChecked(p.getBoolean("plan_control", true));
        plan.addView(control);
        final TextView controlHelp = text("", 13, DIM, false);
        controlHelp.setPadding(0, dp(2), 0, dp(10));
        plan.addView(controlHelp);

        final EditText minutes = number(p.getInt("plan_min", 45) + "", false);
        final EditText speed = number(fmt1(p.getFloat("plan_speed", 8.0f)), true);
        final EditText incline = number(fmt1(p.getFloat("plan_incline", 1.0f)), true);
        plan.addView(field("Time (minutes)", minutes));
        final View speedRow = field("Speed (km/h)", speed);
        final View inclineRow = field("Incline (%)", incline);
        plan.addView(speedRow);
        plan.addView(inclineRow);

        CompoundButton.OnCheckedChangeListener onMode = (b, on) -> {
            speedRow.setVisibility(on ? View.VISIBLE : View.GONE);
            inclineRow.setVisibility(on ? View.VISIBLE : View.GONE);
            controlHelp.setText(on
                    ? "The app starts the belt, sets speed and incline, and stops it when the time is up."
                    : "You run the treadmill from its console; the app records. Time 0 = no limit.");
        };
        control.setOnCheckedChangeListener(onMode);
        onMode.onCheckedChanged(control, control.isChecked());

        final TextView msg = text("", 14, ORANGE, false);
        msg.setPadding(0, dp(8), 0, 0);
        plan.addView(msg);

        Button start = button("Start", GREEN, v -> {
            boolean ctl = control.isChecked();
            int min = parseInt(minutes.getText().toString(), -1);
            double spd = parseDouble(speed.getText().toString(), -1);
            double inc = parseDouble(incline.getText().toString(), Double.NaN);
            WorkoutService s = WorkoutService.instance;
            if (s == null || !s.treadReady()) { msg.setText("The treadmill isn't connected yet. Turn it on and press a button on the console."); return; }
            if (min < 0 || (ctl && min == 0)) { msg.setText("Enter the time in minutes."); return; }
            if (ctl) {
                double[] r = s.speedRange;
                if (spd <= 0 || (r != null && (spd < r[0] || spd > r[1]))) {
                    msg.setText("Enter a speed" + (r != null ? " between " + fmt1(r[0]) + " and " + fmt1(r[1]) + " km/h." : ".")); return;
                }
                double[] ir = s.inclineRange;
                if (Double.isNaN(inc) || (ir != null && (inc < ir[0] || inc > ir[1]))) {
                    msg.setText("Enter an incline" + (ir != null ? " between " + fmt1(ir[0]) + " and " + fmt1(ir[1]) + " %." : ".")); return;
                }
            }
            Store.prefs(this).edit().putBoolean("plan_control", ctl).putInt("plan_min", min)
                    .putFloat("plan_speed", (float) Math.max(spd, 0)).putFloat("plan_incline", (float) (Double.isNaN(inc) ? 0 : inc)).apply();
            Intent i = new Intent(this, WorkoutService.class).setAction(WorkoutService.ACTION_START)
                    .putExtra(WorkoutService.EXTRA_CONTROL, ctl)
                    .putExtra(WorkoutService.EXTRA_DURATION, min * 60)
                    .putExtra(WorkoutService.EXTRA_SPEED, Math.max(spd, 0))
                    .putExtra(WorkoutService.EXTRA_INCLINE, Double.isNaN(inc) ? 0 : inc);
            startForegroundService(i);
            showLive();
        });
        start.setTextSize(20);
        start.setMinHeight(dp(60));
        plan.addView(start, matchWrap(dp(12)));

        LinearLayout row = hbox();
        row.addView(button("History", GREY, v -> showHistory()), weight(dp(4)));
        row.addView(button("Settings", GREY, v -> showSettings()), weight(dp(4)));
        col.addView(row, matchWrap(dp(16)));

        updater = () -> {
            WorkoutService s = WorkoutService.instance;
            SharedPreferences pr = Store.prefs(this);
            treadStatus.setText(deviceStatus(pr.getString("treadmill_name", ""), pr.getString("treadmill_addr", ""),
                    s == null ? null : s.tread, null));
            strapStatus.setText(deviceStatus(pr.getString("strap_name", ""), pr.getString("strap_addr", ""),
                    s == null ? null : s.strap, s != null && s.hr > 0 ? "♥ " + s.hr : null));
            if (s != null && s.treadReady()) {
                liveLine.setText("Belt " + fmtOr(s.speed, "0.0") + " km/h · incline " + fmtOr(s.incline, "–") + " %");
            } else {
                liveLine.setText(hasPermissions() ? "" : "Allow \"Nearby devices\" so the app can use Bluetooth.");
            }
            if (s != null && !s.message.isEmpty() && msg.getText().length() == 0) msg.setText(s.message);
        };
        updater.run();
    }

    private String deviceStatus(String name, String addr, GattLink link, String extra) {
        if (addr.isEmpty()) return "Not set up";
        String n = name.isEmpty() ? addr : name;
        if (link == null) return n;
        if (link.state == GattLink.READY) return "Connected" + (extra != null ? " · " + extra : "") + "\n" + n;
        return "Looking for it…\n" + n;
    }

    // LIVE: the run in progress
    private void showLive() {
        LinearLayout col = page(Screen.LIVE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        final TextView status = text("", 16, DIM, true);
        col.addView(status);
        final TextView time = text("0:00", 72, TEXT, true);
        time.setGravity(Gravity.CENTER);
        col.addView(time, matchWrap(dp(4)));
        final TextView sub = text("", 15, DIM, false);
        sub.setGravity(Gravity.CENTER);
        col.addView(sub);

        final TextView dist = bigValue(), pace = bigValue(), spd = bigValue(), inc = bigValue(), hr = bigValue();
        hr.setTextColor(RED);
        LinearLayout g1 = hbox();
        g1.addView(tile("Distance (km)", dist), weight(dp(4)));
        g1.addView(tile("Pace (/km)", pace), weight(dp(4)));
        col.addView(g1, matchWrap(dp(16)));
        LinearLayout g2 = hbox();
        g2.addView(tile("Speed (km/h)", spd), weight(dp(4)));
        g2.addView(tile("Incline (%)", inc), weight(dp(4)));
        col.addView(g2, matchWrap(dp(4)));
        col.addView(tile("Heart rate", hr), matchWrap(dp(8)));

        LinearLayout ctl = hbox();
        ctl.addView(button("Speed −", GREY, v -> svc(s -> s.changeSpeed(-1))), weight(dp(3)));
        ctl.addView(button("Speed +", GREY, v -> svc(s -> s.changeSpeed(1))), weight(dp(3)));
        ctl.addView(button("Incline −", GREY, v -> svc(s -> s.changeIncline(-1))), weight(dp(3)));
        ctl.addView(button("Incline +", GREY, v -> svc(s -> s.changeIncline(1))), weight(dp(3)));
        col.addView(ctl, matchWrap(dp(12)));

        final TextView msg = text("", 14, ORANGE, false);
        msg.setPadding(0, dp(8), 0, 0);
        col.addView(msg);

        LinearLayout actions = hbox();
        final Button pause = button("Pause", BLUE, v -> {
            WorkoutService s = WorkoutService.instance;
            if (s == null) return;
            WorkoutService.send(this, s.phase == WorkoutService.Phase.PAUSED && s.manualPause
                    ? WorkoutService.ACTION_RESUME : WorkoutService.ACTION_PAUSE);
        });
        Button finish = button("Finish", RED, v -> new AlertDialog.Builder(this)
                .setMessage("Finish and save this run?")
                .setPositiveButton("Finish", (d, x) -> WorkoutService.send(this, WorkoutService.ACTION_FINISH))
                .setNegativeButton("Keep going", null)
                .show());
        actions.addView(pause, weight(dp(4)));
        actions.addView(finish, weight(dp(4)));
        col.addView(actions, matchWrap(dp(16)));
        TextView note = text("You can switch to Zoom or any other app. Recording continues; tap the notification to come back.", 13, DIM, false);
        note.setPadding(0, dp(12), 0, 0);
        col.addView(note);

        updater = () -> {
            WorkoutService s = WorkoutService.instance;
            if (s == null) { status.setText("Starting…"); return; }
            switch (s.phase) {
                case ARMED: status.setText(s.controlMode ? "STARTING THE BELT…" : "WAITING FOR THE BELT TO MOVE"); break;
                case RECORDING: status.setText("● RECORDING"); break;
                case PAUSED: status.setText(s.manualPause ? "PAUSED" : "PAUSED · belt stopped"); break;
                default: status.setText(""); break;
            }
            status.setTextColor(s.phase == WorkoutService.Phase.RECORDING ? GREEN : DIM);
            time.setText(Workout.hms(s.movingS));
            sub.setText(s.planS > 0 ? "of " + Workout.hms(s.planS) + " · " + Workout.hms(s.planS - s.movingS) + " left" : "");
            dist.setText(Workout.km(s.distM));
            pace.setText(Workout.pace(s.speed));
            spd.setText(fmtOr(s.speed, "0.0") + (s.controlMode && !Double.isNaN(s.targetSpeed) && Math.abs(s.targetSpeed - nz(s.speed)) > 0.05
                    ? " → " + fmt1(s.targetSpeed) : ""));
            inc.setText(fmtOr(s.incline, "–") + (!Double.isNaN(s.targetIncline) && Math.abs(s.targetIncline - nz(s.incline)) > 0.05
                    ? " → " + fmt1(s.targetIncline) : ""));
            hr.setText(s.hr > 0 ? "♥ " + s.hr : (s.strap == null ? "No strap" : "–"));
            pause.setText(s.phase == WorkoutService.Phase.PAUSED && s.manualPause ? "Resume" : "Pause");
            String m = s.message;
            if (!s.treadReady()) m = "Treadmill disconnected. Reconnecting… (the run is kept)";
            msg.setText(m);
        };
        updater.run();
    }

    private interface SvcAction { void run(WorkoutService s); }

    private void svc(SvcAction a) {
        WorkoutService s = WorkoutService.instance;
        if (s != null) a.run(s);
    }

    // SUMMARY: one saved run, with the Strava choice
    private void showSummary(final File f, final boolean fresh) {
        summaryFile = f;
        summaryFresh = fresh;
        LinearLayout col = page(Screen.SUMMARY);
        Workout w;
        try { w = Workout.load(f); } catch (Exception e) { toast("Couldn't open that run"); showHome(); return; }
        final JSONObject meta = Store.meta(f);
        cacheSummary(f, w, meta);

        col.addView(text(fresh ? "Run saved" : "Run", 15, GREEN, true));
        col.addView(text(dateText(w.startMs), 24, TEXT, true));

        LinearLayout g1 = hbox();
        g1.addView(tile("Distance (km)", value(Workout.km(w.distM))), weight(dp(4)));
        g1.addView(tile("Time", value(Workout.hms(w.movingS))), weight(dp(4)));
        col.addView(g1, matchWrap(dp(16)));
        LinearLayout g2 = hbox();
        g2.addView(tile("Avg pace (/km)", value(Workout.pace(w.avgSpeedKmh()))), weight(dp(4)));
        g2.addView(tile("Avg heart rate", value(w.avgHr > 0 ? w.avgHr + " (max " + w.maxHr + ")" : "–")), weight(dp(4)));
        col.addView(g2, matchWrap(dp(4)));
        LinearLayout g3 = hbox();
        g3.addView(tile("Avg speed (km/h)", value(fmt1(w.avgSpeedKmh()))), weight(dp(4)));
        g3.addView(tile("Climb (m)", value(String.valueOf(Math.round(w.ascentM)))), weight(dp(4)));
        col.addView(g3, matchWrap(dp(4)));
        if (w.planControl()) {
            TextView pl = text("Plan: " + (w.planDurationS() / 60) + " min at " + fmt1(w.planSpeed()) + " km/h, "
                    + fmt1(w.planIncline()) + "% incline", 14, DIM, false);
            pl.setPadding(0, dp(10), 0, 0);
            col.addView(pl);
        }

        LinearLayout strava = card(col, "Strava");
        final long activityId = meta.optLong("strava_id", 0);
        final TextView st = text("", 15, DIM, false);
        strava.addView(st);
        if (activityId != 0) {
            st.setText("✓ On Strava");
            st.setTextColor(GREEN);
            strava.addView(button("Open on Strava", ORANGE, v -> startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.strava.com/activities/" + activityId)))), matchWrap(dp(8)));
        } else {
            st.setText(uploading ? uploadStatus : (uploadStatus.isEmpty() ? "Not uploaded" : uploadStatus));
            final Workout run = w;
            Button up = button("Upload to Strava", ORANGE, v -> upload(f, run));
            up.setEnabled(!uploading);
            strava.addView(up, matchWrap(dp(8)));
            if (fresh) strava.addView(button("Don't upload", GREY, v -> { uploadStatus = ""; showHome(); }), matchWrap(dp(8)));
        }

        LinearLayout more = card(col, "More");
        final Workout run = w;
        more.addView(button("Save FIT file to Downloads", GREY, v -> saveFit(run)), matchWrap(0));
        more.addView(button("Delete this run", GREY, v -> new AlertDialog.Builder(this)
                .setMessage("Delete this run from the phone?" + (activityId != 0 ? " (It stays on Strava.)" : ""))
                .setPositiveButton("Delete", (d, x) -> { Store.delete(f); showHistory(); })
                .setNegativeButton("Cancel", null).show()), matchWrap(dp(8)));
        col.addView(button("Done", GREEN, v -> { uploadStatus = ""; showHome(); }), matchWrap(dp(16)));

        updater = () -> { if (uploading) st.setText(uploadStatus); };
    }

    private void cacheSummary(File f, Workout w, JSONObject meta) {
        try {
            if (meta.optLong("start", 0) == 0) {
                meta.put("start", w.startMs);
                meta.put("dist", w.distM);
                meta.put("moving", w.movingS);
                Store.saveMeta(f, meta);
            }
        } catch (Exception ignored) { }
    }

    private void upload(final File f, final Workout w) {
        if (!Strava.configured(this) || !Strava.connected(this)) {
            new AlertDialog.Builder(this)
                    .setMessage("Connect your Strava account first (once). The run stays saved here, so you can upload it afterwards from History.")
                    .setPositiveButton("Go to Settings", (d, x) -> showSettings())
                    .setNegativeButton("Later", null).show();
            return;
        }
        if (uploading) return;
        uploading = true;
        uploadStatus = "Preparing…";
        showSummary(f, summaryFresh);
        final String name = runName(w.startMs);
        final String external = "treadmill-" + w.startMs + ".fit";
        final byte[] fit = FitWriter.encode(w, TimeZone.getDefault().getOffset(w.startMs) / 1000);
        new Thread(() -> {
            String result;
            long id = 0;
            try {
                id = Strava.upload(getApplicationContext(), fit, name, external, text -> uploadStatus = text);
                JSONObject meta = Store.meta(f);
                meta.put("strava_id", id);
                Store.saveMeta(f, meta);
                result = "✓ Uploaded";
            } catch (Exception e) {
                result = "Upload failed: " + e.getMessage();
            }
            final String r = result;
            runOnUiThread(() -> {
                uploading = false;
                uploadStatus = r;
                if (screen == Screen.SUMMARY && f.equals(summaryFile)) showSummary(f, summaryFresh);
                toast(r);
            });
        }).start();
    }

    private void saveFit(Workout w) {
        try {
            byte[] fit = FitWriter.encode(w, TimeZone.getDefault().getOffset(w.startMs) / 1000);
            String name = "treadmill-" + new SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.US).format(new Date(w.startMs)) + ".fit";
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, name);
            v.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
            v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Treadmill");
            Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (u == null) throw new IllegalStateException("no file");
            try (OutputStream o = getContentResolver().openOutputStream(u)) {
                if (o == null) throw new IllegalStateException("no file");
                o.write(fit);
            }
            toast("Saved to Downloads/Treadmill/" + name);
        } catch (Exception e) {
            toast("Couldn't save the file: " + e.getMessage());
        }
    }

    // HISTORY
    private void showHistory() {
        LinearLayout col = page(Screen.HISTORY);
        col.addView(text("History", 28, TEXT, true));
        List<File> list = Store.workouts(this);
        if (list.isEmpty()) {
            TextView t = text("No runs yet.", 16, DIM, false);
            t.setPadding(0, dp(16), 0, 0);
            col.addView(t);
        }
        for (final File f : list) {
            JSONObject m = Store.meta(f);
            long start = m.optLong("start", 0);
            double distM = m.optDouble("dist", -1);
            int moving = m.optInt("moving", -1);
            if (start == 0) {
                try {
                    Workout w = Workout.load(f);
                    cacheSummary(f, w, m);
                    start = w.startMs; distM = w.distM; moving = w.movingS;
                } catch (Exception e) { continue; }
            }
            LinearLayout row = vbox();
            row.setBackground(rounded(CARD));
            row.setPadding(dp(14), dp(12), dp(14), dp(12));
            row.addView(text(dateText(start), 16, TEXT, true));
            row.addView(text(Workout.km(distM) + " km · " + Workout.hms(moving)
                    + (m.optLong("strava_id", 0) != 0 ? "  ·  ✓ Strava" : "  ·  not on Strava"), 14, DIM, false));
            row.setOnClickListener(v -> showSummary(f, false));
            col.addView(row, matchWrap(dp(10)));
        }
        col.addView(button("Back", GREY, v -> showHome()), matchWrap(dp(20)));
    }

    // SETTINGS
    private void showSettings() {
        LinearLayout col = page(Screen.SETTINGS);
        col.addView(text("Settings", 28, TEXT, true));
        SharedPreferences p = Store.prefs(this);

        LinearLayout strava = card(col, "Strava");
        strava.addView(text(Strava.connected(this)
                ? "Connected" + (Strava.athlete(this).isEmpty() ? "" : " as " + Strava.athlete(this))
                : "Not connected", 16, Strava.connected(this) ? GREEN : DIM, true));
        TextView help = text("Uses your own Strava API app. Create it once at strava.com/settings/api "
                + "(any name and website; Authorization Callback Domain: localhost), then copy its Client ID and Client Secret here.", 13, DIM, false);
        help.setPadding(0, dp(6), 0, dp(6));
        strava.addView(help);
        final EditText id = input(p.getString("strava_client_id", ""), "Client ID", InputType.TYPE_CLASS_NUMBER);
        final EditText secret = input(p.getString("strava_client_secret", ""), "Client Secret",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        strava.addView(id);
        strava.addView(secret);
        strava.addView(button(Strava.connected(this) ? "Save and reconnect Strava" : "Connect Strava", ORANGE, v -> {
            String cid = id.getText().toString().trim(), cs = secret.getText().toString().trim();
            if (cid.isEmpty() || cs.isEmpty()) { toast("Enter the Client ID and Client Secret first."); return; }
            Store.prefs(this).edit().putString("strava_client_id", cid).putString("strava_client_secret", cs).apply();
            startActivity(new Intent(Intent.ACTION_VIEW, Strava.authorizeUri(this)));
        }), matchWrap(dp(8)));
        if (Strava.connected(this)) {
            strava.addView(button("Disconnect Strava", GREY, v -> { Strava.disconnect(this); showSettings(); }), matchWrap(dp(8)));
        }

        LinearLayout dev = card(col, "Devices");
        dev.addView(forgetRow("Treadmill", "treadmill"));
        dev.addView(forgetRow("Heart-rate strap", "strap"));

        LinearLayout phone = card(col, "Phone");
        PowerManager pm = getSystemService(PowerManager.class);
        boolean unrestricted = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        phone.addView(text(unrestricted ? "Battery: unrestricted ✓" : "Battery: optimized", 15, unrestricted ? GREEN : DIM, false));
        if (!unrestricted) {
            phone.addView(button("Let it run unrestricted in the background", GREY, v -> {
                try {
                    startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
                } catch (Exception e) {
                    startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                }
            }), matchWrap(dp(8)));
        }
        try {
            String ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            TextView vt = text("Version " + ver, 13, DIM, false);
            vt.setPadding(0, dp(16), 0, 0);
            col.addView(vt);
        } catch (Exception ignored) { }
        col.addView(button("Back", GREY, v -> showHome()), matchWrap(dp(16)));
    }

    private View forgetRow(String label, final String key) {
        SharedPreferences p = Store.prefs(this);
        String addr = p.getString(key + "_addr", "");
        String name = p.getString(key + "_name", "");
        TextView t = text(addr.isEmpty() ? "Not set up" : (name.isEmpty() ? addr : name + "\n" + addr), 14, DIM, false);
        return deviceRow(label, t, addr.isEmpty() ? null : "Forget", v -> {
            Store.prefs(this).edit().remove(key + "_addr").remove(key + "_name").apply();
            WorkoutService.send(this, WorkoutService.ACTION_CONNECT);
            showSettings();
        });
    }

    // ---- finding a treadmill or strap ----

    private void pickDevice(final boolean treadmill) {
        if (!hasPermissions()) { requestPermissions(neededPermissions(), 1); return; }
        BluetoothManager bm = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null) { toast("This phone has no Bluetooth."); return; }
        if (!adapter.isEnabled()) {
            startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            return;
        }
        WorkoutService s = WorkoutService.instance;
        if (s != null && s.phase != WorkoutService.Phase.IDLE) { toast("Finish the run first."); return; }
        final String key = treadmill ? "treadmill" : "strap";
        final String oldAddr = Store.prefs(this).getString(key + "_addr", "");
        final String oldName = Store.prefs(this).getString(key + "_name", "");
        final boolean[] picked = {false};
        // Let go of the current one: a connected device stops showing up in scans.
        Store.prefs(this).edit().remove(key + "_addr").remove(key + "_name").apply();
        if (s != null) WorkoutService.send(this, WorkoutService.ACTION_CONNECT);

        final BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) { toast("Bluetooth isn't ready. Try again."); return; }
        final List<BluetoothDevice> found = new ArrayList<>();
        final ArrayAdapter<String> names = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<String>());
        final ParcelUuid want = new ParcelUuid(treadmill ? Ftms.SERVICE : Ftms.HR_SERVICE);
        final ScanCallback cb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                BluetoothDevice d = r.getDevice();
                ScanRecord rec = r.getScanRecord();
                String name = rec != null && rec.getDeviceName() != null ? rec.getDeviceName() : d.getName();
                boolean match = rec != null && rec.getServiceUuids() != null && rec.getServiceUuids().contains(want);
                if (!match && name != null) {
                    String n = name.toUpperCase(Locale.US);
                    match = treadmill ? n.startsWith("HZ_") : (n.startsWith("HRM") || n.contains("HEART") || n.startsWith("POLAR"));
                }
                if (!match) return;
                for (BluetoothDevice x : found) if (x.getAddress().equals(d.getAddress())) return;
                found.add(d);
                names.add((name == null ? "Unnamed" : name) + "   (" + r.getRssi() + " dBm)");
            }
        };
        // A dialog can't show both a message and a list, so build the content by hand.
        LinearLayout box = vbox();
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(text(treadmill
                ? "Turn the treadmill on and press a button on the console. Close AT Zone and any other app using it. Tap it when it appears."
                : "Put the strap on (wet the contacts) so it wakes up. Keep your watch away from it. Tap it when it appears.",
                14, DIM, false));
        TextView searching = text("Searching…", 14, DIM, false);
        searching.setPadding(0, dp(10), 0, dp(4));
        box.addView(searching);
        ListView lv = new ListView(this);
        lv.setAdapter(names);
        box.addView(lv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(220)));
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(treadmill ? "Find the treadmill" : "Find the heart-rate strap")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .create();
        lv.setOnItemClickListener((parent, view, which, id) -> {
            BluetoothDevice dev = found.get(which);
            String n = names.getItem(which);
            if (n != null && n.contains("   (")) n = n.substring(0, n.indexOf("   ("));
            picked[0] = true;
            Store.prefs(this).edit().putString(key + "_addr", dev.getAddress()).putString(key + "_name", n).apply();
            dlg.dismiss();
        });
        dlg.setOnDismissListener(d -> {
            try { scanner.stopScan(cb); } catch (Exception ignored) { }
            if (!picked[0] && !oldAddr.isEmpty()) { // cancelled: keep the device you had
                Store.prefs(this).edit().putString(key + "_addr", oldAddr).putString(key + "_name", oldName).apply();
            }
            WorkoutService.send(this, WorkoutService.ACTION_CONNECT);
            showHome();
        });
        dlg.show();
        try {
            scanner.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb);
        } catch (Exception e) {
            toast("Couldn't scan: " + e.getMessage());
        }
        handler.postDelayed(() -> { try { scanner.stopScan(cb); } catch (Exception ignored) { } }, 30000);
    }

    // ---- Strava sign-in comes back here ----

    private void handleStravaCallback(Intent intent) {
        Uri data = intent == null ? null : intent.getData();
        if (data == null || !"clktreadmill".equals(data.getScheme())) return;
        intent.setData(null);
        final String code = data.getQueryParameter("code");
        if (code == null) { toast("Strava wasn't connected (" + data.getQueryParameter("error") + ")."); return; }
        String scope = data.getQueryParameter("scope");
        if (scope != null && !scope.contains("activity:write")) {
            toast("Please allow \"Upload your activities\" when connecting Strava.");
            return;
        }
        toast("Connecting Strava…");
        new Thread(() -> {
            String r;
            try { Strava.exchangeCode(getApplicationContext(), code); r = "Strava connected ✓"; }
            catch (Exception e) { r = "Strava connection failed: " + e.getMessage(); }
            final String msg = r;
            runOnUiThread(() -> { toast(msg); showSettings(); });
        }).start();
    }

    // ---- small UI helpers ----

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private TextView bigValue() {
        TextView t = text("–", 34, TEXT, true);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private TextView value(String s) {
        TextView t = text(s, 24, TEXT, true);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private View tile(String label, TextView value) {
        LinearLayout box = vbox();
        box.setBackground(rounded(CARD));
        box.setPadding(dp(8), dp(10), dp(8), dp(12));
        TextView l = text(label, 13, DIM, false);
        l.setGravity(Gravity.CENTER);
        box.addView(l);
        box.addView(value);
        return box;
    }

    private LinearLayout vbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout hbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private LinearLayout card(LinearLayout parent, String title) {
        LinearLayout c = vbox();
        c.setBackground(rounded(CARD));
        c.setPadding(dp(16), dp(14), dp(16), dp(16));
        TextView t = text(title.toUpperCase(Locale.US), 13, DIM, true);
        t.setPadding(0, 0, 0, dp(8));
        c.addView(t);
        parent.addView(c, matchWrap(dp(16)));
        return c;
    }

    private View deviceRow(String label, TextView status, String action, View.OnClickListener onClick) {
        LinearLayout row = hbox();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        LinearLayout left = vbox();
        left.addView(text(label, 16, TEXT, true));
        left.addView(status);
        row.addView(left, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        if (action != null) {
            Button b = button(action, GREY, onClick);
            row.addView(b, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        return row;
    }

    private Button button(String label, int color, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(16);
        b.setBackground(rounded(color));
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        b.setOnClickListener(onClick);
        return b;
    }

    private EditText number(String value, boolean decimal) {
        return input(value, "", InputType.TYPE_CLASS_NUMBER | (decimal ? InputType.TYPE_NUMBER_FLAG_DECIMAL : 0));
    }

    private EditText input(String value, String hint, int type) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setHint(hint);
        e.setInputType(type);
        e.setTextColor(TEXT);
        e.setHintTextColor(DIM);
        e.setTextSize(18);
        e.setSingleLine(true);
        return e;
    }

    private View field(String label, EditText e) {
        LinearLayout row = hbox();
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView l = text(label, 16, TEXT, false);
        row.addView(l, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        e.setGravity(Gravity.END);
        row.addView(e, new LinearLayout.LayoutParams(dp(110), LinearLayout.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private GradientDrawable rounded(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(14));
        return g;
    }

    private LinearLayout.LayoutParams matchWrap(int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = top;
        return lp;
    }

    private LinearLayout.LayoutParams weight(int margin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        lp.setMargins(margin, margin, margin, margin);
        return lp;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    private static String fmt1(double v) { return String.format(Locale.US, "%.1f", v); }

    private static String fmtOr(double v, String or) { return Double.isNaN(v) ? or : fmt1(v); }

    private static double nz(double v) { return Double.isNaN(v) ? 0 : v; }

    private static int parseInt(String s, int or) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return or; }
    }

    private static double parseDouble(String s, double or) {
        try { return Double.parseDouble(s.trim().replace(',', '.')); } catch (Exception e) { return or; }
    }

    private static String dateText(long ms) {
        return new SimpleDateFormat("EEE MMM d · HH:mm", Locale.CANADA).format(new Date(ms));
    }

    private static String runName(long ms) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ms);
        int h = c.get(Calendar.HOUR_OF_DAY);
        String part = h < 12 ? "Morning" : h < 17 ? "Afternoon" : h < 21 ? "Evening" : "Night";
        return part + " Treadmill Run";
    }
}
