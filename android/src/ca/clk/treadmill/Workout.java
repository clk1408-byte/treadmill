package ca.clk.treadmill;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A recorded workout, read from its journal file. Plain Java so it can be tested on a computer.
 *
 * Journal format (one line per event, appended as the run happens, so a crash loses at most a second):
 *   H,startMs,plan          header (plan = "mode;durationS;speedKmh;inclinePct")
 *   S,timeMs,speedKmh,distanceM,inclinePct,heartRate   one sample per second while the belt moves (-1 = no value)
 *   E,timeMs                workout finished
 */
public final class Workout {
    public static final class Sample {
        public long t;
        public double speedKmh;
        public double distM;
        public double inclinePct;
        public int hr;
    }

    /** A gap between samples longer than this (seconds) counts as a pause. */
    public static final int GAP_S = 5;

    public long startMs;
    public long endMs;
    public String plan = "";
    public boolean finished;
    public final List<Sample> samples = new ArrayList<>();

    // Summary (filled by compute())
    public int movingS;
    public int elapsedS;
    public double distM;
    public double ascentM;
    public double maxSpeedKmh;
    public int avgHr = -1;
    public int maxHr = -1;

    public static String header(long startMs, String plan) {
        return "H," + startMs + "," + plan.replace('\n', ' ');
    }

    public static String sampleLine(long t, double speedKmh, double distM, double inclinePct, int hr) {
        return String.format(Locale.US, "S,%d,%.2f,%.1f,%.1f,%d", t, nz(speedKmh), distM, nz(inclinePct), hr);
    }

    private static double nz(double v) { return Double.isNaN(v) ? 0 : v; }

    public static Workout parse(List<String> lines) {
        Workout w = new Workout();
        for (String line : lines) {
            try {
                if (line.startsWith("H,")) {
                    String[] p = line.split(",", 3);
                    w.startMs = Long.parseLong(p[1]);
                    w.plan = p.length > 2 ? p[2] : "";
                } else if (line.startsWith("S,")) {
                    String[] p = line.split(",");
                    if (p.length < 6) continue;           // half-written last line after a crash
                    Sample s = new Sample();
                    s.t = Long.parseLong(p[1]);
                    s.speedKmh = Double.parseDouble(p[2]);
                    s.distM = Double.parseDouble(p[3]);
                    s.inclinePct = Double.parseDouble(p[4]);
                    s.hr = Integer.parseInt(p[5].trim());
                    w.samples.add(s);
                } else if (line.startsWith("E,")) {
                    w.endMs = Long.parseLong(line.substring(2).trim());
                    w.finished = true;
                }
            } catch (RuntimeException e) {
                // Skip a damaged line and keep going.
            }
        }
        if (w.startMs == 0 && !w.samples.isEmpty()) w.startMs = w.samples.get(0).t;
        w.compute();
        return w;
    }

    public static Workout load(File f) throws IOException {
        List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) lines.add(line);
        }
        return parse(lines);
    }

    public void compute() {
        movingS = 0; distM = 0; ascentM = 0; maxSpeedKmh = 0; avgHr = -1; maxHr = -1;
        if (samples.isEmpty()) { elapsedS = 0; return; }
        long hrSum = 0; int hrCount = 0;
        Sample prev = null;
        for (Sample s : samples) {
            if (prev == null) {
                movingS += 1;
            } else {
                double dt = (s.t - prev.t) / 1000.0;
                movingS += (dt > 0 && dt <= GAP_S) ? (int) Math.round(dt) : 1;
                double dd = s.distM - prev.distM;
                if (dd > 0 && s.inclinePct > 0) ascentM += dd * s.inclinePct / 100.0;
            }
            if (s.speedKmh > maxSpeedKmh) maxSpeedKmh = s.speedKmh;
            if (s.hr > 0) { hrSum += s.hr; hrCount++; if (s.hr > maxHr) maxHr = s.hr; }
            prev = s;
        }
        distM = samples.get(samples.size() - 1).distM;
        if (hrCount > 0) avgHr = (int) Math.round((double) hrSum / hrCount);
        long first = samples.get(0).t, last = samples.get(samples.size() - 1).t;
        elapsedS = (int) ((last - first) / 1000) + 1;
        if (endMs == 0) endMs = last;
    }

    public double avgSpeedKmh() { return movingS > 0 ? distM / movingS * 3.6 : 0; }

    // ---- plan helpers: "mode;durationS;speedKmh;inclinePct" (mode = control or record) ----
    public static String plan(boolean control, int durationS, double speedKmh, double inclinePct) {
        return String.format(Locale.US, "%s;%d;%.1f;%.1f", control ? "control" : "record", durationS, speedKmh, inclinePct);
    }

    public boolean planControl() { return plan.startsWith("control"); }
    public int planDurationS() { return (int) planPart(1); }
    public double planSpeed() { return planPart(2); }
    public double planIncline() { return planPart(3); }

    private double planPart(int i) {
        try { return Double.parseDouble(plan.split(";")[i]); } catch (RuntimeException e) { return 0; }
    }

    // ---- formatting ----
    public static String hms(int s) {
        if (s < 0) s = 0;
        int h = s / 3600, m = (s / 60) % 60, sec = s % 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, sec) : String.format(Locale.US, "%d:%02d", m, sec);
    }

    public static String pace(double kmh) {
        if (Double.isNaN(kmh) || kmh < 1) return "–:––";
        int s = (int) Math.round(3600 / kmh);
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    public static String km(double m) { return String.format(Locale.US, "%.2f", m / 1000.0); }
}
