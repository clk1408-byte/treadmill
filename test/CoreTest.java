import ca.clk.treadmill.FitWriter;
import ca.clk.treadmill.Ftms;
import ca.clk.treadmill.Workout;

import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/** Tests for the plain-Java core. Run: see test/run.sh. Writes a sample FIT file for test/check_fit.py. */
public class CoreTest {
    static int failures = 0;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (!ok) failures++;
    }

    static boolean near(double a, double b) { return Math.abs(a - b) < 1e-6; }

    static byte[] bytes(int... v) {
        byte[] b = new byte[v.length];
        for (int i = 0; i < v.length; i++) b[i] = (byte) v[i];
        return b;
    }

    public static void main(String[] args) throws Exception {
        // Treadmill Data: flags 0x040C = distance + incline + elapsed time, speed present (bit 0 clear)
        // speed 8.50 km/h = 850 = 0x0352, distance 1234 m = 0x0004D2, incline 10.0% = 100, ramp 5.7deg = 57, elapsed 600 s
        byte[] td = bytes(0x0C, 0x04, 0x52, 0x03, 0xD2, 0x04, 0x00, 0x64, 0x00, 0x39, 0x00, 0x58, 0x02);
        Ftms.TreadmillData d = Ftms.parseTreadmillData(td);
        check(near(d.speedKmh, 8.5), "treadmill speed 8.5 km/h");
        check(d.totalDistanceM == 1234, "treadmill distance 1234 m");
        check(near(d.inclinePct, 10.0), "treadmill incline 10%");
        check(d.elapsedS == 600, "treadmill elapsed 600 s");

        // "More data" packet: bit 0 set, so no speed; only incline (negative -1.5%)
        Ftms.TreadmillData d2 = Ftms.parseTreadmillData(bytes(0x09, 0x00, 0xF1, 0xFF, 0x00, 0x00));
        check(Double.isNaN(d2.speedKmh), "more-data packet has no speed");
        check(near(d2.inclinePct, -1.5), "negative incline -1.5%");

        // Energy + heart rate: flags 0x0180 (expended energy, heart rate), speed 0
        Ftms.TreadmillData d3 = Ftms.parseTreadmillData(bytes(0x80, 0x01, 0x00, 0x00, 0x2A, 0x00, 0xFF, 0xFF, 0xFF, 0x8C));
        check(d3.kcal == 42 && d3.heartRate == 140, "energy 42 kcal and treadmill HR 140");
        check(near(d3.speedKmh, 0), "speed 0 when stopped");

        // Short / broken packet doesn't crash
        Ftms.parseTreadmillData(bytes(0x04, 0x00, 0x52));
        check(true, "short packet handled");

        // Heart rate (Garmin style: uint8, contact supported+detected)
        check(Ftms.parseHeartRate(bytes(0x06, 0x92)) == 146, "strap HR 146");
        check(Ftms.parseHeartRate(bytes(0x01, 0x2C, 0x01)) == 300, "strap HR uint16");
        check(Ftms.parseHeartRate(bytes(0x04, 0x50)) == -1, "no skin contact -> no HR");

        // Commands
        byte[] sp = Ftms.setSpeed(10.25);
        check(sp[0] == 0x02 && (sp[1] & 0xFF) == 0x01 && (sp[2] & 0xFF) == 0x04, "set speed 10.25 km/h = 1025");
        byte[] inc = Ftms.setIncline(-2.5);
        check(inc[0] == 0x03 && (short) ((inc[1] & 0xFF) | (inc[2] << 8)) == -25, "set incline -2.5%");
        int[] resp = Ftms.parseControlResponse(bytes(0x80, 0x00, 0x01));
        check(resp != null && resp[0] == 0 && resp[1] == 1, "control response parsed");
        double[] sr = Ftms.parseSpeedRange(bytes(0x50, 0x00, 0xD0, 0x07, 0x0A, 0x00));
        check(sr != null && near(sr[0], 0.8) && near(sr[1], 20.0) && near(sr[2], 0.1), "speed range 0.8-20 step 0.1");
        double[] ir = Ftms.parseInclineRange(bytes(0x00, 0x00, 0x96, 0x00, 0x05, 0x00));
        check(ir != null && near(ir[1], 15.0) && near(ir[2], 0.5), "incline range 0-15 step 0.5");

        // Journal -> workout: 45 min at 10 km/h and 10%, with a 2-minute pause in the middle and a damaged last line
        long t0 = 1766073600000L; // 2025-12-18 16:00 UTC
        List<String> lines = new ArrayList<>();
        lines.add(Workout.header(t0, Workout.plan(true, 2700, 10.0, 10.0)));
        double dist = 0;
        long t = t0;
        for (int i = 0; i < 2700; i++) {
            if (i == 1200) t += 120_000;            // paused 2 minutes
            dist += 10.0 / 3.6;
            int hr = 120 + Math.min(40, i / 30);
            lines.add(Workout.sampleLine(t, 10.0, dist, 10.0, i % 500 == 7 ? -1 : hr));
            t += 1000;
        }
        lines.add("E," + t);
        lines.add("S,1766080000000,10.0");      // half-written line (crash)
        Workout w = Workout.parse(lines);
        check(w.samples.size() == 2700, "2700 samples read, damaged line skipped");
        check(w.movingS == 2700, "moving time 45:00 (was " + Workout.hms(w.movingS) + ")");
        check(w.elapsedS == 2820, "elapsed time 47:00 incl. pause (was " + Workout.hms(w.elapsedS) + ")");
        check(Math.abs(w.distM - 7500) < 1, "distance 7.50 km (was " + w.distM + ")");
        check(Math.abs(w.ascentM - 750) < 2, "climb 750 m from 10% incline (was " + w.ascentM + ")");
        check(w.maxHr == 160 && w.avgHr > 140, "heart rate avg " + w.avgHr + " max " + w.maxHr);
        check(w.planControl() && w.planDurationS() == 2700 && near(w.planIncline(), 10.0), "plan read back");
        check(Workout.pace(10.0).equals("6:00"), "pace at 10 km/h is 6:00 /km");

        byte[] fit = FitWriter.encode(w, -5 * 3600);
        String out = args.length > 0 ? args[0] : "sample.fit";
        try (FileOutputStream fo = new FileOutputStream(out)) { fo.write(fit); }
        check(fit.length > 2700 * 10, "FIT file written: " + out + " (" + fit.length + " bytes)");

        if (failures > 0) { System.out.println(failures + " FAILED"); System.exit(1); }
        System.out.println("All core tests passed.");
    }
}
