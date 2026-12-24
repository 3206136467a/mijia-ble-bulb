package com.blebulb.app.automation;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import com.blebulb.app.R;
import com.blebulb.app.ble.BleBulbManager;
import com.blebulb.app.mesh.Fe95MiotClient;
import com.blebulb.app.mesh.MiotMeshControl;
import com.blebulb.app.mesh.MiotMeshLogin;

import java.util.List;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Best-effort background renewal of the bulb's own delay-off timer. */
public final class AwayMonitorService extends Service implements BleBulbManager.Listener,
        BleBulbManager.MeshBridge, Fe95MiotClient.Callback, MiotMeshLogin.Listener {
    public static final String ACTION_PREPARE = "com.blebulb.app.away.PREPARE";
    public static final String ACTION_BACKGROUND = "com.blebulb.app.away.BACKGROUND";
    public static final String ACTION_ARM = "com.blebulb.app.away.ARM";
    public static final String ACTION_ACTIVITY_RELEASED = "com.blebulb.app.away.ACTIVITY_RELEASED";
    public static final String ACTION_CONFIGURE = "com.blebulb.app.away.CONFIGURE";
    public static final String ACTION_OWNER_READY = "com.blebulb.app.away.OWNER_READY";
    public static final String ACTION_STOP = "com.blebulb.app.away.STOP";
    public static final String ACTION_RELEASED = "com.blebulb.app.away.RELEASED";
    private static final String CHANNEL = "away_monitor";
    private static final int NOTIFICATION_ID = 4108;
    private static final long RETRY_MS = 30000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private BleBulbManager ble;
    private Fe95MiotClient fe95;
    private MiotMeshLogin login;
    private MiotMeshControl ctl;
    private AwayTimer timer;
    private PowerManager.WakeLock wakeLock;
    private String targetMac = "";
    private String targetKey = "";
    private boolean foreground, backgroundRequested, ready, connecting, destroyed, activityHandoffPending;
    private int generation;
    private long wakeLockAttemptAt;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (timer != null) timer.tick(SystemClock.elapsedRealtime());
            if (backgroundRequested && SystemClock.elapsedRealtime() - wakeLockAttemptAt > 45000L) acquireWakeLock();
            if (!destroyed) main.postDelayed(this, 1000L);
        }
    };
    private final Runnable retry = new Runnable() {
        @Override public void run() {
            if (backgroundRequested && AwaySettings.hasWork(AwayMonitorService.this) && !ready) connect();
        }
    };
    private final Runnable connectTimeout = new Runnable() {
        @Override public void run() {
            if (connecting && !ready) failed("连接超时；系统可能暂停了后台续期");
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        createChannel();
        timer = new AwayTimer(new AwayTimer.Driver() {
            @Override public boolean queue(boolean power, int value, String tag) {
                if (ctl == null) return false;
                byte[] plain;
                if (power) plain = value < 0 ? ctl.buildYglcGetOn() : ctl.buildYglcSetOn(value == 1);
                else plain = value < 0 ? ctl.buildYglcGetDelayOff() : ctl.buildYglcSetDelayOff(value);
                return send(plain, tag);
            }
            @Override public void discard(String tag) {
                if (fe95 != null) fe95.cancelPendingMiotBle(tag);
            }
            @Override public void status(String message) { setStatus(message); }
            @Override public void confirmed(int minutes) {
                AwaySettings.confirmed(AwayMonitorService.this);
                if (minutes == 0 && activityHandoffPending) {
                    if (AwaySettings.enabled(AwayMonitorService.this)) {
                        AwaySettings.resumeAfterHandoff(AwayMonitorService.this);
                        backgroundRequested = false;
                        disconnectCurrent();
                        AwaySettings.owner(AwayMonitorService.this, AwaySettings.OWNER_ACTIVITY);
                        sendBroadcast(new Intent(ACTION_OWNER_READY).setPackage(getPackageName()));
                        update("已安全移交给前台；灯泡倒计时已核对");
                        stopServiceNow();
                    } else {
                        AwaySettings.cancelled(AwayMonitorService.this);
                        AwaySettings.owner(AwayMonitorService.this, AwaySettings.OWNER_NONE);
                        sendBroadcast(new Intent(ACTION_RELEASED).setPackage(getPackageName()));
                        update("已关闭；取消倒计时已确认");
                        stopServiceNow();
                    }
                } else if (minutes == 0 && AwaySettings.cancelling(AwayMonitorService.this)) {
                    AwaySettings.markCancelled(AwayMonitorService.this);
                    AwaySettings.cancelled(AwayMonitorService.this);
                    update("已确认取消灯泡倒计时");
                    AwaySettings.owner(AwayMonitorService.this, AwaySettings.OWNER_NONE);
                    sendBroadcast(new Intent(ACTION_RELEASED).setPackage(getPackageName()));
                    stopServiceNow();
                } else {
                    update(minutes > 0 ? "已回读确认设备倒计时；后台可能受系统省电影响"
                            : "已确认灯泡倒计时关闭；等待下次开灯");
                }
            }
            @Override public void reconnect() { failed("续期连续未确认，准备重新连接"); }
        });
        main.post(tick);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? "" : intent.getAction();
        if (ACTION_STOP.equals(action) || !AwaySettings.hasWork(this)) {
            stopServiceNow();
            return START_NOT_STICKY;
        }
        if (!loadTarget()) {
            setStatus("自动关灯配置不完整，请在 App 中重新设置");
            stopServiceNow();
            return START_NOT_STICKY;
        }
        try {
            startForegroundNotice(AwaySettings.status(this));
        } catch (RuntimeException e) {
            setStatus("后台服务未能启动；离家关灯未确认");
            stopServiceNow();
            return START_NOT_STICKY;
        }
        timer.configure(AwaySettings.enabled(this), AwaySettings.cancelling(this), AwaySettings.minutes(this));
        if (ACTION_ARM.equals(action)) {
            if (AwaySettings.OWNER_PENDING.equals(AwaySettings.owner(this))) {
                backgroundRequested = false;
                ready = false;
                connecting = false;
                setStatus("等待前台交接 BLE 连接权；尚未续期");
                return START_NOT_STICKY;
            }
            backgroundRequested = false;
            AwaySettings.owner(this, AwaySettings.OWNER_ACTIVITY);
            setStatus("已启用；等待前台 BLE 连接验证");
        } else if (ACTION_BACKGROUND.equals(action)) {
            activityHandoffPending = false;
            backgroundRequested = true;
            AwaySettings.owner(this, AwaySettings.OWNER_SERVICE);
            acquireWakeLock();
            connect();
        } else if (ACTION_PREPARE.equals(action)) {
            activityHandoffPending = true;
            backgroundRequested = true;
            AwaySettings.owner(this, AwaySettings.OWNER_SERVICE);
            acquireWakeLock();
            timer.configure(false, true, AwaySettings.minutes(this));
            if (ready) {
                update("前台正在等待灯泡倒计时取消确认…");
            } else if (connecting) {
                update("等待 BLE 连接就绪后确认取消；前台暂不另建连接");
            } else {
                connect();
            }
        } else if (ACTION_CONFIGURE.equals(action)) {
            if (AwaySettings.OWNER_SERVICE.equals(AwaySettings.owner(this))) {
                backgroundRequested = true;
                connect();
            }
        } else if (ACTION_ACTIVITY_RELEASED.equals(action)) {
            backgroundRequested = AwaySettings.hasWork(this);
            if (backgroundRequested) {
                AwaySettings.owner(this, AwaySettings.OWNER_SERVICE);
                connect();
            } else {
                AwaySettings.owner(this, AwaySettings.OWNER_NONE);
                stopServiceNow();
            }
        }
        return START_NOT_STICKY;
    }

    private boolean loadTarget() {
        targetMac = AwaySettings.mac(this);
        targetKey = AwaySettings.key(this);
        return targetMac.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")
                && targetKey.matches("(?i)[0-9a-f]{64}");
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL, "离家关灯续期", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("尽力续期灯泡自带倒计时；系统休眠可能暂停续期");
        manager.createNotificationChannel(channel);
    }

    private void acquireWakeLock() {
        wakeLockAttemptAt = SystemClock.elapsedRealtime();
        if (wakeLock != null && wakeLock.isHeld()) return;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null) return;
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, getPackageName() + ":away-monitor");
        wakeLock.setReferenceCounted(false);
        try { wakeLock.acquire(60000L); }
        catch (RuntimeException e) { wakeLock = null; setStatus("系统未允许临时唤醒；后台续期可能暂停"); }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }

    private void startForegroundNotice(String message) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_launcher).setContentTitle("离家关灯（实验）")
                .setContentText(notificationText(message)).setOnlyAlertOnce(true).setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE);
        Notification n = builder.build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        else startForeground(NOTIFICATION_ID, n);
        foreground = true;
    }

    private void update(String message) {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_launcher).setContentTitle("离家关灯（实验）")
                .setContentText(notificationText(message)).setOnlyAlertOnce(true).setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE);
        manager.notify(NOTIFICATION_ID, builder.build());
    }

    private void setStatus(String message) {
        AwaySettings.status(this, message);
        update(message);
    }

    private String notificationText(String message) {
        long confirmedAt = AwaySettings.confirmedAt(this);
        String at = confirmedAt == 0 ? "尚无确认" : new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date(confirmedAt));
        String text = message + " · 最后确认 " + at;
        return text.length() > 100 ? text.substring(0, 97) + "..." : text;
    }

    private void connect() {
        if (!backgroundRequested || destroyed || ready || connecting || !AwaySettings.hasWork(this)) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            setStatus("缺少蓝牙权限；灯泡仍可能按最后一次倒计时自动关闭");
            scheduleRetry();
            return;
        }
        BluetoothManager manager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            setStatus("蓝牙未开启；灯泡仍可能按最后一次倒计时自动关闭");
            scheduleRetry();
            return;
        }
        if (ble == null) {
            ble = new BleBulbManager(this, this);
            ble.setMeshBridge(this);
        }
        connecting = true;
        int expected = ++generation;
        update("正在连接固定灯泡…");
        main.removeCallbacks(connectTimeout);
        main.postDelayed(connectTimeout, 18000L);
        try { ble.connect(targetMac); }
        catch (RuntimeException e) { if (expected == generation) failed("无法连接灯泡"); }
    }

    private void scheduleRetry() {
        main.removeCallbacks(retry);
        if (backgroundRequested && AwaySettings.hasWork(this)) main.postDelayed(retry, RETRY_MS);
    }

    private void failed(String reason) {
        if (destroyed) return;
        ready = false;
        connecting = false;
        main.removeCallbacks(connectTimeout);
        invalidateSession();
        if (ble != null) ble.disconnect();
        timer.connected(false);
        if (activityHandoffPending) {
            setStatus(reason + "；取消未确认，继续重试；前台连接暂不接管");
            backgroundRequested = true;
            AwaySettings.owner(this, AwaySettings.OWNER_SERVICE);
            scheduleRetry();
            return;
        }
        setStatus(reason + "；停止续期，设备倒计时仍可能生效");
        scheduleRetry();
    }

    private boolean send(byte[] plain) { return send(plain, "away-timer"); }

    private boolean send(byte[] plain, String tag) {
        if (plain == null || !ready || ctl == null || fe95 == null) return false;
        return fe95.writeMiotBle(ctl.buildEncryptedFrame(plain), tag);
    }

    private void disconnectCurrent() {
        ++generation;
        main.removeCallbacks(connectTimeout);
        main.removeCallbacks(retry);
        connecting = false;
        ready = false;
        invalidateSession();
        if (ble != null) ble.disconnect();
        timer.connected(false);
    }

    private void invalidateSession() {
        if (fe95 != null) fe95.onDisconnected();
        fe95 = null;
        login = null;
        ctl = null;
    }

    private void stopWhenIdle() {
        if (!AwaySettings.hasWork(this) && !backgroundRequested) stopServiceNow();
    }

    private void stopServiceNow() {
        backgroundRequested = false;
        activityHandoffPending = false;
        releaseWakeLock();
        disconnectCurrent();
        if (foreground) stopForeground(true);
        foreground = false;
        stopSelf();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        releaseWakeLock();
        disconnectCurrent();
        super.onDestroy();
    }

    @Override public void onScanState(boolean scanning) { }
    @Override public void onDeviceFound(BleBulbManager.DeviceInfo info) { }
    @Override public void onConnected(String name, String address, String svc, String tx, String rx) { }
    @Override public void onDisconnected() { if (backgroundRequested) failed("灯泡连接已断开"); }
    @Override public void onError(String message) { if (backgroundRequested) failed("连接错误：" + message); }
    @Override public void onLog(String line) { }

    @Override public void onMeshGattConnected(android.bluetooth.BluetoothGatt gatt) { }
    @Override public void onMeshServicesDiscovered(android.bluetooth.BluetoothGatt gatt, int status) {
        if (!backgroundRequested || status != android.bluetooth.BluetoothGatt.GATT_SUCCESS
                || gatt.getService(Fe95MiotClient.SVC_FE95) == null) {
            failed("无法识别灯泡 FE95 服务");
            return;
        }
        fe95 = new Fe95MiotClient(this);
        if (!fe95.onServicesDiscovered(gatt)) failed("灯泡服务初始化失败");
    }
    @Override public void onMeshCharacteristicChanged(android.bluetooth.BluetoothGatt gatt,
            android.bluetooth.BluetoothGattCharacteristic characteristic) {
        if (fe95 != null) fe95.onCharacteristicChanged(gatt, characteristic, null);
    }
    @Override public void onMeshDescriptorWrite(android.bluetooth.BluetoothGatt gatt,
            android.bluetooth.BluetoothGattDescriptor descriptor, int status) {
        if (status != android.bluetooth.BluetoothGatt.GATT_SUCCESS) failed("灯泡通知订阅失败");
        else if (fe95 != null) fe95.onDescriptorWrite(status);
    }
    @Override public void onMeshCharacteristicWrite(android.bluetooth.BluetoothGatt gatt,
            android.bluetooth.BluetoothGattCharacteristic characteristic, int status) {
        if (status != android.bluetooth.BluetoothGatt.GATT_SUCCESS) failed("灯泡数据写入失败");
        else if (fe95 != null) fe95.onCharacteristicWrite(status);
    }
    @Override public void onMeshMtuChanged(android.bluetooth.BluetoothGatt gatt, int mtu, int status) {
        if (fe95 != null) fe95.onMtuChanged(mtu, status);
    }
    @Override public void onMeshDisconnected() { if (backgroundRequested) failed("灯泡 BLE 已断开"); }

    @Override public void onFe95Ready() {
        if (!backgroundRequested || login != null) return;
        login = new MiotMeshLogin(this);
        try {
            login.setLtmk(MiotMeshLogin.hexBytes(targetKey));
            if (fe95 != null) fe95.write10(login.start());
        } catch (Exception e) { failed("Mesh 登录启动失败"); }
    }
    @Override public void onFe95Notify(byte[] data, boolean from0010) {
        if (login == null || fe95 == null || data == null) return;
        List<byte[]> writes;
        try { writes = login.notify(from0010, data); }
        catch (RuntimeException e) { failed("Mesh 登录响应无效"); return; }
        if (writes == null) return;
        for (byte[] frame : writes) {
            if (frame.length == 4 && ((frame[0] & 0xff) == 0x50 || (frame[0] & 0xff) == 0xa4)) fe95.write10(frame);
            else fe95.write16(frame);
        }
    }
    @Override public void onFe95Error(String message) { if (backgroundRequested) failed("BLE 写入失败：" + message); }
    @Override public void onFe95Log(String line) { }
    @Override public void onLoginComplete(byte[] sessionKey) {
        if (!backgroundRequested || sessionKey == null || sessionKey.length != 64) { failed("Mesh 登录失败"); return; }
        ctl = new MiotMeshControl(sessionKey);
        if (fe95 == null || !fe95.hasMiotBle()) { failed("灯泡没有 mi.miot.ble 通道"); return; }
        fe95.subscribeMiotBle();
    }
    @Override public void onLoginFailed(String reason) { failed("Mesh 登录失败：" + reason); }
    @Override public void onMiotBleReady() {
        if (!backgroundRequested || ctl == null) return;
        connecting = false;
        ready = true;
        main.removeCallbacks(connectTimeout);
        timer.connected(true);
        update("已连接；正在读取真实状态");
    }
    @Override public void onMiotBleNotify(byte[] data) {
        if (!ready || ctl == null || data == null) return;
        try {
            byte[] plain = ctl.decryptMiotFrame(data);
            if (plain == null) return;
            if (plain.length >= 3 && (plain[0] & 0xff) == 0x03) {
                long now = SystemClock.elapsedRealtime();
                MiotMeshControl.YglcState state = MiotMeshControl.parseYglcNotify(plain);
                if (state != null && state.siid == 2 && state.piid == 1) timer.power(state.value, now);
                else if (state != null && state.siid == 3 && state.piid == 3) timer.timer(state.value, now);
            }
        } catch (RuntimeException e) {
            setStatus("灯泡状态回读异常；续期未确认");
        }
    }
    @Override public void onMiotBleWriteDispatched(String tag) {
        if (timer != null) timer.dispatched(tag, SystemClock.elapsedRealtime());
    }
    @Override public void onMiotSpecNotify(byte[] data) { }
}
