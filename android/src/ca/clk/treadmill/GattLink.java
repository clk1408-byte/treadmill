package ca.clk.treadmill;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayDeque;
import java.util.UUID;

/**
 * One Bluetooth LE connection (treadmill or heart-rate strap).
 * Android allows only one request at a time per connection, so requests go through a queue.
 * Everything is handed back on the main thread. Reconnects by itself until close() is called.
 */
@SuppressLint("MissingPermission")
final class GattLink extends BluetoothGattCallback {
    interface Listener {
        void onLinkState(GattLink link);
        void onValue(GattLink link, UUID characteristic, byte[] value);
    }

    static final int DISCONNECTED = 0, CONNECTING = 1, READY = 2;
    private static final String TAG = "GattLink";

    final String address;
    final String label;
    volatile int state = DISCONNECTED;

    private final Context ctx;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<Op> queue = new ArrayDeque<>();
    private BluetoothGatt gatt;
    private boolean wanted;
    private Op current;
    private int attempt;

    GattLink(Context ctx, String address, String label, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.address = address;
        this.label = label;
        this.listener = listener;
    }

    // ---- connection ----

    void connect() {
        wanted = true;
        if (state != DISCONNECTED) return;
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) { retryLater(5000); return; }
        try {
            BluetoothDevice dev = adapter.getRemoteDevice(address);
            // First try a direct connection; after that let Android wait for the device in the background.
            boolean auto = attempt > 0;
            attempt++;
            setState(CONNECTING);
            gatt = dev.connectGatt(ctx, auto, this, BluetoothDevice.TRANSPORT_LE);
            if (!auto) main.postDelayed(directTimeout, 15000);
        } catch (RuntimeException e) {
            Log.w(TAG, label + " connect failed", e);
            setState(DISCONNECTED);
            retryLater(5000);
        }
    }

    private final Runnable directTimeout = new Runnable() {
        @Override public void run() {
            if (state == CONNECTING && wanted) { // not found quickly: switch to background waiting
                dropGatt();
                setState(DISCONNECTED);
                connect();
            }
        }
    };

    private final Runnable reconnect = new Runnable() {
        @Override public void run() { if (wanted) connect(); }
    };

    private void retryLater(long ms) {
        main.removeCallbacks(reconnect);
        if (wanted) main.postDelayed(reconnect, ms);
    }

    void close() {
        wanted = false;
        main.removeCallbacks(reconnect);
        main.removeCallbacks(directTimeout);
        main.removeCallbacks(opTimeout);
        queue.clear();
        current = null;
        dropGatt();
        setState(DISCONNECTED);
    }

    private void dropGatt() {
        if (gatt != null) {
            try { gatt.disconnect(); } catch (RuntimeException ignored) { }
            try { gatt.close(); } catch (RuntimeException ignored) { }
            gatt = null;
        }
    }

    private void setState(int s) {
        if (state == s) return;
        state = s;
        listener.onLinkState(this);
    }

    // ---- callbacks (binder thread -> main thread) ----

    @Override
    public void onConnectionStateChange(final BluetoothGatt g, final int status, final int newState) {
        main.post(new Runnable() {
            @Override public void run() {
                if (g != gatt) { try { g.close(); } catch (RuntimeException ignored) { } return; }
                main.removeCallbacks(directTimeout);
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    attempt = 0;
                    try {
                        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                        if (!g.discoverServices()) throw new IllegalStateException("discover");
                    } catch (RuntimeException e) {
                        dropGatt(); setState(DISCONNECTED); retryLater(2000);
                    }
                } else {
                    queue.clear();
                    current = null;
                    main.removeCallbacks(opTimeout);
                    dropGatt();
                    setState(DISCONNECTED);
                    retryLater(2000);
                }
            }
        });
    }

    @Override
    public void onServicesDiscovered(final BluetoothGatt g, final int status) {
        main.post(new Runnable() {
            @Override public void run() {
                if (g != gatt) return;
                if (status == BluetoothGatt.GATT_SUCCESS) setState(READY);
                else { dropGatt(); setState(DISCONNECTED); retryLater(2000); }
            }
        });
    }

    // Android 13+ delivers values with these:
    @Override
    public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
        deliver(c.getUuid(), value);
    }

    @Override
    public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value, int status) {
        if (status == BluetoothGatt.GATT_SUCCESS) deliver(c.getUuid(), value);
        opDone();
    }

    // Older Android versions use these:
    @Override
    @SuppressWarnings("deprecation")
    public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
        if (Build.VERSION.SDK_INT < 33) deliver(c.getUuid(), c.getValue());
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
        if (Build.VERSION.SDK_INT >= 33) return;
        if (status == BluetoothGatt.GATT_SUCCESS) deliver(c.getUuid(), c.getValue());
        opDone();
    }

    @Override
    public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) { opDone(); }

    @Override
    public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) { opDone(); }

    private void deliver(final UUID uuid, final byte[] value) {
        if (value == null) return;
        final byte[] copy = value.clone();
        main.post(new Runnable() {
            @Override public void run() { listener.onValue(GattLink.this, uuid, copy); }
        });
    }

    // ---- request queue ----

    private static final int OP_NOTIFY = 1, OP_INDICATE = 2, OP_READ = 3, OP_WRITE = 4;

    private static final class Op {
        final int kind; final UUID service; final UUID ch; final byte[] value;
        Op(int kind, UUID service, UUID ch, byte[] value) { this.kind = kind; this.service = service; this.ch = ch; this.value = value; }
    }

    void enableNotify(UUID service, UUID ch) { enqueue(new Op(OP_NOTIFY, service, ch, null)); }
    void enableIndicate(UUID service, UUID ch) { enqueue(new Op(OP_INDICATE, service, ch, null)); }
    void read(UUID service, UUID ch) { enqueue(new Op(OP_READ, service, ch, null)); }
    void write(UUID service, UUID ch, byte[] value) { enqueue(new Op(OP_WRITE, service, ch, value)); }

    boolean has(UUID service, UUID ch) {
        BluetoothGatt g = gatt;
        if (g == null || state != READY) return false;
        BluetoothGattService s = g.getService(service);
        return s != null && s.getCharacteristic(ch) != null;
    }

    private void enqueue(final Op op) {
        main.post(new Runnable() {
            @Override public void run() { queue.add(op); next(); }
        });
    }

    private final Runnable opTimeout = new Runnable() {
        @Override public void run() { current = null; next(); }
    };

    private void opDone() {
        main.post(new Runnable() {
            @Override public void run() {
                main.removeCallbacks(opTimeout);
                current = null;
                next();
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void next() {
        if (current != null || state != READY || gatt == null) return;
        while (!queue.isEmpty()) {
            Op op = queue.poll();
            boolean started = false;
            try {
                BluetoothGattService s = gatt.getService(op.service);
                BluetoothGattCharacteristic c = s == null ? null : s.getCharacteristic(op.ch);
                if (c == null) continue;
                switch (op.kind) {
                    case OP_NOTIFY:
                    case OP_INDICATE: {
                        gatt.setCharacteristicNotification(c, true);
                        BluetoothGattDescriptor d = c.getDescriptor(Ftms.CCCD);
                        if (d == null) continue;
                        byte[] v = op.kind == OP_INDICATE ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                                : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
                        if (Build.VERSION.SDK_INT >= 33) started = gatt.writeDescriptor(d, v) == 0;
                        else { d.setValue(v); started = gatt.writeDescriptor(d); }
                        break;
                    }
                    case OP_READ:
                        started = gatt.readCharacteristic(c);
                        break;
                    case OP_WRITE:
                        if (Build.VERSION.SDK_INT >= 33) {
                            started = gatt.writeCharacteristic(c, op.value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0;
                        } else {
                            c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                            c.setValue(op.value);
                            started = gatt.writeCharacteristic(c);
                        }
                        break;
                    default:
                        break;
                }
            } catch (RuntimeException e) {
                Log.w(TAG, label + " request failed", e);
            }
            if (started) {
                current = op;
                main.postDelayed(opTimeout, 4000);
                return;
            }
        }
    }
}
