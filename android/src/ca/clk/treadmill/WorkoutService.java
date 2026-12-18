package ca.clk.treadmill;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.UUID;

/**
 * Keeps both Bluetooth connections and records the workout. It runs as a foreground service
 * (with a notification), so Android keeps it alive while you're in Zoom or another app.
 * Each second of the run is written to the phone's storage as it happens.
 */
public final class WorkoutService extends Service implements GattLink.Listener {
    static final String ACTION_CONNECT = "connect";
    static final String ACTION_START = "start";
    static final String ACTION_PAUSE = "pause";
    static final String ACTION_RESUME = "resume";
    static final String ACTION_FINISH = "finish";
    static final String ACTION_RECOVER = "recover";
    static final String ACTION_SHUTDOWN = "shutdown";

    static final String EXTRA_CONTROL = "control", EXTRA_DURATION = "duration", EXTRA_SPEED = "speed", EXTRA_INCLINE = "incline";

    enum Phase { IDLE, ARMED, RECORDING, PAUSED }

    /** The running service, read by the screen. Only touched on the main thread. */
    static WorkoutService instance;

    // ---- live state shown on screen ----
    Phase phase = Phase.IDLE;
    boolean manualPause;
    boolean controlMode;
    int planS;
    double planSpeed, planIncline;
    double speed = Double.NaN, incline = Double.NaN;
    double targetSpeed = Double.NaN, targetIncline = Double.NaN;
    int hr = -1;
    double distM;
    int movingS;
    String message = "";
    /** Set when a workout has just been saved; the screen shows its summary and clears this. */
    File justFinished;
    double[] speedRange, inclineRange;
    GattLink tread, strap;

    private static final String CHANNEL = "workout";
    private static final int NOTIF_ID = 1;
    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private FileOutputStream journal;
    private long lastSync;
    private long lastTreadData, lastHrData;
    private long lastRawDist = -1;
    private boolean hasDistanceField;
    private int stillTicks;
    private long pausedSince;
    private boolean targetAlerted;
    private long lastTick;
    private int notifCounter;

    // control point: one command at a time, each waits for the treadmill's reply
    private final ArrayDeque<byte[]> cpQueue = new ArrayDeque<>();
    private byte[] cpCurrent;
    private boolean haveControl;
    private boolean sendTargetsAfterStart;

    // ---- service lifecycle ----

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Workout", NotificationManager.IMPORTANCE_LOW));
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(NOTIF_ID, n);
        } catch (RuntimeException e) {
            // Android refused (e.g. restarted in the background). The unfinished run is offered when the app opens.
            stopSelf();
            return;
        }
        main.post(tick);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) {
            // Restarted by Android after the app was killed: pick up the run where it stopped.
            if (Store.activeJournal(this).exists() && phase == Phase.IDLE) recover();
        } else {
            switch (action) {
                case ACTION_START: startWorkout(intent); break;
                case ACTION_PAUSE: pauseWorkout(); break;
                case ACTION_RESUME: resumeWorkout(); break;
                case ACTION_FINISH: finishWorkout(); break;
                case ACTION_RECOVER: if (phase == Phase.IDLE) recover(); break;
                case ACTION_SHUTDOWN:
                    if (phase == Phase.IDLE) { shutdown(); return START_NOT_STICKY; }
                    break;
                case ACTION_CONNECT:
                    if (intent.getBooleanExtra("reset", false)) resetLinks();
                    break;
                default: break;
            }
        }
        connectLinks();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        closeJournal();
        if (tread != null) tread.close();
        if (strap != null) strap.close();
        releaseWakeLock();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void shutdown() {
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    static void send(Context c, String action) {
        Intent i = new Intent(c, WorkoutService.class).setAction(action);
        c.startForegroundService(i);
    }

    // ---- Bluetooth connections ----

    private void connectLinks() {
        SharedPreferences p = Store.prefs(this);
        String ta = p.getString("treadmill_addr", "");
        String sa = p.getString("strap_addr", "");
        if (tread != null && !tread.address.equals(ta)) { tread.close(); tread = null; }
        if (strap != null && !strap.address.equals(sa)) { strap.close(); strap = null; }
        if (tread == null && !ta.isEmpty()) tread = new GattLink(this, ta, "treadmill", this);
        if (strap == null && !sa.isEmpty()) strap = new GattLink(this, sa, "strap", this);
        if (tread != null) tread.connect();
        if (strap != null) strap.connect();
    }

    private void resetLinks() {
        if (tread != null) { tread.close(); tread = null; }
        if (strap != null) { strap.close(); strap = null; }
        haveControl = false;
    }

    boolean treadReady() { return tread != null && tread.state == GattLink.READY; }
    boolean strapReady() { return strap != null && strap.state == GattLink.READY; }

    @Override
    public void onLinkState(GattLink link) {
        if (link == tread) {
            if (link.state == GattLink.READY) {
                link.enableNotify(Ftms.SERVICE, Ftms.TREADMILL_DATA);
                link.enableNotify(Ftms.SERVICE, Ftms.STATUS);
                link.enableIndicate(Ftms.SERVICE, Ftms.CONTROL_POINT);
                link.read(Ftms.SERVICE, Ftms.SPEED_RANGE);
                link.read(Ftms.SERVICE, Ftms.INCLINE_RANGE);
                message = "";
            } else if (link.state == GattLink.DISCONNECTED) {
                speed = Double.NaN;
                haveControl = false;
                cpQueue.clear();
                cpCurrent = null;
            }
        } else if (link == strap) {
            if (link.state == GattLink.READY) link.enableNotify(Ftms.HR_SERVICE, Ftms.HR_MEASUREMENT);
            else if (link.state == GattLink.DISCONNECTED) hr = -1;
        }
        updateNotification();
    }

    @Override
    public void onValue(GattLink link, UUID ch, byte[] v) {
        long now = System.currentTimeMillis();
        if (ch.equals(Ftms.TREADMILL_DATA)) {
            Ftms.TreadmillData d = Ftms.parseTreadmillData(v);
            if (!Double.isNaN(d.speedKmh)) { speed = d.speedKmh; lastTreadData = now; }
            if (!Double.isNaN(d.inclinePct)) incline = d.inclinePct;
            if (d.totalDistanceM >= 0) {
                hasDistanceField = true;
                if (lastRawDist >= 0 && d.totalDistanceM > lastRawDist && countingDistance()) {
                    long step = d.totalDistanceM - lastRawDist;
                    if (step < 2000) distM += step; // ignore impossible jumps
                }
                lastRawDist = d.totalDistanceM; // a smaller number means the console was reset: just follow it
            }
            if (d.heartRate > 0 && !strapReady()) { hr = d.heartRate; lastHrData = now; } // hand grips, if no strap
        } else if (ch.equals(Ftms.HR_MEASUREMENT)) {
            hr = Ftms.parseHeartRate(v);
            lastHrData = now;
        } else if (ch.equals(Ftms.CONTROL_POINT)) {
            onControlResponse(v);
        } else if (ch.equals(Ftms.STATUS)) {
            onStatus(v);
        } else if (ch.equals(Ftms.SPEED_RANGE)) {
            speedRange = Ftms.parseSpeedRange(v);
        } else if (ch.equals(Ftms.INCLINE_RANGE)) {
            inclineRange = Ftms.parseInclineRange(v);
        }
    }

    private boolean countingDistance() {
        return phase == Phase.RECORDING || (phase == Phase.PAUSED && !manualPause);
    }

    // ---- treadmill control ----

    private void sendCp(byte[] cmd) {
        if (!treadReady()) { message = "Treadmill not connected"; return; }
        if (!haveControl && cmd[0] != Ftms.OP_REQUEST_CONTROL && !queuedRequest()) cpQueue.add(Ftms.requestControl());
        cpQueue.add(cmd);
        pumpCp();
    }

    private boolean queuedRequest() {
        if (cpCurrent != null && cpCurrent[0] == Ftms.OP_REQUEST_CONTROL) return true;
        for (byte[] c : cpQueue) if (c[0] == Ftms.OP_REQUEST_CONTROL) return true;
        return false;
    }

    private void pumpCp() {
        if (cpCurrent != null || cpQueue.isEmpty() || !treadReady()) return;
        cpCurrent = cpQueue.poll();
        tread.write(Ftms.SERVICE, Ftms.CONTROL_POINT, cpCurrent);
        main.removeCallbacks(cpTimeout);
        main.postDelayed(cpTimeout, 3000);
    }

    private final Runnable cpTimeout = new Runnable() {
        @Override public void run() { cpCurrent = null; pumpCp(); }
    };

    private void onControlResponse(byte[] v) {
        int[] r = Ftms.parseControlResponse(v);
        if (r == null) return;
        main.removeCallbacks(cpTimeout);
        int op = r[0], result = r[1];
        cpCurrent = null;
        if (result == 1) {
            if (op == Ftms.OP_REQUEST_CONTROL) haveControl = true;
            if (op == Ftms.OP_START && sendTargetsAfterStart) scheduleTargets();
        } else {
            if (result == 5) haveControl = false;
            if (op == Ftms.OP_REQUEST_CONTROL) {
                cpQueue.clear(); // nothing else will work without control
                message = "The treadmill didn't allow the app to control it (" + Ftms.resultText(result) + ")";
            } else {
                message = Ftms.opName(op) + ": " + Ftms.resultText(result);
            }
        }
        pumpCp();
    }

    private void onStatus(byte[] v) {
        if (v == null || v.length < 1) return;
        int op = v[0] & 0xFF;
        switch (op) {
            case Ftms.ST_STARTED:
                if (sendTargetsAfterStart) scheduleTargets();
                break;
            case Ftms.ST_STOPPED:
                break; // the belt stopping is picked up from the speed (auto-pause)
            case Ftms.ST_SAFETY_KEY:
                message = "Safety key pulled";
                break;
            case Ftms.ST_TARGET_SPEED:
                if (v.length >= 3) targetSpeed = Ftms.u16(v, 1) / 100.0;
                break;
            case Ftms.ST_TARGET_INCLINE:
                if (v.length >= 3) targetIncline = Ftms.s16(v, 1) / 10.0;
                break;
            case Ftms.ST_CONTROL_LOST:
                haveControl = false;
                break;
            default: break;
        }
    }

    /** After the belt starts (the console counts down first), set the planned speed and incline. */
    private void scheduleTargets() {
        sendTargetsAfterStart = false;
        main.removeCallbacks(sendTargets);
        main.postDelayed(sendTargets, 3500);
    }

    private final Runnable sendTargets = new Runnable() {
        @Override public void run() {
            if (!controlMode) return;
            if (!Double.isNaN(targetSpeed) && targetSpeed > 0) sendCp(Ftms.setSpeed(targetSpeed));
            if (!Double.isNaN(targetIncline)) sendCp(Ftms.setIncline(targetIncline));
        }
    };

    /** Speed buttons on the live screen. */
    void changeSpeed(int direction) {
        double step = speedRange != null && speedRange[2] > 0 ? speedRange[2] : 0.1;
        double base = !Double.isNaN(targetSpeed) ? targetSpeed : (Double.isNaN(speed) ? 0 : speed);
        double v = base + direction * step;
        if (speedRange != null) v = Math.max(speedRange[0], Math.min(speedRange[1], v));
        v = Math.max(0, Math.round(v * 100) / 100.0);
        targetSpeed = v;
        sendCp(Ftms.setSpeed(v));
    }

    /** Incline buttons on the live screen. */
    void changeIncline(int direction) {
        double step = inclineRange != null && inclineRange[2] > 0 ? inclineRange[2] : 0.5;
        double base = !Double.isNaN(targetIncline) ? targetIncline : (Double.isNaN(incline) ? 0 : incline);
        double v = base + direction * step;
        if (inclineRange != null) v = Math.max(inclineRange[0], Math.min(inclineRange[1], v));
        v = Math.round(v * 10) / 10.0;
        targetIncline = v;
        sendCp(Ftms.setIncline(v));
    }

    // ---- workout ----

    private void startWorkout(Intent i) {
        if (phase != Phase.IDLE) return;
        if (!treadReady()) { message = "Treadmill not connected yet"; return; }
        controlMode = i.getBooleanExtra(EXTRA_CONTROL, false);
        planS = i.getIntExtra(EXTRA_DURATION, 0);
        planSpeed = i.getDoubleExtra(EXTRA_SPEED, 0);
        planIncline = i.getDoubleExtra(EXTRA_INCLINE, 0);
        distM = 0; movingS = 0; stillTicks = 0; targetAlerted = false; manualPause = false;
        lastRawDist = -1; hasDistanceField = false;
        justFinished = null;
        message = controlMode ? "Starting the treadmill…" : "Start the belt on the treadmill";
        phase = Phase.ARMED;
        acquireWakeLock();
        if (controlMode) {
            targetSpeed = planSpeed;
            targetIncline = planIncline;
            sendTargetsAfterStart = true;
            sendCp(Ftms.start());
        }
        updateNotification();
    }

    private void beginRecording(long now) {
        try {
            journal = new FileOutputStream(Store.activeJournal(this), false);
            writeLine(Workout.header(now, Workout.plan(controlMode, planS, planSpeed, planIncline)));
        } catch (IOException e) {
            message = "Couldn't save to the phone's storage";
        }
        phase = Phase.RECORDING;
        message = "";
    }

    private void pauseWorkout() {
        if (phase != Phase.RECORDING && phase != Phase.PAUSED) return;
        manualPause = true;
        phase = Phase.PAUSED;
        pausedSince = System.currentTimeMillis();
        if (controlMode) sendCp(Ftms.pause());
        updateNotification();
    }

    private void resumeWorkout() {
        if (phase != Phase.PAUSED) return;
        manualPause = false;
        stillTicks = 0;
        if (controlMode) {
            sendTargetsAfterStart = true;
            sendCp(Ftms.start());
        }
        message = controlMode ? "Restarting the belt…" : "";
        updateNotification();
    }

    private void finishWorkout() {
        if (phase == Phase.IDLE) return;
        if (controlMode && speed > 0) sendCp(Ftms.stop());
        closeJournal();
        File saved = Store.finishJournal(this);
        phase = Phase.IDLE;
        manualPause = false;
        releaseWakeLock();
        justFinished = saved;
        message = saved == null ? "Nothing was recorded (the belt never moved)" : "";
        updateNotification();
    }

    /** Continue a run whose journal was left behind (app killed or phone restarted). */
    private void recover() {
        File j = Store.activeJournal(this);
        try {
            Workout w = Workout.load(j);
            if (w.samples.isEmpty() || w.finished) {
                closeJournal();
                justFinished = Store.finishJournal(this);
                return;
            }
            controlMode = w.planControl();
            planS = w.planDurationS();
            planSpeed = w.planSpeed();
            planIncline = w.planIncline();
            targetSpeed = Double.NaN;
            targetIncline = Double.NaN;
            distM = w.distM;
            movingS = w.movingS;
            lastRawDist = -1;
            hasDistanceField = false;
            journal = new FileOutputStream(j, true);
            writeLine(""); // finish any half-written line
            phase = Phase.PAUSED;
            manualPause = false;
            pausedSince = System.currentTimeMillis();
            message = "Recovered your run (" + Workout.hms(movingS) + "). It continues when the belt moves.";
            acquireWakeLock();
        } catch (IOException e) {
            message = "Couldn't read the unfinished run";
        }
    }

    // ---- once a second ----

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            onTick();
            long now = System.currentTimeMillis();
            long next = 1000 - (now % 1000);
            main.postDelayed(this, next < 200 ? next + 1000 : next);
        }
    };

    private void onTick() {
        long now = System.currentTimeMillis();
        double dt = lastTick == 0 ? 1 : Math.min(5, (now - lastTick) / 1000.0);
        lastTick = now;
        if (now - lastTreadData > 4000) speed = Double.NaN;   // no data: treat as stopped
        if (now - lastHrData > 5000) hr = -1;
        boolean moving = !Double.isNaN(speed) && speed > 0.05;

        switch (phase) {
            case ARMED:
                if (moving) beginRecording(now);
                break;
            case RECORDING:
                if (!moving) {
                    if (++stillTicks >= 3) {
                        phase = Phase.PAUSED;
                        manualPause = false;
                        pausedSince = now;
                    }
                    break;
                }
                stillTicks = 0;
                if (!hasDistanceField) distM += speed / 3.6 * dt;
                movingS++;
                writeLine(Workout.sampleLine(now, speed, distM, incline, hr));
                if (planS > 0 && movingS >= planS && !targetAlerted) {
                    targetAlerted = true;
                    buzz();
                    if (controlMode) { finishWorkout(); return; }
                    message = "Target time reached";
                }
                break;
            case PAUSED:
                if (!manualPause && moving) {
                    phase = Phase.RECORDING;
                    stillTicks = 0;
                    message = "";
                } else if (now - pausedSince > 10 * 60 * 1000) {
                    finishWorkout(); // stopped for 10 minutes: save the run
                    return;
                }
                break;
            default:
                break;
        }
        if (++notifCounter % 3 == 0) updateNotification();
    }

    // ---- crash-safe journal ----

    private void writeLine(String line) {
        if (journal == null) return;
        try {
            journal.write((line + "\n").getBytes(StandardCharsets.UTF_8)); // unbuffered: survives an app crash
            long now = System.currentTimeMillis();
            if (now - lastSync > 15000) { journal.getFD().sync(); lastSync = now; } // and a phone restart
        } catch (IOException e) {
            message = "Couldn't save to the phone's storage";
        }
    }

    private void closeJournal() {
        if (journal != null) {
            try { journal.getFD().sync(); journal.close(); } catch (IOException ignored) { }
            journal = null;
        }
    }

    // ---- helpers ----

    private void acquireWakeLock() {
        if (wakeLock == null) {
            PowerManager pm = getSystemService(PowerManager.class);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "treadmill:workout");
            wakeLock.setReferenceCounted(false);
        }
        wakeLock.acquire(4 * 60 * 60 * 1000L);
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    private void buzz() {
        try {
            Vibrator v = getSystemService(Vibrator.class);
            if (v != null) v.vibrate(VibrationEffect.createWaveform(new long[] {0, 400, 200, 400}, -1));
        } catch (RuntimeException ignored) { }
    }

    private Notification buildNotification() {
        String title, text;
        switch (phase) {
            case ARMED: title = "Ready"; text = message; break;
            case RECORDING: title = "Recording " + Workout.hms(movingS); text = runLine(); break;
            case PAUSED: title = "Paused " + Workout.hms(movingS); text = runLine(); break;
            default:
                title = "Treadmill";
                text = (treadReady() ? "Treadmill connected" : "Looking for the treadmill")
                        + (strap == null ? "" : strapReady() ? " · strap connected" : " · looking for the strap");
        }
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .build();
    }

    private String runLine() {
        return Workout.km(distM) + " km · " + Workout.pace(speed) + " /km" + (hr > 0 ? " · ♥ " + hr : "");
    }

    private void updateNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        try { nm.notify(NOTIF_ID, buildNotification()); } catch (RuntimeException ignored) { }
    }
}
