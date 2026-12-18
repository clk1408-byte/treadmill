package ca.clk.treadmill;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Settings and saved workouts (all on the phone, nothing leaves it except Strava uploads you choose). */
final class Store {
    private Store() {}

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("treadmill", Context.MODE_PRIVATE);
    }

    /** The workout being recorded right now (crash-safe journal). */
    static File activeJournal(Context c) { return new File(c.getFilesDir(), "active.csv"); }

    static File workoutsDir(Context c) {
        File d = new File(c.getFilesDir(), "workouts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** Saved workouts, newest first. */
    static List<File> workouts(Context c) {
        File[] files = workoutsDir(c).listFiles();
        List<File> list = new ArrayList<>();
        if (files != null) {
            for (File f : files) if (f.getName().endsWith(".csv")) list.add(f);
        }
        Collections.sort(list, (a, b) -> b.getName().compareTo(a.getName()));
        return list;
    }

    static File metaFile(File workout) {
        return new File(workout.getParentFile(), workout.getName().replace(".csv", ".json"));
    }

    static JSONObject meta(File workout) {
        try {
            File m = metaFile(workout);
            if (!m.exists()) return new JSONObject();
            byte[] b = new byte[(int) m.length()];
            try (RandomAccessFile r = new RandomAccessFile(m, "r")) { r.readFully(b); }
            return new JSONObject(new String(b, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    static void saveMeta(File workout, JSONObject meta) {
        try (FileOutputStream o = new FileOutputStream(metaFile(workout))) {
            o.write(meta.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) { }
    }

    /**
     * Turns the active journal into a saved workout. Returns the saved file, or null if nothing was
     * recorded (the journal is then deleted).
     */
    static File finishJournal(Context c) {
        File j = activeJournal(c);
        if (!j.exists()) return null;
        try {
            Workout w = Workout.load(j);
            if (w.samples.size() < 10) { j.delete(); return null; } // under 10 seconds: not a workout
            if (!w.finished) {
                try (FileOutputStream o = new FileOutputStream(j, true)) {
                    long end = w.samples.get(w.samples.size() - 1).t;
                    o.write(("\nE," + end + "\n").getBytes(StandardCharsets.UTF_8));
                }
            }
            File dest = new File(workoutsDir(c), w.startMs + ".csv");
            if (!j.renameTo(dest)) return null;
            return dest;
        } catch (IOException e) {
            return null;
        }
    }

    static void delete(File workout) {
        metaFile(workout).delete();
        workout.delete();
    }

    static boolean has(String[] arr, String s) { return Arrays.asList(arr).contains(s); }
}
