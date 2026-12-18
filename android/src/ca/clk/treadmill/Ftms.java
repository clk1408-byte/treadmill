package ca.clk.treadmill;

import java.util.UUID;

/**
 * Bluetooth Fitness Machine Service (FTMS) and Heart Rate helpers.
 * Plain Java (no Android classes) so it can be tested on a computer.
 */
public final class Ftms {
    private Ftms() {}

    public static UUID uuid16(int v) {
        return UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", v));
    }

    // Treadmill (FTMS)
    public static final UUID SERVICE = uuid16(0x1826);
    public static final UUID FEATURE = uuid16(0x2ACC);
    public static final UUID TREADMILL_DATA = uuid16(0x2ACD);
    public static final UUID SPEED_RANGE = uuid16(0x2AD4);
    public static final UUID INCLINE_RANGE = uuid16(0x2AD5);
    public static final UUID CONTROL_POINT = uuid16(0x2AD9);
    public static final UUID STATUS = uuid16(0x2ADA);
    // Heart rate strap
    public static final UUID HR_SERVICE = uuid16(0x180D);
    public static final UUID HR_MEASUREMENT = uuid16(0x2A37);
    // Descriptor used to switch notifications on
    public static final UUID CCCD = uuid16(0x2902);

    /** One Treadmill Data notification. Fields the treadmill didn't send stay NaN / -1. */
    public static final class TreadmillData {
        public double speedKmh = Double.NaN;
        public long totalDistanceM = -1;
        public double inclinePct = Double.NaN;
        public int kcal = -1;
        public int heartRate = -1;
        public int elapsedS = -1;
    }

    public static TreadmillData parseTreadmillData(byte[] b) {
        TreadmillData d = new TreadmillData();
        if (b == null || b.length < 2) return d;
        int flags = u16(b, 0);
        int i = 2;
        try {
            // Bit 0 is "more data": when it is 0, instantaneous speed is present.
            if ((flags & 0x0001) == 0) { d.speedKmh = u16(b, i) / 100.0; i += 2; }
            if ((flags & 0x0002) != 0) { i += 2; }                       // average speed
            if ((flags & 0x0004) != 0) { d.totalDistanceM = u24(b, i); i += 3; }
            if ((flags & 0x0008) != 0) {                                 // inclination + ramp angle
                int raw = s16(b, i);
                if (raw != 0x7FFF) d.inclinePct = raw / 10.0;
                i += 4;
            }
            if ((flags & 0x0010) != 0) { i += 4; }                       // elevation gain +/-
            if ((flags & 0x0020) != 0) { i += 1; }                       // instantaneous pace
            if ((flags & 0x0040) != 0) { i += 1; }                       // average pace
            if ((flags & 0x0080) != 0) {                                 // energy: total, per hour, per minute
                int kcal = u16(b, i);
                if (kcal != 0xFFFF) d.kcal = kcal;
                i += 5;
            }
            if ((flags & 0x0100) != 0) { d.heartRate = b[i] & 0xFF; i += 1; }
            if ((flags & 0x0200) != 0) { i += 1; }                       // metabolic equivalent
            if ((flags & 0x0400) != 0) { d.elapsedS = u16(b, i); i += 2; }
        } catch (ArrayIndexOutOfBoundsException e) {
            // Short packet: keep what was read.
        }
        return d;
    }

    /** Heart Rate Measurement (0x2A37). Returns bpm, or -1 if not available. */
    public static int parseHeartRate(byte[] b) {
        if (b == null || b.length < 2) return -1;
        int flags = b[0] & 0xFF;
        boolean contactSupported = (flags & 0x04) != 0;
        boolean contact = (flags & 0x02) != 0;
        if (contactSupported && !contact) return -1;
        int bpm;
        if ((flags & 0x01) != 0) {
            if (b.length < 3) return -1;
            bpm = u16(b, 1);
        } else {
            bpm = b[1] & 0xFF;
        }
        return bpm > 0 ? bpm : -1;
    }

    /** Supported Speed Range: {min, max, step} in km/h. */
    public static double[] parseSpeedRange(byte[] b) {
        if (b == null || b.length < 6) return null;
        return new double[] {u16(b, 0) / 100.0, u16(b, 2) / 100.0, u16(b, 4) / 100.0};
    }

    /** Supported Inclination Range: {min, max, step} in percent. */
    public static double[] parseInclineRange(byte[] b) {
        if (b == null || b.length < 6) return null;
        return new double[] {s16(b, 0) / 10.0, s16(b, 2) / 10.0, u16(b, 4) / 10.0};
    }

    // ---- Control point commands ----
    public static final int OP_REQUEST_CONTROL = 0x00;
    public static final int OP_SET_SPEED = 0x02;
    public static final int OP_SET_INCLINE = 0x03;
    public static final int OP_START = 0x07;
    public static final int OP_STOP_PAUSE = 0x08;

    public static byte[] requestControl() { return new byte[] {0x00}; }
    public static byte[] start() { return new byte[] {0x07}; }
    public static byte[] stop() { return new byte[] {0x08, 0x01}; }
    public static byte[] pause() { return new byte[] {0x08, 0x02}; }

    public static byte[] setSpeed(double kmh) {
        int v = (int) Math.round(kmh * 100);
        return new byte[] {0x02, (byte) v, (byte) (v >> 8)};
    }

    public static byte[] setIncline(double pct) {
        int v = (int) Math.round(pct * 10);
        return new byte[] {0x03, (byte) v, (byte) (v >> 8)};
    }

    /** Control point reply: {requestOpCode, result} or null. Result 1 means success. */
    public static int[] parseControlResponse(byte[] b) {
        if (b == null || b.length < 3 || (b[0] & 0xFF) != 0x80) return null;
        return new int[] {b[1] & 0xFF, b[2] & 0xFF};
    }

    public static String resultText(int r) {
        switch (r) {
            case 1: return "OK";
            case 2: return "not supported";
            case 3: return "value out of range";
            case 4: return "failed";
            case 5: return "control not allowed";
            default: return "code " + r;
        }
    }

    public static String opName(int op) {
        switch (op) {
            case OP_REQUEST_CONTROL: return "Take control";
            case OP_SET_SPEED: return "Set speed";
            case OP_SET_INCLINE: return "Set incline";
            case OP_START: return "Start";
            case OP_STOP_PAUSE: return "Stop";
            default: return "Command " + op;
        }
    }

    // ---- Fitness Machine Status op codes ----
    public static final int ST_RESET = 0x01;
    public static final int ST_STOPPED = 0x02;
    public static final int ST_SAFETY_KEY = 0x03;
    public static final int ST_STARTED = 0x04;
    public static final int ST_TARGET_SPEED = 0x05;
    public static final int ST_TARGET_INCLINE = 0x06;
    public static final int ST_CONTROL_LOST = 0xFF;

    // ---- byte helpers (little endian) ----
    static int u16(byte[] b, int i) { return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8); }
    static int s16(byte[] b, int i) { return (short) u16(b, i); }
    static long u24(byte[] b, int i) { return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8) | ((long) (b[i + 2] & 0xFF) << 16); }
}
