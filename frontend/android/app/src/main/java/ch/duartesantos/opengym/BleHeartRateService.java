package ch.duartesantos.opengym;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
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
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import java.util.UUID;

/**
 * The BLE heart rate connection while a workout runs. BleHeartRatePlugin is the page's side.
 *
 * <p>A foreground service from the moment a session starts. A WebView the phone froze and an app
 * moved to the background are both called too late to keep a connection up: the service is. It
 * connects to the Heart Rate Service (0x180D) of one device, switches that service's
 * notifications on and puts every reading into {@link #BUFFER}, which the page reads back
 * whenever it wakes. A session starts it in front, from the page, since Android 12 does not let
 * a foreground service come up from the background; a device picked before a workout starts it
 * in the back, to show its state there.
 *
 * <p>Connection strategy: one GATT client at a time, a direct connection (autoConnect off) and
 * a 25 s watchdog on it. Whatever goes wrong, out of range, status 133, a watch that is not
 * sending its heart rate right now, a stack that said nothing in time, closes the client and
 * opens a new one 2, 4, 8 and then every 15 s, for as long as a device is wanted. With Bluetooth
 * on, the CPU is held through each wait: in suspend the uptime that runs Handler delays stands
 * still. The first connection that gets its notifications on starts the count again.
 *
 * <p>All of it runs on the main thread. The Bluetooth callbacks come in on a binder thread and
 * only post; a post that arrives after its client was closed finds another client or none, and
 * does nothing.
 *
 * <p>The card is not a rest alert (RestAlert): a silent one that says a heart rate sensor is
 * being read, opens the app when tapped, and goes away with the service. Local only, so that it
 * is never mirrored to a watch; what the watch gets from the rest timer, RestAlert.postWatchNotice,
 * is a notice that comes and goes.
 */
public class BleHeartRateService extends Service {
    static final String CHANNEL_ID = "opengym_ble_hr";
    // 3000 and 3001 are the gym reminder's (its card, its check); 41 and 42 are the rest's.
    static final int NOTIFICATION_ID = 3002;
    static final String ACTION_CONNECT = "ch.duartesantos.opengym.ble.CONNECT";
    static final String ACTION_SESSION = "ch.duartesantos.opengym.ble.SESSION";
    static final String ACTION_END = "ch.duartesantos.opengym.ble.END";

    // The channel's name and the card's title. A string of its own, not a resource: the
    // localization check (scripts/check-native-localizations.mjs) allows no Android string key
    // it does not list.
    private static final String TITLE = "Bluetooth heart rate";
    private static final long WATCHDOG_MS = 25_000;
    private static final long[] BACKOFF_MS = {2_000, 4_000, 8_000};
    private static final long RETRY_MS = 15_000;
    // How long the CPU is held past the moment the next try is due.
    private static final long CPU_GRACE_MS = 5_000;
    // How many tries in a row the CPU is held for. A sensor that is gone for good (off, out of
    // range, a watch that sends nothing) would else keep the phone awake for the whole workout.
    private static final int CPU_HELD_TRIES = 4;
    // Stop retrying an initial connection after this many consecutive failures (2+4+8+15+15s)
    // so workouts without watch heart-rate broadcast do not spin BLE in the background.
    private static final int MAX_INITIAL_FAILURES = 5;

    /** Every reading this process received. The plugin empties it when a session starts. */
    static final BleHeartRateParser.SampleBuffer BUFFER = new BleHeartRateParser.SampleBuffer();
    // The session the page started, the connection the service has: both outlive the instances,
    // the first because the page asks about it, the second because the page reads it on load.
    private static volatile boolean sessionActive;
    private static volatile String sessionWid = "";
    private static volatile long sessionStart;
    private static volatile String state = "disconnected";
    private static volatile String stateAddress = "";
    private static volatile String stateName = "";
    private static volatile Listener listener;

    /** What the page hears, on the main thread. Set by the plugin while it lives. */
    interface Listener {
        void onSample(long atMs, int bpm, String address, String name);
        void onState(String state, String address, String name, String error);
    }

    static void setListener(Listener next) {
        listener = next;
    }

    // ---- what the plugin asks for ----

    static boolean supported(Context ctx) {
        try {
            return ctx.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) && adapter(ctx) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** Whether Bluetooth is on. Without the connect permission (Android 12+) that counts as off. */
    static boolean enabled(Context ctx) {
        try {
            BluetoothAdapter a = adapter(ctx);
            return a != null && a.isEnabled();
        } catch (Exception e) {
            return false;
        }
    }

    private static BluetoothAdapter adapter(Context ctx) {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        return bm == null ? null : bm.getAdapter();
    }

    /** Connect to a device outside of a session; the service stays in the back. */
    static void connect(Context ctx, String address, String name) {
        ctx.startService(new Intent(ctx, BleHeartRateService.class).setAction(ACTION_CONNECT)
                .putExtra("address", address).putExtra("name", name));
    }

    /** A session from now on: the service comes to the front. Throws what startForegroundService does. */
    static long startSession(Context ctx, String wid, String address, String name) {
        long now = System.currentTimeMillis();
        sessionActive = true;
        sessionWid = wid == null ? "" : wid;
        sessionStart = now;
        Intent i = new Intent(ctx, BleHeartRateService.class).setAction(ACTION_SESSION)
                .putExtra("address", address).putExtra("name", name).putExtra("wid", sessionWid);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (RuntimeException e) {
            // Nothing started, so there is no session: the page must not find one on its next ask.
            sessionActive = false;
            sessionWid = "";
            throw e;
        }
        return sessionStart;
    }

    /**
     * The session is over. {@code wid} is the one the page means: a page that reloaded can end
     * the session it finds in status(), and an end for another workout ends nothing. The
     * connection stays when asked for, for a page that went on reading.
     */
    static void endSession(Context ctx, String wid, boolean keepConnected) {
        if (wid != null && !wid.isEmpty() && !wid.equals(sessionWid)) return;
        sessionActive = false;
        sessionWid = "";
        if (keepConnected) {
            try {
                // Says so to the service, which leaves the front and keeps the connection.
                ctx.startService(new Intent(ctx, BleHeartRateService.class).setAction(ACTION_END));
            } catch (RuntimeException e) {
                // In the background a service may not be started: then it is stopped instead.
                ctx.stopService(new Intent(ctx, BleHeartRateService.class));
            }
        } else {
            ctx.stopService(new Intent(ctx, BleHeartRateService.class));
        }
    }

    static void disconnect(Context ctx) {
        sessionActive = false;
        sessionWid = "";
        ctx.stopService(new Intent(ctx, BleHeartRateService.class));
    }

    static boolean sessionActive() {
        return sessionActive;
    }

    static String wid() {
        return sessionWid;
    }

    static long sessionStart() {
        return sessionStart;
    }

    static String state() {
        return state;
    }

    static String stateAddress() {
        return stateAddress;
    }

    static String stateName() {
        return stateName;
    }

    // ---- the service ----

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            // Still a client, and not ready: connect, discovery or the write hung.
            if (gatt != null && !ready) retry("timeout");
        }
    };
    private final Runnable reconnect = new Runnable() {
        @Override
        public void run() {
            open();
        }
    };
    /**
     * Only posts. Each callback is a binder thread's, and which client it belongs to is decided
     * on the main thread: one closed in the meantime is not this service's any more.
     */
    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(final BluetoothGatt g, final int status, final int newState) {
            handler.post(() -> connected(g, status, newState));
        }

        @Override
        public void onServicesDiscovered(final BluetoothGatt g, final int status) {
            handler.post(() -> discovered(g, status));
        }

        @Override
        public void onDescriptorWrite(final BluetoothGatt g, final BluetoothGattDescriptor d, final int status) {
            handler.post(() -> written(g, status));
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(final BluetoothGatt g, final BluetoothGattCharacteristic c) {
            // Up to Android 12 the value is read off the characteristic.
            handler.post(() -> changed(g, c.getUuid(), c.getValue()));
        }

        @Override
        public void onCharacteristicChanged(final BluetoothGatt g, final BluetoothGattCharacteristic c, final byte[] value) {
            // From Android 13 on it comes as a copy of its own, and this is the one called.
            handler.post(() -> changed(g, c.getUuid(), value));
        }
    };
    // The device the page asked for, "" for none.
    private String address = "";
    private String name = "";
    private boolean wantConnected;
    // The client of the current attempt, and the device it is for. Null in between attempts.
    private BluetoothGatt gatt;
    private String gattAddress = "";
    // From the descriptor write on: notifications are on and readings arrive.
    private boolean ready;
    private boolean everReady;
    private int failures;
    private PowerManager.WakeLock cpu;
    // Set by a start that already told the page why the service goes with it.
    private boolean toldWhyItEnds;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        toldWhyItEnds = false;
        String action = intent == null ? null : intent.getAction();
        if (ACTION_SESSION.equals(action)) {
            want(intent);
            wantConnected = true;
            everReady = false;
            failures = 0;
            // startForegroundService promised a foreground service: in front before anything
            // else. Not there and not stopped, and Android brings the app down.
            if (!goForeground()) {
                // No card, so no session. Only this session's own: a start that came behind it
                // has its own start to come here.
                if (sessionWid.equals(intent.getStringExtra("wid"))) {
                    sessionActive = false;
                    sessionWid = "";
                }
                toldWhyItEnds = true;
                setState("disconnected", "foregroundServiceDenied");
                // Not by startId: while the service lives, a startForegroundService still owed
                // its startForeground() brings the app down when its time is up.
                stopSelf();
                return START_NOT_STICKY;
            }
            open();
        } else if (ACTION_CONNECT.equals(action)) {
            want(intent);
            wantConnected = true;
            everReady = false;
            failures = 0;
            open();
        } else if (ACTION_END.equals(action)) {
            // Out of the shade; the connection stays while one is wanted and a device is set.
            stopForeground(STOP_FOREGROUND_REMOVE);
            if (!wantConnected || address.isEmpty()) {
                closeGatt();
                stopSelf(startId);
            }
        } else {
            wantConnected = false;
            closeGatt();
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        wantConnected = false;
        handler.removeCallbacksAndMessages(null);
        closeGatt();
        releaseCpu();
        stopForeground(STOP_FOREGROUND_REMOVE);
        // The page was told why this one goes (a start Android refused the foreground): what
        // it heard last has to stay that, and not a "stopped" that says less.
        if (!toldWhyItEnds) setState("disconnected", "stopped");
        super.onDestroy();
    }

    /** The device the start names, when it names one: without one the device asked for before stays. */
    private void want(Intent intent) {
        String a = intent.getStringExtra("address");
        if (a != null && !a.isEmpty()) address = a;
        String n = intent.getStringExtra("name");
        name = n == null ? "" : n;
    }

    /** Connect to the wanted device, or to the other one the page has just asked for. */
    private void open() {
        if (!wantConnected || address.isEmpty()) return;
        if (gatt != null && address.equals(gattAddress)) return;
        closeGatt();
        BluetoothAdapter adapter = adapter(this);
        if (adapter == null) {
            retry("bluetoothOff");
            return;
        }
        BluetoothDevice device = null;
        try {
            device = adapter.getRemoteDevice(address);
        } catch (RuntimeException e) {
            device = null;
        }
        if (device == null) {
            retry("badAddress");
            return;
        }
        setState("connecting", null);
        handler.postDelayed(watchdog, WATCHDOG_MS);
        try {
            // LE by name: left to the phone, a dual-mode device may be tried on classic first.
            gatt = device.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE);
        } catch (RuntimeException e) {
            retry(e.getClass().getSimpleName());
            return;
        }
        if (gatt == null) {
            // The stack hands back nothing while Bluetooth is off or turning on.
            retry("bluetoothOff");
            return;
        }
        gattAddress = address;
    }

    private void connected(BluetoothGatt g, int status, int newState) {
        if (g != gatt) return;
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            setState("connected", null);
            boolean looking;
            try {
                looking = gatt.discoverServices();
            } catch (RuntimeException e) {
                looking = false;
            }
            if (!looking) retry("discoveryFailed");
        } else {
            // A disconnect with GATT_SUCCESS is the device going away; any other status is the
            // stack's, 133 the usual one for a connection that never was.
            retry(status == BluetoothGatt.GATT_SUCCESS ? "disconnected" : "gatt" + status);
        }
    }

    private void discovered(BluetoothGatt g, int status) {
        if (g != gatt) return;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            retry("discovery" + status);
            return;
        }
        BluetoothGattCharacteristic measurement;
        try {
            BluetoothGattService service = gatt.getService(BleHeartRateParser.HEART_RATE_SERVICE_UUID);
            measurement = service == null ? null : service.getCharacteristic(BleHeartRateParser.HEART_RATE_MEASUREMENT_UUID);
        } catch (RuntimeException e) {
            measurement = null;
        }
        if (measurement == null) {
            // No heart rate here now: a watch sends it from its workout screen, and is asked again.
            retry("noService");
            return;
        }
        boolean listening;
        try {
            listening = gatt.setCharacteristicNotification(measurement, true);
        } catch (RuntimeException e) {
            listening = false;
        }
        if (!listening) {
            retry("notifyRefused");
            return;
        }
        BluetoothGattDescriptor cccd;
        try {
            cccd = measurement.getDescriptor(BleHeartRateParser.CCCD_UUID);
        } catch (RuntimeException e) {
            cccd = null;
        }
        if (cccd == null) {
            retry("noDescriptor");
            return;
        }
        int result = Build.VERSION.SDK_INT >= 33 ? enableNotifications(gatt, cccd) : (enableNotificationsBefore13(gatt, cccd) ? 0 : -1);
        // 0 is BluetoothStatusCodes.SUCCESS, which is GATT_SUCCESS.
        if (result != BluetoothGatt.GATT_SUCCESS) retry(result < 0 ? "descriptorWriteFailed" : "descriptor" + result);
        // Whether the device took it is onDescriptorWrite's to say.
    }

    /** Android 13+: 0 once the write is on its way, a BluetoothStatusCodes code or -1 when it is not. */
    private static int enableNotifications(BluetoothGatt g, BluetoothGattDescriptor cccd) {
        try {
            return g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** Up to Android 12: whether the write was taken. */
    @SuppressWarnings("deprecation")
    private static boolean enableNotificationsBefore13(BluetoothGatt g, BluetoothGattDescriptor cccd) {
        try {
            cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            return g.writeDescriptor(cccd);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void written(BluetoothGatt g, int status) {
        if (g != gatt) return;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            retry("descriptor" + status);
            return;
        }
        ready = true;
        everReady = true;
        failures = 0;
        handler.removeCallbacks(watchdog);
        releaseCpu();
        setState("ready", null);
    }

    private void changed(BluetoothGatt g, UUID characteristic, byte[] value) {
        // Only the measurement: a device notifies other characteristics of other services too.
        if (g != gatt || !BleHeartRateParser.HEART_RATE_MEASUREMENT_UUID.equals(characteristic)) return;
        int bpm = BleHeartRateParser.parseBpm(value);
        if (bpm <= 0) return;
        long now = System.currentTimeMillis();
        BUFFER.add(now, bpm);
        RestAlert.onHeartRateSample(getApplicationContext(), bpm, now);
        Listener l = listener;
        if (l != null) l.onSample(now, bpm, stateAddress, stateName);
    }

    /** The connection is gone: close it, say why, and try again later, with a growing wait. */
    private void retry(String error) {
        closeGatt();
        setState("disconnected", error);
        if (!wantConnected) return;
        failures++;
        if (!everReady && failures >= MAX_INITIAL_FAILURES) {
            wantConnected = false;
            sessionActive = false;
            sessionWid = "";
            toldWhyItEnds = true;
            releaseCpu();
            setState("disconnected", "giveUp");
            stopSelf();
            return;
        }
        long delay = (failures - 1) < BACKOFF_MS.length ? BACKOFF_MS[failures - 1] : RETRY_MS;
        // Held only with Bluetooth on: then the try is a wait that must be woken from. Off, the
        // try fails at once and a lock would only burn the battery: the last one is let go. After
        // the first tries the lock is let go as well: a wait that finds the phone asleep waits
        // for whatever else wakes it.
        if (enabled(this) && failures < CPU_HELD_TRIES) holdCpu(delay + CPU_GRACE_MS);
        else releaseCpu();
        handler.postDelayed(reconnect, delay);
    }

    /** Forgets the client first, so that a callback still queued for it does nothing. */
    private void closeGatt() {
        handler.removeCallbacks(watchdog);
        handler.removeCallbacks(reconnect);
        ready = false;
        BluetoothGatt old = gatt;
        gatt = null;
        if (old == null) return;
        try {
            old.disconnect();
            old.close();
        } catch (Exception ignored) {
            // gone with Bluetooth switched off
        }
    }

    private void holdCpu(long ms) {
        try {
            if (cpu == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm == null) return;
                cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "opengym:ble-hr");
                cpu.setReferenceCounted(false);
            }
            cpu.acquire(ms);
        } catch (Exception ignored) { /* the try is still queued */ }
    }

    private void releaseCpu() {
        try {
            if (cpu != null && cpu.isHeld()) cpu.release();
        } catch (Exception ignored) { /* already released by its timeout */ }
    }

    /** In front, with the card. False when Android would not have it: the caller has to stop. */
    private boolean goForeground() {
        try {
            Notification n = keepAliveNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
            return true;
        } catch (Exception e) {
            Log.w("openGym", "BLE heart rate: no foreground service", e);
            return false;
        }
    }

    /**
     * The card that keeps the service alive: silent, and local only. Local only because the
     * phone's notifications are mirrored to a paired watch (an Honor Watch shows what they say),
     * and a card that is up the whole workout would be a permanent line on the wrist. What goes
     * to the watch is RestAlert.postWatchNotice, notices that come and go.
     */
    @SuppressWarnings("deprecation")
    private Notification keepAliveNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
            // Silent and out of the way: no sound, no badge, folded away in the shade.
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, TITLE, NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat_dumbbell)
                .setContentTitle(TITLE)
                .setContentText(!name.isEmpty() ? name : address)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setLocalOnly(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(openApp());
        if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_LOW);
        return b.build();
    }

    private PendingIntent openApp() {
        Intent i = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(this, NOTIFICATION_ID, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void setState(String next, String error) {
        state = next;
        stateAddress = address;
        stateName = name;
        Listener l = listener;
        if (l != null) l.onState(next, stateAddress, stateName, error);
    }
}
