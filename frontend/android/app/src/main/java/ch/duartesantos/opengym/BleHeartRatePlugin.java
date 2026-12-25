package ch.duartesantos.opengym;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.util.Collections;
import java.util.List;

/**
 * A BLE heart rate sensor over the standard Heart Rate Service (a strap, an armband, a watch:
 * lib/heart-rate.js), for the live pulse of a workout. BleHeartRateService holds the
 * connection; this is the page's side: the permissions, the scan for a device, and whatever the
 * service has.
 *
 * Usage from JS:
 *   const BLE = registerPlugin('BleHeartRate');
 *   await BLE.status();                  // { supported, enabled, permissionsGranted, scanning, state, running, wid, device?, savedDevice?, latest? }
 *   await BLE.requestPermissions();      // { granted }
 *   await BLE.startScan({ timeoutMs, allDevices });   // { scanning: true }
 *   await BLE.stopScan();                // { scanning: false }
 *   await BLE.connect({ address, name });             // { ok, state, device: { address, name } }
 *   await BLE.disconnect({ forget });    // { ok }
 *   await BLE.startSession({ wid, address, name });   // { ok, start }
 *   await BLE.endSession({ wid, keepConnected });     // { ok }
 *   await BLE.samples({ since });        // { samples: [[atMs, bpm], ...] }
 *   await BLE.clearSamples();            // { ok }
 *   BLE.addListener('scanResult', fn);   // { address, name, rssi, hasHrService }
 *   BLE.addListener('scanError', fn);    // { code, message }
 *   BLE.addListener('heartRate', fn);    // { bpm, at, device: { address, name } }
 *   BLE.addListener('connectionState', fn);   // { state, device?, error? }
 *
 * A key with a ? is there only when there is something to say (no device yet, no error).
 * state is "disconnected", "connecting", "connected" (found, its services not read yet) or
 * "ready" (readings arrive). With "disconnected", error says why the last one went, such as
 * "gatt133" (never connected), "noService" (the device sends no heart rate right now) or
 * "foregroundServiceDenied". The service reconnects by itself as long as a device is wanted.
 * samples() holds every reading since the last startSession, and the service is what collects
 * them: with the page frozen or the app in the background they are all there when it asks.
 */
@CapacitorPlugin(
    name = "BleHeartRate",
    permissions = {
        @Permission(alias = "scan", strings = { Manifest.permission.BLUETOOTH_SCAN }),
        @Permission(alias = "connect", strings = { Manifest.permission.BLUETOOTH_CONNECT }),
        @Permission(alias = "location", strings = { Manifest.permission.ACCESS_FINE_LOCATION }),
    }
)
public class BleHeartRatePlugin extends Plugin {
    private static final String PREFS = "opengym_ble_hr";
    private static final long DEFAULT_SCAN_MS = 15_000;
    private static final long MIN_SCAN_MS = 1_000;
    private static final long MAX_SCAN_MS = 30_000;
    // ScanCallback's own codes are 1 to 4; these two came with Android 13.
    private static final int SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES = 5;
    private static final int SCAN_FAILED_SCANNING_TOO_FREQUENTLY = 6;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable stopScanRunnable = new Runnable() {
        @Override
        public void run() {
            stopScanning();
        }
    };
    /** Delivered on the main thread, as the plugin calls are. */
    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            scanResult(result);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            if (results == null) return;
            for (ScanResult result : results) scanResult(result);
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanFailed(errorCode);
        }
    };
    private volatile boolean scanning;
    private boolean allDevices = true;
    private BluetoothLeScanner scanner;

    @Override
    public void load() {
        BleHeartRateService.setListener(new BleHeartRateService.Listener() {
            @Override
            public void onSample(long atMs, int bpm, String address, String name) {
                JSObject e = new JSObject();
                e.put("bpm", bpm);
                e.put("at", atMs);
                e.put("device", deviceInfo(address, name));
                notifyListeners("heartRate", e);
            }

            @Override
            public void onState(String state, String address, String name, String error) {
                JSObject e = new JSObject();
                e.put("state", state);
                if (address != null && !address.isEmpty()) e.put("device", deviceInfo(address, name));
                if (error != null) e.put("error", error);
                notifyListeners("connectionState", e);
            }
        });
        super.load();
    }

    /** The page is going: no scan left running, and nothing more told to a listener that is gone. */
    @Override
    protected void handleOnDestroy() {
        stopScanning();
        BleHeartRateService.setListener(null);
        super.handleOnDestroy();
    }

    @PluginMethod
    public void status(PluginCall call) {
        Context ctx = getContext();
        if (ctx == null) {
            call.reject("no context");
            return;
        }
        SharedPreferences prefs = prefs(ctx);
        JSObject s = new JSObject();
        s.put("supported", BleHeartRateService.supported(ctx));
        s.put("enabled", BleHeartRateService.enabled(ctx));
        s.put("permissionsGranted", canScan(ctx) && canConnect(ctx));
        s.put("scanning", scanning);
        s.put("state", BleHeartRateService.state());
        String address = BleHeartRateService.stateAddress();
        if (!address.isEmpty()) s.put("device", deviceInfo(address, BleHeartRateService.stateName()));
        String saved = prefs.getString("address", "");
        if (saved != null && !saved.isEmpty()) s.put("savedDevice", deviceInfo(saved, prefs.getString("name", "")));
        long[] latest = BleHeartRateService.BUFFER.latest();
        if (latest != null) {
            JSObject l = new JSObject();
            l.put("at", latest[0]);
            l.put("bpm", latest[1]);
            s.put("latest", l);
        }
        s.put("running", BleHeartRateService.sessionActive());
        s.put("wid", BleHeartRateService.wid());
        s.put("sessionStart", BleHeartRateService.sessionStart());
        call.resolve(s);
    }

    /**
     * The base requestPermissions would ask for every alias of the plugin, location included on
     * Android 12 too, where the scan no longer needs it. This asks for what the phone's version
     * needs: scan and connect from Android 12, location before.
     */
    @Override
    @PluginMethod
    public void requestPermissions(PluginCall call) {
        Context ctx = getContext();
        if (ctx == null) {
            call.reject("no context");
            return;
        }
        if (canScan(ctx) && canConnect(ctx)) {
            JSObject r = new JSObject();
            r.put("granted", true);
            call.resolve(r);
            return;
        }
        requestPermissionForAliases(
                Build.VERSION.SDK_INT >= 31 ? new String[] {"scan", "connect"} : new String[] {"location"},
                call, "afterPermission");
    }

    /** Reached also when the phone said no: the answer is the permissions as they are now. */
    @PermissionCallback
    private void afterPermission(PluginCall call) {
        Context ctx = getContext();
        JSObject r = new JSObject();
        r.put("granted", ctx != null && canScan(ctx) && canConnect(ctx));
        call.resolve(r);
    }

    /**
     * Looks for devices for a while. With allDevices every device around is passed on that can
     * be picked, named or sending heart rate: a watch sends its heart rate only from its own
     * workout screen, and is to be found before that. Without, only the ones that send it.
     */
    @PluginMethod
    public void startScan(PluginCall call) {
        Context ctx = getContext();
        if (ctx == null) {
            call.reject("no context");
            return;
        }
        long timeout = Math.max(MIN_SCAN_MS, Math.min(MAX_SCAN_MS, number(call, "timeoutMs", DEFAULT_SCAN_MS)));
        allDevices = !Boolean.FALSE.equals(call.getBoolean("allDevices", Boolean.TRUE));
        if (!BleHeartRateService.supported(ctx)) {
            call.reject("no Bluetooth LE");
            return;
        }
        if (!canScan(ctx)) {
            call.reject("Bluetooth not allowed");
            return;
        }
        BluetoothAdapter adapter = adapter(ctx);
        if (adapter == null || !BleHeartRateService.enabled(ctx)) {
            call.reject("Bluetooth is off");
            return;
        }
        stopScanning();
        BluetoothLeScanner s;
        try {
            s = adapter.getBluetoothLeScanner();
        } catch (RuntimeException e) {
            s = null;
        }
        if (s == null) {
            call.reject("Bluetooth is off");
            return;
        }
        // With a filter the phone drops every other advertisement before it gets here. Without,
        // scanResult does, so that the page only sees what can be picked.
        List<ScanFilter> filters = allDevices ? null : Collections.singletonList(
                new ScanFilter.Builder().setServiceUuid(new ParcelUuid(BleHeartRateParser.HEART_RATE_SERVICE_UUID)).build());
        ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        try {
            s.startScan(filters, settings, scanCallback);
        } catch (RuntimeException e) {
            call.reject("scan failed");
            return;
        }
        scanner = s;
        scanning = true;
        main.postDelayed(stopScanRunnable, timeout);
        JSObject r = new JSObject();
        r.put("scanning", true);
        call.resolve(r);
    }

    @PluginMethod
    public void stopScan(PluginCall call) {
        stopScanning();
        JSObject r = new JSObject();
        r.put("scanning", false);
        call.resolve(r);
    }

    /** The device to read from now on; remembered, so that a session can start without it said. */
    @PluginMethod
    public void connect(PluginCall call) {
        Context ctx = getContext();
        if (ctx == null) {
            call.reject("no context");
            return;
        }
        String address = call.getString("address", "");
        if (address == null || address.isEmpty()) {
            call.reject("address is required");
            return;
        }
        if (!canConnect(ctx)) {
            call.reject("Bluetooth not allowed");
            return;
        }
        if (!BleHeartRateService.enabled(ctx)) {
            call.reject("Bluetooth is off");
            return;
        }
        String name = call.getString("name", "");
        if (name == null) name = "";
        Context app = ctx.getApplicationContext();
        prefs(app).edit().putString("address", address).putString("name", name).apply();
        try {
            BleHeartRateService.connect(app, address, name);
        } catch (RuntimeException e) {
            // A service may not be started from the background: the device is remembered for the
            // session, which starts the service in the front.
            call.reject("app is in the background");
            return;
        }
        JSObject r = new JSObject();
        r.put("ok", true);
        r.put("state", BleHeartRateService.state());
        r.put("device", deviceInfo(address, name));
        call.resolve(r);
    }

    @PluginMethod
    public void disconnect(PluginCall call) {
        Context ctx = getContext();
        if (ctx == null) {
            call.reject("no context");
            return;
        }
        Context app = ctx.getApplicationContext();
        BleHeartRateService.disconnect(app);
        if (Boolean.TRUE.equals(call.getBoolean("forget", Boolean.FALSE))) {
            prefs(app).edit().remove("address").remove("name").apply();
        }
        JSObject r = new JSObject();
        r.put("ok", true);
        call.resolve(r);
    }

    /**
     * The service comes to the front for a workout, and the readings start over. The device is
     * the one given or the one remembered. It is not started, rather than refused, when it
     * cannot be: the page goes on without a pulse.
     */
    @PluginMethod
    public void startSession(PluginCall call) {
        Context ctx = getContext();
        if (ctx == null) {
            call.reject("no context");
            return;
        }
        if (!canConnect(ctx)) {
            call.reject("Bluetooth not allowed");
            return;
        }
        Context app = ctx.getApplicationContext();
        SharedPreferences saved = prefs(app);
        String address = call.getString("address", "");
        String name = call.getString("name", "");
        if (address != null && !address.isEmpty()) {
            if (name == null) name = "";
            saved.edit().putString("address", address).putString("name", name).apply();
        } else {
            address = saved.getString("address", "");
            name = saved.getString("name", "");
        }
        if (address == null || address.isEmpty() || !BleHeartRateService.enabled(app)) {
            notStarted(call);
            return;
        }
        String wid = call.getString("wid", "");
        BleHeartRateService.BUFFER.clear();
        long start;
        try {
            start = BleHeartRateService.startSession(app, wid == null ? "" : wid, address, name == null ? "" : name);
        } catch (RuntimeException e) {
            notStarted(call);
            return;
        }
        JSObject r = new JSObject();
        r.put("ok", true);
        r.put("start", start);
        call.resolve(r);
    }

    /** The session is not running, and nothing is thrown at the page: it goes on without a pulse. */
    private static void notStarted(PluginCall call) {
        JSObject r = new JSObject();
        r.put("ok", false);
        r.put("start", 0);
        call.resolve(r);
    }

    @PluginMethod
    public void endSession(PluginCall call) {
        Context ctx = getContext();
        if (ctx == null) {
            call.reject("no context");
            return;
        }
        String wid = call.getString("wid", "");
        BleHeartRateService.endSession(ctx.getApplicationContext(), wid == null ? "" : wid,
                Boolean.TRUE.equals(call.getBoolean("keepConnected", Boolean.FALSE)));
        JSObject r = new JSObject();
        r.put("ok", true);
        call.resolve(r);
    }

    /** The readings since a moment, as [[atMs, bpm], ...]: the page's own format for them. */
    @PluginMethod
    public void samples(PluginCall call) {
        JSArray samples = new JSArray();
        for (long[] sample : BleHeartRateService.BUFFER.since(number(call, "since", 0))) {
            JSArray pair = new JSArray();
            pair.put(sample[0]);
            pair.put(sample[1]);
            samples.put(pair);
        }
        JSObject r = new JSObject();
        r.put("samples", samples);
        call.resolve(r);
    }

    @PluginMethod
    public void clearSamples(PluginCall call) {
        BleHeartRateService.BUFFER.clear();
        JSObject r = new JSObject();
        r.put("ok", true);
        call.resolve(r);
    }

    /** One advertisement, on the main thread. */
    private void scanResult(ScanResult result) {
        // Results queued before the scan was stopped are nobody's now.
        if (result == null || !scanning) return;
        BluetoothDevice device;
        String address;
        try {
            device = result.getDevice();
            address = device == null ? null : device.getAddress();
        } catch (RuntimeException e) {
            // Android 12+ without the connect permission: nothing to show for it.
            return;
        }
        if (address == null || address.isEmpty()) return;
        ScanRecord record = result.getScanRecord();
        String name = record == null ? null : record.getDeviceName();
        if (name == null || name.isEmpty()) {
            try {
                name = device.getName();
            } catch (RuntimeException e) {
                name = null;
            }
        }
        if (name == null) name = "";
        List<ParcelUuid> services = record == null ? null : record.getServiceUuids();
        boolean hasHrService = services != null && services.contains(new ParcelUuid(BleHeartRateParser.HEART_RATE_SERVICE_UUID));
        // Only what can be picked: with no filter, an unnamed device with no heart rate is noise.
        if (allDevices && name.isEmpty() && !hasHrService) return;
        JSObject e = new JSObject();
        e.put("address", address);
        e.put("name", name);
        e.put("rssi", result.getRssi());
        e.put("hasHrService", hasHrService);
        notifyListeners("scanResult", e);
    }

    private void scanFailed(int code) {
        scanning = false;
        main.removeCallbacks(stopScanRunnable);
        JSObject e = new JSObject();
        e.put("code", code);
        e.put("message", scanErrorMessage(code));
        notifyListeners("scanError", e);
    }

    private static String scanErrorMessage(int code) {
        switch (code) {
            case ScanCallback.SCAN_FAILED_ALREADY_STARTED:
                return "a scan is already running";
            case ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED:
                return "Bluetooth is busy, try again";
            case ScanCallback.SCAN_FAILED_INTERNAL_ERROR:
                return "Bluetooth error";
            case ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED:
                return "not supported on this phone";
            case SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES:
                return "Bluetooth is busy, try again";
            case SCAN_FAILED_SCANNING_TOO_FREQUENTLY:
                return "scanned too often, wait a moment";
            default:
                return "scan failed (" + code + ")";
        }
    }

    private void stopScanning() {
        main.removeCallbacks(stopScanRunnable);
        BluetoothLeScanner s = scanner;
        scanner = null;
        boolean was = scanning;
        scanning = false;
        if (s == null || !was) return;
        try {
            s.stopScan(scanCallback);
        } catch (RuntimeException ignored) {
            // Bluetooth went off, or the scan was over
        }
    }

    /** Android 12+: BLUETOOTH_SCAN. Before, the scan results count as location: fine location. */
    private static boolean canScan(Context ctx) {
        return granted(ctx, Build.VERSION.SDK_INT >= 31 ? Manifest.permission.BLUETOOTH_SCAN : Manifest.permission.ACCESS_FINE_LOCATION);
    }

    /** Android 12+: BLUETOOTH_CONNECT, for everything that talks to a device. Before: nothing asked for. */
    private static boolean canConnect(Context ctx) {
        return Build.VERSION.SDK_INT < 31 || granted(ctx, Manifest.permission.BLUETOOTH_CONNECT);
    }

    private static boolean granted(Context ctx, String permission) {
        try {
            return ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static BluetoothAdapter adapter(Context ctx) {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        try {
            return bm == null ? null : bm.getAdapter();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static JSObject deviceInfo(String address, String name) {
        JSObject d = new JSObject();
        d.put("address", address == null ? "" : address);
        d.put("name", name == null ? "" : name);
        return d;
    }

    // PluginCall.getLong only accepts a Long, and a JS timestamp often arrives as a Double
    // (or a Long when it no longer fits in an int). Number covers all three.
    private static long number(PluginCall call, String name, long fallback) {
        JSObject data = call.getData();
        if (data == null) return fallback;
        Object value = data.opt(name);
        if (value instanceof Number) return ((Number) value).longValue();
        return fallback;
    }
}
