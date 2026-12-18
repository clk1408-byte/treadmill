package ca.clk.treadmill;

import java.io.ByteArrayOutputStream;

/**
 * Writes a workout as a Garmin FIT activity file (the format Strava prefers).
 * One record per second with time, distance, speed, heart rate, incline (grade) and an
 * elevation built from the incline, then lap, session and activity summaries.
 * Plain Java so it can be tested on a computer.
 */
public final class FitWriter {
    private static final long FIT_EPOCH_S = 631065600L; // 1989-12-31 00:00 UTC
    private static final int PROFILE_VERSION = 2132;

    // FIT base types
    private static final int ENUM = 0x00, UINT8 = 0x02, SINT16 = 0x83, UINT16 = 0x84, UINT32 = 0x86, UINT32Z = 0x8C;

    // Message definitions: {field number, size, base type}
    private static final int[][] FILE_ID = {{0, 1, ENUM}, {1, 2, UINT16}, {2, 2, UINT16}, {3, 4, UINT32Z}, {4, 4, UINT32}};
    private static final int[][] EVENT = {{253, 4, UINT32}, {0, 1, ENUM}, {1, 1, ENUM}};
    private static final int[][] RECORD = {{253, 4, UINT32}, {5, 4, UINT32}, {6, 2, UINT16}, {2, 2, UINT16}, {9, 2, SINT16}, {3, 1, UINT8}};
    private static final int[][] LAP = {{253, 4, UINT32}, {2, 4, UINT32}, {7, 4, UINT32}, {8, 4, UINT32}, {9, 4, UINT32},
            {0, 1, ENUM}, {1, 1, ENUM}, {25, 1, ENUM}, {39, 1, ENUM}, {15, 1, UINT8}, {16, 1, UINT8},
            {21, 2, UINT16}, {13, 2, UINT16}, {14, 2, UINT16}};
    private static final int[][] SESSION = {{253, 4, UINT32}, {2, 4, UINT32}, {7, 4, UINT32}, {8, 4, UINT32}, {9, 4, UINT32},
            {0, 1, ENUM}, {1, 1, ENUM}, {5, 1, ENUM}, {6, 1, ENUM}, {16, 1, UINT8}, {17, 1, UINT8},
            {22, 2, UINT16}, {14, 2, UINT16}, {15, 2, UINT16}, {25, 2, UINT16}, {26, 2, UINT16}};
    private static final int[][] ACTIVITY = {{253, 4, UINT32}, {0, 4, UINT32}, {1, 2, UINT16}, {2, 1, ENUM}, {3, 1, ENUM},
            {4, 1, ENUM}, {5, 4, UINT32}};

    private static final int L_FILE_ID = 0, L_EVENT = 1, L_RECORD = 2, L_LAP = 3, L_SESSION = 4, L_ACTIVITY = 5;

    // FIT enum values
    private static final int FILE_ACTIVITY = 4, MANUFACTURER_DEVELOPMENT = 255;
    private static final int EVENT_TIMER = 0, EVENT_LAP = 9, EVENT_SESSION = 8, EVENT_ACTIVITY = 26;
    private static final int TYPE_START = 0, TYPE_STOP = 1, TYPE_STOP_ALL = 4;
    private static final int SPORT_RUNNING = 1, SUB_SPORT_TREADMILL = 1;

    private final ByteArrayOutputStream data = new ByteArrayOutputStream();

    private FitWriter() {}

    /** @param tzOffsetS the phone's time-zone offset from UTC in seconds, for the local time stamp. */
    public static byte[] encode(Workout w, int tzOffsetS) {
        FitWriter f = new FitWriter();
        f.write(w, tzOffsetS);
        return f.finish();
    }

    private void write(Workout w, int tzOffsetS) {
        if (w.samples.isEmpty()) throw new IllegalArgumentException("No samples");
        Workout.Sample first = w.samples.get(0);
        Workout.Sample last = w.samples.get(w.samples.size() - 1);
        long start = ts(first.t), end = ts(last.t);

        def(L_FILE_ID, 0, FILE_ID);
        rec(L_FILE_ID, FILE_ID, FILE_ACTIVITY, MANUFACTURER_DEVELOPMENT, 1, Math.max(1, (w.startMs / 1000) & 0xFFFFFFFFL), start);

        def(L_EVENT, 21, EVENT);
        def(L_RECORD, 20, RECORD);
        rec(L_EVENT, EVENT, start, EVENT_TIMER, TYPE_START);

        double altitude = 100.0; // elevation built from the incline, starting at 100 m
        Workout.Sample prev = null;
        for (Workout.Sample s : w.samples) {
            if (prev != null) {
                long gap = (s.t - prev.t) / 1000;
                if (gap > Workout.GAP_S) { // a pause: stop the timer at the last sample, restart at this one
                    rec(L_EVENT, EVENT, ts(prev.t), EVENT_TIMER, TYPE_STOP_ALL);
                    rec(L_EVENT, EVENT, ts(s.t), EVENT_TIMER, TYPE_START);
                }
                double dd = s.distM - prev.distM;
                if (dd > 0) altitude += dd * s.inclinePct / 100.0;
            }
            rec(L_RECORD, RECORD,
                    ts(s.t),
                    Math.round(s.distM * 100),
                    clamp(Math.round(s.speedKmh / 3.6 * 1000), 0, 0xFFFE),
                    clamp(Math.round((altitude + 500) * 5), 0, 0xFFFE),
                    Math.round(s.inclinePct * 100) & 0xFFFF,
                    s.hr > 0 && s.hr < 255 ? s.hr : 0xFF);
            prev = s;
        }
        rec(L_EVENT, EVENT, end, EVENT_TIMER, TYPE_STOP_ALL);

        long elapsedMs = (long) w.elapsedS * 1000, movingMs = (long) w.movingS * 1000;
        long dist = Math.round(w.distM * 100);
        int avgHr = w.avgHr > 0 ? w.avgHr : 0xFF, maxHr = w.maxHr > 0 ? w.maxHr : 0xFF;
        long ascent = clamp(Math.round(w.ascentM), 0, 0xFFFE);
        long avgSpeed = clamp(Math.round(w.avgSpeedKmh() / 3.6 * 1000), 0, 0xFFFE);
        long maxSpeed = clamp(Math.round(w.maxSpeedKmh / 3.6 * 1000), 0, 0xFFFE);

        def(L_LAP, 19, LAP);
        rec(L_LAP, LAP, end, start, elapsedMs, movingMs, dist, EVENT_LAP, TYPE_STOP, SPORT_RUNNING, SUB_SPORT_TREADMILL,
                avgHr, maxHr, ascent, avgSpeed, maxSpeed);

        def(L_SESSION, 18, SESSION);
        rec(L_SESSION, SESSION, end, start, elapsedMs, movingMs, dist, EVENT_SESSION, TYPE_STOP, SPORT_RUNNING, SUB_SPORT_TREADMILL,
                avgHr, maxHr, ascent, avgSpeed, maxSpeed, 0, 1);

        def(L_ACTIVITY, 34, ACTIVITY);
        rec(L_ACTIVITY, ACTIVITY, end, movingMs, 1, 0, EVENT_ACTIVITY, TYPE_STOP, end + tzOffsetS);
    }

    private static long ts(long ms) { return ms / 1000 - FIT_EPOCH_S; }

    private static long clamp(long v, long lo, long hi) { return Math.max(lo, Math.min(hi, v)); }

    private void def(int local, int global, int[][] fields) {
        data.write(0x40 | local);
        data.write(0);          // reserved
        data.write(0);          // little endian
        put(global, 2);
        data.write(fields.length);
        for (int[] f : fields) { data.write(f[0]); data.write(f[1]); data.write(f[2]); }
    }

    private void rec(int local, int[][] fields, long... values) {
        if (values.length != fields.length) throw new IllegalArgumentException("field count");
        data.write(local & 0x0F);
        for (int k = 0; k < fields.length; k++) put(values[k], fields[k][1]);
    }

    private void put(long v, int size) {
        for (int k = 0; k < size; k++) data.write((int) ((v >>> (8 * k)) & 0xFF));
    }

    private byte[] finish() {
        byte[] body = data.toByteArray();
        byte[] out = new byte[14 + body.length + 2];
        out[0] = 14;
        out[1] = 0x20; // protocol 2.0
        out[2] = (byte) (PROFILE_VERSION & 0xFF);
        out[3] = (byte) (PROFILE_VERSION >> 8);
        int n = body.length;
        out[4] = (byte) n; out[5] = (byte) (n >> 8); out[6] = (byte) (n >> 16); out[7] = (byte) (n >> 24);
        out[8] = '.'; out[9] = 'F'; out[10] = 'I'; out[11] = 'T';
        int hc = 0;
        for (int i = 0; i < 12; i++) hc = crc(hc, out[i] & 0xFF);
        out[12] = (byte) hc; out[13] = (byte) (hc >> 8);
        System.arraycopy(body, 0, out, 14, body.length);
        int fc = 0;
        for (int i = 0; i < 14 + body.length; i++) fc = crc(fc, out[i] & 0xFF);
        out[out.length - 2] = (byte) fc;
        out[out.length - 1] = (byte) (fc >> 8);
        return out;
    }

    private static final int[] CRC_TABLE = {0x0000, 0xCC01, 0xD801, 0x1400, 0xF001, 0x3C00, 0x2800, 0xE401,
            0xA001, 0x6C00, 0x7800, 0xB401, 0x5000, 0x9C01, 0x8801, 0x4400};

    static int crc(int crc, int b) {
        int tmp = CRC_TABLE[crc & 0xF];
        crc = (crc >> 4) & 0x0FFF;
        crc = crc ^ tmp ^ CRC_TABLE[b & 0xF];
        tmp = CRC_TABLE[crc & 0xF];
        crc = (crc >> 4) & 0x0FFF;
        crc = crc ^ tmp ^ CRC_TABLE[(b >> 4) & 0xF];
        return crc;
    }
}
