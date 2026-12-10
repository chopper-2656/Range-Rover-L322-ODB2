package app.rrobd;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A serial link to an ELM327 adapter, over either classic Bluetooth (SPP / RFCOMM)
 * or Bluetooth LE (a vendor "serial" service with a notify and a write characteristic).
 * Text in, text out; the dashboard's JavaScript does all the OBD2 work.
 */
@SuppressLint("MissingPermission") // MainActivity requests the permissions before any link is made.
public class BtLink {

    public interface Listener {
        void onStatus(String msg);
        void onConnected(String name);
        void onData(String text);
        /** The link ended without disconnect() being called, or failed to open. */
        void onClosed(String reason);
    }

    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");
    /** Serial services used by common BLE ELM327 adapters, tried first. */
    private static final List<UUID> KNOWN = Arrays.asList(
            uuid16(0xFFF0), uuid16(0xFFE0), uuid16(0x18F0),
            UUID.fromString("e7810a71-73ae-499d-8c15-faa9aef0c3f2"));
    /** Standard services that are never the serial port. */
    private static final List<UUID> SKIP = Arrays.asList(
            uuid16(0x1800), uuid16(0x1801), uuid16(0x180A), uuid16(0x180F));

    private static UUID uuid16(int v) {
        return UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", v));
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean closing = false;
    private volatile boolean open = false;
    private String name = "Adapter";
    private int gen = 0; // bumps on every connect, so stale timers from an earlier attempt do nothing

    // Classic
    private BluetoothSocket socket;
    private OutputStream out;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();

    // BLE
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic wChar;
    private final ArrayDeque<byte[]> bleQueue = new ArrayDeque<>();
    private boolean bleBusy = false;

    public BtLink(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    public boolean isOpen() { return open; }

    /* ------------------------------------------------------------------ */
    /* Classic Bluetooth (SPP)                                              */
    /* ------------------------------------------------------------------ */

    public void connectClassic(BluetoothDevice dev) {
        name = dev.getName() != null ? dev.getName() : dev.getAddress();
        closing = false;
        new Thread(() -> {
            listener.onStatus("Connecting to " + name + "…");
            BluetoothSocket s = null;
            IOException last = null;
            // Cheap ELM327 clones vary in which of these works, so try each in turn.
            for (int attempt = 0; attempt < 3 && s == null && !closing; attempt++) {
                BluetoothSocket t = null;
                try {
                    if (attempt == 0) t = dev.createRfcommSocketToServiceRecord(SPP);
                    else if (attempt == 1) t = dev.createInsecureRfcommSocketToServiceRecord(SPP);
                    else {
                        Method m = dev.getClass().getMethod("createRfcommSocket", int.class);
                        t = (BluetoothSocket) m.invoke(dev, 1);
                    }
                    t.connect();
                    s = t;
                } catch (Exception e) {
                    last = e instanceof IOException ? (IOException) e : new IOException(e.getMessage());
                    if (t != null) try { t.close(); } catch (IOException ignored) {}
                }
            }
            if (s == null) {
                if (!closing) fail("Couldn't connect to " + name + ". Make sure the adapter is plugged in, the ignition is on, and no other app is using it."
                        + (last != null && last.getMessage() != null ? " (" + last.getMessage() + ")" : ""));
                return;
            }
            InputStream in;
            try {
                socket = s;
                in = s.getInputStream();
                out = s.getOutputStream();
            } catch (IOException e) {
                fail("Couldn't open the adapter: " + e.getMessage());
                return;
            }
            open = true;
            listener.onConnected(name);
            byte[] buf = new byte[1024];
            try {
                int n;
                while ((n = in.read(buf)) > 0) {
                    listener.onData(new String(buf, 0, n, StandardCharsets.ISO_8859_1));
                }
            } catch (IOException ignored) {
            }
            boolean wasOpen = open;
            open = false;
            if (!closing && wasOpen) listener.onClosed("The Bluetooth adapter disconnected.");
        }, "spp-reader").start();
    }

    /* ------------------------------------------------------------------ */
    /* Bluetooth LE                                                          */
    /* ------------------------------------------------------------------ */

    public void connectBle(BluetoothDevice dev) {
        name = dev.getName() != null ? dev.getName() : dev.getAddress();
        closing = false;
        final int myGen = ++gen;
        listener.onStatus("Connecting to " + name + "…");
        main.post(() -> gatt = dev.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE));
        // Give up if the adapter never finishes connecting.
        main.postDelayed(() -> {
            if (myGen == gen && !open && !closing && gatt != null) {
                closeGatt();
                fail("The Bluetooth adapter didn't respond. Check it's plugged in and the ignition is on.");
            }
        }, 20000);
    }

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            if (state == BluetoothProfile.STATE_CONNECTED) {
                listener.onStatus("Finding the adapter's serial port…");
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                main.postDelayed(g::discoverServices, 300);
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                boolean wasOpen = open;
                open = false;
                main.post(() -> closeGatt());
                if (closing) return;
                if (wasOpen) listener.onClosed("The Bluetooth adapter disconnected.");
                else fail("Couldn't connect to " + name + " (Bluetooth error " + status + ").");
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattCharacteristic n = null, w = null;
            // Known serial services first, then any other non-standard service.
            for (int pass = 0; pass < 2 && n == null; pass++) {
                for (BluetoothGattService s : g.getServices()) {
                    boolean known = KNOWN.contains(s.getUuid());
                    if (pass == 0 && !known) continue;
                    if (pass == 1 && (known || SKIP.contains(s.getUuid()))) continue;
                    BluetoothGattCharacteristic sn = null, sw = null;
                    for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                        int p = c.getProperties();
                        if (sn == null && (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) sn = c;
                        if (sw == null && (p & (BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) sw = c;
                    }
                    if (sn != null && sw != null) { n = sn; w = sw; break; }
                }
            }
            if (n == null) {
                closing = true;
                main.post(() -> closeGatt());
                fail("This Bluetooth device doesn't look like an OBD2 adapter (no serial service found).");
                return;
            }
            wChar = w;
            wChar.setWriteType((w.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                    ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            g.setCharacteristicNotification(n, true);
            BluetoothGattDescriptor d = n.getDescriptor(CCCD);
            if (d == null) { ready(); return; }
            byte[] v = (n.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                    ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
            boolean started;
            if (Build.VERSION.SDK_INT >= 33) {
                started = g.writeDescriptor(d, v) == BluetoothGatt.GATT_SUCCESS;
            } else {
                d.setValue(v);
                started = g.writeDescriptor(d);
            }
            if (!started) ready(); // Some adapters notify without the descriptor write.
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            ready();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            listener.onData(new String(value, StandardCharsets.ISO_8859_1));
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT < 33) {
                byte[] v = c.getValue();
                if (v != null) listener.onData(new String(v, StandardCharsets.ISO_8859_1));
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            main.post(() -> { bleBusy = false; pumpBle(); });
        }
    };

    private void ready() {
        if (open) return;
        open = true;
        listener.onConnected(name);
    }

    @SuppressWarnings("deprecation")
    private void pumpBle() {
        if (bleBusy || gatt == null || wChar == null) return;
        byte[] chunk = bleQueue.poll();
        if (chunk == null) return;
        bleBusy = true;
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) {
            ok = gatt.writeCharacteristic(wChar, chunk, wChar.getWriteType()) == BluetoothGatt.GATT_SUCCESS;
        } else {
            wChar.setValue(chunk);
            ok = gatt.writeCharacteristic(wChar);
        }
        if (!ok) {
            // The stack was busy; retry shortly.
            bleQueue.addFirst(chunk);
            bleBusy = false;
            main.postDelayed(this::pumpBle, 20);
        }
    }

    private void closeGatt() {
        if (gatt != null) {
            try { gatt.disconnect(); } catch (Exception ignored) {}
            try { gatt.close(); } catch (Exception ignored) {}
            gatt = null;
        }
        wChar = null;
        bleQueue.clear();
        bleBusy = false;
    }

    /* ------------------------------------------------------------------ */
    /* Shared                                                              */
    /* ------------------------------------------------------------------ */

    public void write(String s) {
        byte[] b = s.getBytes(StandardCharsets.ISO_8859_1);
        if (socket != null) {
            writer.execute(() -> {
                try {
                    if (out != null) { out.write(b); out.flush(); }
                } catch (IOException e) {
                    // The reader thread reports the lost link.
                }
            });
        } else {
            main.post(() -> {
                if (gatt == null) return;
                for (int i = 0; i < b.length; i += 20) bleQueue.add(Arrays.copyOfRange(b, i, Math.min(b.length, i + 20)));
                pumpBle();
            });
        }
    }

    public void disconnect() {
        closing = true;
        open = false;
        BluetoothSocket s = socket;
        socket = null;
        out = null;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
        main.post(this::closeGatt);
    }

    private void fail(String msg) {
        open = false;
        listener.onClosed(msg);
    }
}
