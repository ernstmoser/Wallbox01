package de.wallbox.evse;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Zeigt die Wallbox-Oberflaeche (assets/index.html) in einer WebView und stellt
 * ihr per JavaScript-Bruecke "AndroidBT" einen reinen Byte-Kanal zum Bluetooth-Modul
 * zur Verfuegung: klassisches Bluetooth (HC-05/HC-06, SPP) und BLE (HM-10 u. a.).
 * Das Modbus-Protokoll selbst laeuft komplett in der Webseite.
 */
@SuppressLint({"MissingPermission", "SetJavaScriptEnabled"})
public class MainActivity extends Activity {

    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");

    private WebView web;
    private BluetoothAdapter adapter;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private volatile int gen = 0;
    private volatile BluetoothSocket sock;
    private volatile BluetoothGatt gatt;
    private volatile BluetoothGattCharacteristic rxC, txC;
    private BluetoothGattCharacteristic pendingRx, pendingTx;
    private final Semaphore wsem = new Semaphore(0);
    private ScanCallback scanCb;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        adapter = bm != null ? bm.getAdapter() : null;

        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "AndroidBT");
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onDestroy() {
        closeAll();
        io.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        finish();
    }

    /* ---------- Hilfsfunktionen ---------- */

    private static JSONObject ev(String t, Object... kv) {
        JSONObject o = new JSONObject();
        try {
            o.put("t", t);
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
        } catch (JSONException ignored) {
        }
        return o;
    }

    private void emit(JSONObject o) {
        final String js = "window.onBtEvent&&window.onBtEvent("
                + o.toString().replace("\u2028", " ").replace("\u2029", " ") + ")";
        ui.post(new Runnable() {
            @Override
            public void run() {
                web.evaluateJavascript(js, null);
            }
        });
    }

    private static String hex(byte[] b, int n) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < n; i++) s.append(String.format("%02X", b[i] & 0xff));
        return s.toString();
    }

    private static byte[] unhex(String h) {
        byte[] o = new byte[h.length() / 2];
        for (int i = 0; i < o.length; i++) o[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return o;
    }

    private String[] needed() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{"android.permission.BLUETOOTH_CONNECT", "android.permission.BLUETOOTH_SCAN"};
        }
        return new String[]{"android.permission.ACCESS_FINE_LOCATION"};
    }

    private boolean granted() {
        for (String p : needed()) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private boolean btOn() {
        return adapter != null && adapter.isEnabled();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        boolean ok = grantResults.length > 0;
        for (int r : grantResults) if (r != PackageManager.PERMISSION_GRANTED) ok = false;
        // Vor Android 12 wird die Standortfreigabe nur fuer die BLE-Suche gebraucht.
        if (Build.VERSION.SDK_INT < 31) ok = true;
        emit(ev("perm", "ok", ok, "bt", btOn()));
    }

    private void stopScan() {
        if (scanCb != null && adapter != null) {
            try {
                BluetoothLeScanner sc = adapter.getBluetoothLeScanner();
                if (sc != null) sc.stopScan(scanCb);
            } catch (Exception ignored) {
            }
        }
        scanCb = null;
    }

    private void closeAll() {
        gen++;
        stopScan();
        rxC = null;
        txC = null;
        BluetoothSocket s = sock;
        sock = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        BluetoothGatt g = gatt;
        gatt = null;
        if (g != null) {
            try {
                g.disconnect();
                g.close();
            } catch (Exception ignored) {
            }
        }
    }

    /* ---------- Klassisches Bluetooth (SPP) ---------- */

    private void connectClassic(final String addr, final int my) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                BluetoothSocket s = null;
                boolean connected = false;
                try {
                    adapter.cancelDiscovery();
                    BluetoothDevice d = adapter.getRemoteDevice(addr);
                    s = d.createRfcommSocketToServiceRecord(SPP);
                    s.connect();
                    if (my != gen) {
                        s.close();
                        return;
                    }
                    sock = s;
                    connected = true;
                    emit(ev("conn", "ok", true));
                    InputStream in = s.getInputStream();
                    byte[] buf = new byte[256];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        emit(ev("data", "h", hex(buf, n)));
                    }
                } catch (Exception e) {
                    if (!connected) {
                        try {
                            if (s != null) s.close();
                        } catch (IOException ignored) {
                        }
                        if (my == gen) {
                            emit(ev("conn", "ok", false, "m", String.valueOf(e.getMessage())));
                        }
                        return;
                    }
                }
                if (my == gen) emit(ev("disc"));
            }
        });
        t.setDaemon(true);
        t.start();
    }

    /* ---------- BLE ---------- */

    private final BluetoothGattCallback gcb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gatt = g;
                g.discoverServices();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                boolean was = rxC != null;
                try {
                    g.close();
                } catch (Exception ignored) {
                }
                if (g == gatt) gatt = null;
                rxC = null;
                txC = null;
                emit(was ? ev("disc") : ev("conn", "ok", false, "m", "Status " + status));
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattCharacteristic rx = null, tx = null;
            for (BluetoothGattService s : g.getServices()) {
                rx = null;
                tx = null;
                for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                    int p = c.getProperties();
                    if (rx == null && (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY
                            | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) rx = c;
                    if (tx == null && (p & (BluetoothGattCharacteristic.PROPERTY_WRITE
                            | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) tx = c;
                }
                if (rx != null && tx != null) break;
            }
            if (rx == null || tx == null) {
                emit(ev("conn", "ok", false, "m", "Kein serieller BLE-Dienst gefunden"));
                g.disconnect();
                return;
            }
            pendingRx = rx;
            pendingTx = tx;
            g.setCharacteristicNotification(rx, true);
            BluetoothGattDescriptor d = rx.getDescriptor(CCCD);
            if (d == null) {
                finishBle();
                return;
            }
            boolean notify = (rx.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
            d.setValue(notify ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE);
            g.writeDescriptor(d);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            finishBle();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            if (v != null) emit(ev("data", "h", hex(v, v.length)));
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            wsem.release();
        }
    };

    private void finishBle() {
        rxC = pendingRx;
        txC = pendingTx;
        emit(ev("conn", "ok", true));
    }

    private void connectBle(final String addr) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                try {
                    BluetoothDevice d = adapter.getRemoteDevice(addr);
                    gatt = d.connectGatt(MainActivity.this, false, gcb, BluetoothDevice.TRANSPORT_LE);
                } catch (Exception e) {
                    emit(ev("conn", "ok", false, "m", String.valueOf(e.getMessage())));
                }
            }
        });
    }

    /* ---------- Bruecke zur Webseite ---------- */

    public class Bridge {

        @JavascriptInterface
        public void init() {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    if (granted()) {
                        emit(ev("perm", "ok", true, "bt", btOn()));
                    } else {
                        requestPermissions(needed(), 7);
                    }
                }
            });
        }

        @JavascriptInterface
        public String paired() {
            JSONArray a = new JSONArray();
            try {
                if (adapter != null && (Build.VERSION.SDK_INT < 31 || granted())) {
                    for (BluetoothDevice d : adapter.getBondedDevices()) {
                        JSONObject o = new JSONObject();
                        o.put("n", d.getName() == null ? "" : d.getName());
                        o.put("a", d.getAddress());
                        o.put("ble", d.getType() == BluetoothDevice.DEVICE_TYPE_LE);
                        a.put(o);
                    }
                }
            } catch (Exception ignored) {
            }
            return a.toString();
        }

        @JavascriptInterface
        public void scan(final boolean on) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    stopScan();
                    if (!on || !btOn()) return;
                    BluetoothLeScanner sc = adapter.getBluetoothLeScanner();
                    if (sc == null) return;
                    scanCb = new ScanCallback() {
                        @Override
                        public void onScanResult(int type, ScanResult r) {
                            BluetoothDevice d = r.getDevice();
                            emit(ev("scan", "n", d.getName() == null ? "" : d.getName(),
                                    "a", d.getAddress(), "r", r.getRssi()));
                        }
                    };
                    try {
                        sc.startScan(scanCb);
                    } catch (Exception e) {
                        scanCb = null;
                        return;
                    }
                    ui.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            stopScan();
                        }
                    }, 12000);
                }
            });
        }

        @JavascriptInterface
        public void connect(final String addr, final boolean ble) {
            closeAll();
            final int my = gen;
            if (!btOn()) {
                emit(ev("conn", "ok", false, "m", "Bluetooth ist am Handy ausgeschaltet"));
                return;
            }
            if (ble) connectBle(addr);
            else connectClassic(addr, my);
        }

        @JavascriptInterface
        public void write(String h) {
            final byte[] b;
            try {
                b = unhex(h);
            } catch (Exception e) {
                return;
            }
            io.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        BluetoothSocket s = sock;
                        BluetoothGatt g = gatt;
                        BluetoothGattCharacteristic tx = txC;
                        if (s != null) {
                            s.getOutputStream().write(b);
                            s.getOutputStream().flush();
                        } else if (g != null && tx != null) {
                            boolean noResp = (tx.getProperties()
                                    & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
                            for (int i = 0; i < b.length; i += 20) {
                                byte[] part = Arrays.copyOfRange(b, i, Math.min(b.length, i + 20));
                                tx.setWriteType(noResp ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                                        : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                                tx.setValue(part);
                                wsem.drainPermits();
                                g.writeCharacteristic(tx);
                                wsem.tryAcquire(400, TimeUnit.MILLISECONDS);
                            }
                        }
                    } catch (Exception e) {
                        emit(ev("disc"));
                    }
                }
            });
        }

        @JavascriptInterface
        public void disconnect() {
            closeAll();
        }
    }
}
