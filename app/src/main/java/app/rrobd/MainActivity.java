package app.rrobd;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

@SuppressLint("MissingPermission") // Bluetooth calls only happen after ensurePermissions() succeeds.
public class MainActivity extends Activity implements BtLink.Listener {

    private static final int REQ_PERMS = 1;
    private static final int REQ_ENABLE_BT = 2;

    private WebView web;
    private BtLink link;
    private final Handler main = new Handler(Looper.getMainLooper());

    // Device picker state
    private AlertDialog picker;
    private ArrayAdapter<String> pickerAdapter;
    private final List<BluetoothDevice> pickerDevices = new ArrayList<>();
    private final List<Boolean> pickerIsBle = new ArrayList<>();
    private BluetoothLeScanner scanner;
    private boolean scanning = false;
    private boolean picked = false;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        link = new BtLink(this, this);
        web = new WebView(this);
        web.setBackgroundColor(0xFF0D1013);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setMediaPlaybackRequiresUserGesture(true);
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("file".equals(u.getScheme())) return false;
                // Open web links (e.g. Bluefy, adapter pages) in the phone's browser.
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) {}
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "AndroidOBD");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onDestroy() {
        stopScan();
        link.disconnect();
        web.destroy();
        super.onDestroy();
    }

    /* ------------------------------------------------------------------ */
    /* JavaScript bridge                                                   */
    /* ------------------------------------------------------------------ */

    private class Bridge {
        @JavascriptInterface
        public void connect() { main.post(MainActivity.this::startConnect); }

        @JavascriptInterface
        public void write(String s) { link.write(s); }

        @JavascriptInterface
        public void disconnect() { link.disconnect(); }

        @JavascriptInterface
        public void copyText(String text) {
            main.post(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("OBD2 recording", text));
            });
        }

        @JavascriptInterface
        public void shareFile(String filename, String text) {
            main.post(() -> share(filename, text));
        }

        @JavascriptInterface
        public String appVersion() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "";
            }
        }
    }

    private void js(String fn, String arg) {
        String code = "window.obdNative&&window.obdNative." + fn + "(" + (arg == null ? "" : JSONObject.quote(arg)) + ")";
        main.post(() -> web.evaluateJavascript(code, null));
    }

    /* BtLink.Listener — may be called from any thread */
    @Override public void onStatus(String msg) { js("onStatus", msg); }
    @Override public void onConnected(String name) { js("onConnected", name); }
    @Override public void onData(String text) { js("onData", text); }
    @Override public void onClosed(String reason) { js("onClosed", reason); }

    /* ------------------------------------------------------------------ */
    /* Permissions, Bluetooth on, device picker                            */
    /* ------------------------------------------------------------------ */

    private String[] neededPerms() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private boolean hasPerms() {
        for (String p : neededPerms()) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void startConnect() {
        BluetoothAdapter bt = adapter();
        if (bt == null) {
            js("onClosed", "This device doesn't have Bluetooth.");
            return;
        }
        if (!hasPerms()) {
            requestPermissions(neededPerms(), REQ_PERMS);
            return;
        }
        if (!bt.isEnabled()) {
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT);
            return;
        }
        showPicker();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code != REQ_PERMS) return;
        if (hasPerms()) {
            startConnect();
        } else {
            js("onClosed", Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? "The app needs the \"Nearby devices\" permission to find your adapter. You can turn it on in Android Settings → Apps → RR OBD2 → Permissions."
                    : "The app needs the Location permission to scan for Bluetooth adapters (Android requires it on this version). You can turn it on in Android Settings → Apps → RR OBD2 → Permissions.");
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != REQ_ENABLE_BT) return;
        BluetoothAdapter bt = adapter();
        if (bt != null && bt.isEnabled()) showPicker();
        else js("onClosed", "Bluetooth is turned off. Turn it on to connect to your adapter.");
    }

    private BluetoothAdapter adapter() {
        BluetoothManager m = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        return m == null ? null : m.getAdapter();
    }

    private static String label(BluetoothDevice d, String kind) {
        String n = d.getName();
        return (n == null || n.isEmpty() ? d.getAddress() : n) + "  ·  " + kind;
    }

    private void addDevice(BluetoothDevice d, boolean ble, String kind) {
        for (BluetoothDevice e : pickerDevices) if (e.getAddress().equals(d.getAddress())) return;
        pickerDevices.add(d);
        pickerIsBle.add(ble);
        pickerAdapter.add(label(d, kind));
        pickerAdapter.notifyDataSetChanged();
    }

    private void showPicker() {
        BluetoothAdapter bt = adapter();
        picked = false;
        pickerDevices.clear();
        pickerIsBle.clear();
        pickerAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<>());

        // Paired devices first: classic ELM327 adapters only show up here.
        for (BluetoothDevice d : bt.getBondedDevices()) {
            boolean ble = d.getType() == BluetoothDevice.DEVICE_TYPE_LE;
            addDevice(d, ble, ble ? "paired · BLE" : "paired");
        }

        picker = new AlertDialog.Builder(this, R.style.DialogTheme)
                .setTitle("Choose your OBD2 adapter")
                .setAdapter(pickerAdapter, (dlg, which) -> {
                    picked = true;
                    stopScan();
                    BluetoothDevice d = pickerDevices.get(which);
                    if (pickerIsBle.get(which)) link.connectBle(d);
                    else link.connectClassic(d);
                })
                .setNegativeButton("Cancel", (dlg, w) -> {})
                .setNeutralButton("Pair an adapter", (dlg, w) -> {
                    try { startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); } catch (Exception ignored) {}
                })
                .create();
        picker.setOnDismissListener(dlg -> {
            stopScan();
            if (!picked) js("onPickerClosed", null);
        });
        picker.show();
        startScan(bt);
    }

    private final ScanCallback scanCb = new ScanCallback() {
        @Override
        public void onScanResult(int type, ScanResult r) {
            BluetoothDevice d = r.getDevice();
            if (d == null) return;
            String n = d.getName();
            if (n == null && r.getScanRecord() != null) n = r.getScanRecord().getDeviceName();
            if (n == null || n.isEmpty()) return; // nameless beacons clutter the list
            main.post(() -> { if (picker != null && picker.isShowing()) addDevice(d, true, "Bluetooth LE"); });
        }
    };

    private void startScan(BluetoothAdapter bt) {
        scanner = bt.getBluetoothLeScanner();
        if (scanner == null) return;
        try {
            scanner.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb);
            scanning = true;
            main.postDelayed(this::stopScan, 15000);
        } catch (Exception ignored) {
        }
    }

    private void stopScan() {
        if (scanning && scanner != null) {
            try { scanner.stopScan(scanCb); } catch (Exception ignored) {}
        }
        scanning = false;
    }

    /* ------------------------------------------------------------------ */
    /* Sharing a recording                                                  */
    /* ------------------------------------------------------------------ */

    private void share(String filename, String text) {
        try {
            File dir = new File(getCacheDir(), "exports");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            String safe = filename.replaceAll("[^A-Za-z0-9._-]", "_");
            File f = new File(dir, safe);
            try (FileOutputStream o = new FileOutputStream(f)) {
                o.write(text.getBytes(StandardCharsets.UTF_8));
            }
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", f);
            Intent send = new Intent(Intent.ACTION_SEND)
                    .setType("text/csv")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, safe)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newRawUri(safe, uri));
            startActivity(Intent.createChooser(send, "Save or send the recording"));
        } catch (Exception e) {
            js("onShareError", e.getMessage());
        }
    }
}
