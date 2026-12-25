package com.blebulb.app.automation;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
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
import com.blebulb.app.widget.WidgetPowerService;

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
    public static final String ACTION_WIDGET_POWER = "com.blebulb.app.away.WIDGET_POWER";
    public static final String EXTRA_HANDOFF_SEQ = "away_handoff_seq";
    private static final String CHANNEL = "away_monitor";
    private static final int NOTIFICATION_ID = 4108;
    private static final long RETRY_MS = 15000L;
    private static final long HANDOFF_SETTLE_MS = 250L;
    private static final long BG_CONNECT_SETTLE_MS = 350L;

    private static volatile boolean serviceRunning = false;
    private static volatile boolean holdingGatt = false;

    public static boolean isRunning() { return serviceRunning; }
    public static boolean isHoldingGatt() { return serviceRunning && holdingGatt; }

    private final Handler main = new Handler(Looper.getMainLooper());
    private BleBulbManager ble;
    private Fe95MiotClient fe95;
    private MiotMeshLogin login;
    private MiotMeshControl ctl;
    private AwayTimer timer;
    private PowerManager.WakeLock wakeLock;
    private String targetMac = "";
    private String targetKey = "";
    private boolean foreground, backgroundRequested, ready, connecting, destroyed;
    private int generation;
    private int pendingWidgetPower = -1;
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
    private final Runnable delayedConnect = new Runnable() {
        @Override public void run() {
            if (backgroundRequested && AwaySettings.hasWork(AwayMonitorService.this) && !ready && !connecting) {
                connect();
            }
        }
    };
    private final Runnable handoffReleaseTask = new Runnable() {
        @Override public void run() {
            if (destroyed || backgroundRequested) return;
            if (AwaySettings.hasWork(AwayMonitorService.this)) {
                AwaySettings.owner(AwayMonitorService.this, AwaySettings.OWNER_ACTIVITY);
                AwaySettings.log("[away-svc] released GATT to activity (standby kept)");
                update("前台已接管控制；后台服务待命中");
                sendBroadcast(new Intent(ACTION_OWNER_READY).setPackage(getPackageName()));
            } else {
                AwaySettings.owner(AwayMonitorService.this, AwaySettings.OWNER_NONE);
                AwaySettings.log("[away-svc] released GATT and stopping (no work)");
                sendBroadcast(new Intent(ACTION_RELEASED).setPackage(getPackageName()));
                stopServiceNow();
            }
        }
    };
    private final Runnable connectTimeout = new Runnable() {
        @Override public void run() {
            if (connecting && !ready) failed("连接超时；系统可能暂停了后台续期");
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        serviceRunning = true;
        createChannel();
        timer = new AwayTimer(new AwayTimer.Driver() {
            @Override public boolean queue(boolean power, int value, String tag) {
                if (ctl == null) return false;
                byte[] plain;
                if (power) plain = value < 0 ? ctl.buildYglcGetOn() : ctl.buildYglcSetOn(value == 1);
                else plain = value < 0 ? ctl.buildYglcGetDelayOff() : ctl.buildYglcSetDelayOff(value);
                AwaySettings.log("[away-svc] tx " + (power ? "power" : "delay") + "=" + value + " tag=" + tag);
                return send(plain, tag);
            }
            @Override public void discard(String tag) {
                if (fe95 != null) fe95.cancelPendingMiotBle(tag);
            }
            @Override public void status(String message) { setStatus(message); }
            @Override public void confirmed(int minutes) {
                AwaySettings.confirmed(AwayMonitorService.this);
                AwaySettings.log("[away-svc] confirmed delay=" + minutes);
                if (minutes == 0 && AwaySettings.cancelling(AwayMonitorService.this)) {
                    AwaySettings.markCancelled(AwayMonitorService.this);
                    AwaySettings.cancelled(AwayMonitorService.this);
                    update("已确认取消灯泡倒计时");
                    AwaySettings.owner(AwayMonitorService.this, AwaySettings.OWNER_NONE);
                    sendBroadcast(new Intent(ACTION_RELEASED).setPackage(getPackageName()));
                    stopServiceNow();
                } else {
                    setStatus(minutes > 0 ? "已回读确认设备倒计时；后台可能受系统省电影响"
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
            if (!foreground && Build.VERSION.SDK_INT >= 26) {
                try { startForegroundNotice("正在停止离家关灯服务…"); } catch (RuntimeException ignore) { }
            }
            AwaySettings.log("[away-svc] stop action=" + action);
            stopServiceNow();
            return START_NOT_STICKY;
        }
        if (!loadTarget()) {
            setStatus("自动关灯配置不完整，请在 App 中重新设置");
            if (!foreground && Build.VERSION.SDK_INT >= 26) {
                try { startForegroundNotice("自动关灯配置不完整"); } catch (RuntimeException ignore) { }
            }
            stopServiceNow();
            return START_NOT_STICKY;
        }
        try {
            if (!foreground) startForegroundNotice(AwaySettings.status(this));
        } catch (RuntimeException e) {
            AwaySettings.log("[away-svc] startForeground failed: " + e.getClass().getSimpleName());
            setStatus("后台服务未能启动；离家关灯未确认");
            stopServiceNow();
            return START_NOT_STICKY;
        }
        int intentSeq = intent == null ? 0 : intent.getIntExtra(EXTRA_HANDOFF_SEQ, 0);
        int currentSeq = AwaySettings.handoffSeq(this);
        if (intentSeq > 0 && intentSeq < currentSeq) {
            AwaySettings.log("[away-svc] ignore stale action=" + action + " seq=" + intentSeq + " cur=" + currentSeq);
            return START_NOT_STICKY;
        }
        AwaySettings.log("[away-svc] action=" + action + " seq=" + intentSeq);
        timer.configure(AwaySettings.enabled(this), AwaySettings.cancelling(this), AwaySettings.minutes(this));
        if (ACTION_ARM.equals(action)) {
            main.removeCallbacks(delayedConnect);
            main.removeCallbacks(handoffReleaseTask);
            backgroundRequested = false;
            pendingWidgetPower = -1;
            releaseWakeLock();
            if (holdingGatt || connecting || ready) disconnectCurrent();
            AwaySettings.owner(this, AwaySettings.OWNER_ACTIVITY);
            update("前台控制中；后台待命保护已就绪");
        } else if (ACTION_BACKGROUND.equals(action)) {
            main.removeCallbacks(handoffReleaseTask);
            backgroundRequested = true;
            AwaySettings.owner(this, AwaySettings.OWNER_SERVICE);
            acquireWakeLock();
            if (!ready && !connecting) {
                update(AwaySettings.cancelling(this) ? "后台正在确认取消灯泡倒计时…" : "后台已接管，准备连接灯泡…");
                main.removeCallbacks(delayedConnect);
                main.postDelayed(delayedConnect, BG_CONNECT_SETTLE_MS);
            }
        } else if (ACTION_PREPARE.equals(action)) {
            // 立即释放后台 BLE 连接权给前台，不取消灯泡倒计时，也不阻塞前台重连
            main.removeCallbacks(delayedConnect);
            main.removeCallbacks(handoffReleaseTask);
            backgroundRequested = false;
            pendingWidgetPower = -1;
            releaseWakeLock();
            boolean wasHolding = holdingGatt || connecting || ready;
            disconnectCurrent();
            if (wasHolding) {
                update("正在移交蓝牙连接到前台…");
                main.postDelayed(handoffReleaseTask, HANDOFF_SETTLE_MS);
            } else {
                handoffReleaseTask.run();
            }
        } else if (ACTION_CONFIGURE.equals(action)) {
            if (AwaySettings.OWNER_SERVICE.equals(AwaySettings.owner(this))) {
                backgroundRequested = true;
                connect();
            }
        } else if (ACTION_ACTIVITY_RELEASED.equals(action)) {
            main.removeCallbacks(handoffReleaseTask);
            backgroundRequested = AwaySettings.hasWork(this);
            if (backgroundRequested) {
                AwaySettings.owner(this, AwaySettings.OWNER_SERVICE);
                acquireWakeLock();
                main.removeCallbacks(delayedConnect);
                main.postDelayed(delayedConnect, BG_CONNECT_SETTLE_MS);
            } else {
                AwaySettings.owner(this, AwaySettings.OWNER_NONE);
                stopServiceNow();
            }
        } else if (ACTION_WIDGET_POWER.equals(action)) {
            int power = intent == null ? -1 : intent.getIntExtra(WidgetPowerService.EXTRA_POWER, -1);
            if ((power == 0 || power == 1) && backgroundRequested
                    && AwaySettings.enabled(this) && !AwaySettings.cancelling(this)) {
                if (ready && timer != null) {
                    pendingWidgetPower = -1;
                    timer.requestPower(power == 1, SystemClock.elapsedRealtime());
                    update(power == 1 ? "桌面组件：正在开灯并续期倒计时…" : "桌面组件：正在关灯并取消倒计时…");
                } else {
                    pendingWidgetPower = power;
                    main.removeCallbacks(retry);
                    main.removeCallbacks(delayedConnect);
                    connect();
                }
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
        if (wakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, getPackageName() + ":away-monitor");
            wakeLock.setReferenceCounted(false);
        }
        try { wakeLock.acquire(60000L); }
        catch (RuntimeException e) { wakeLock = null; setStatus("系统未允许临时唤醒；后台续期可能暂停"); }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }

    private PendingIntent contentIntent() {
        Intent launch = new Intent(this, com.blebulb.app.MainActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, NOTIFICATION_ID, launch, flags);
    }

    private void startForegroundNotice(String message) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_launcher).setContentTitle("离家关灯（实验）")
                .setContentText(notificationText(message)).setOnlyAlertOnce(true).setOngoing(true)
                .setContentIntent(contentIntent()).setCategory(Notification.CATEGORY_SERVICE);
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
                .setContentIntent(contentIntent()).setCategory(Notification.CATEGORY_SERVICE);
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
        main.removeCallbacks(delayedConnect);
        connecting = true;
        holdingGatt = true;
        int expected = ++generation;
        AwaySettings.log("[away-svc] connect gen=" + expected + " mac=" + targetMac);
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
        AwaySettings.log("[away-svc] failed: " + reason);
        ready = false;
        connecting = false;
        main.removeCallbacks(connectTimeout);
        main.removeCallbacks(delayedConnect);
        invalidateSession();
        if (ble != null) ble.disconnect();
        holdingGatt = false;
        timer.connected(false);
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
        main.removeCallbacks(delayedConnect);
        main.removeCallbacks(retry);
        connecting = false;
        ready = false;
        invalidateSession();
        if (ble != null) ble.disconnect();
        holdingGatt = false;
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
        pendingWidgetPower = -1;
        main.removeCallbacks(handoffReleaseTask);
        releaseWakeLock();
        disconnectCurrent();
        if (foreground) stopForeground(true);
        foreground = false;
        stopSelf();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        destroyed = true;
        serviceRunning = false;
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
        AwaySettings.log("[away-svc] FE95 ready, start login");
        login = new MiotMeshLogin(this);
        try {
            login.setLtmk(MiotMeshLogin.hexBytes(targetKey));
            if (fe95 != null) fe95.write10(login.start());
        } catch (Exception e) { failed("Mesh 登录启动失败"); }
    }
    @Override public void onFe95Notify(byte[] data, boolean from0010) {
        final MiotMeshLogin currentLogin = login;
        final Fe95MiotClient currentClient = fe95;
        if (currentLogin == null || currentClient == null || data == null || destroyed || !backgroundRequested) return;
        List<byte[]> writes;
        try { writes = currentLogin.notify(from0010, data); }
        catch (RuntimeException e) { failed("Mesh 登录响应无效"); return; }
        if (writes == null) return;
        for (byte[] frame : writes) {
            if (frame.length == 4 && ((frame[0] & 0xff) == 0x50 || (frame[0] & 0xff) == 0xa4)) {
                currentClient.write10(frame);
                if ((frame[0] & 0xff) == 0x50) scheduleInitialTimeout(currentLogin, currentClient);
            } else {
                currentClient.write16(frame);
                if (isFlowPacket(frame)) scheduleFlowRetry(currentLogin, currentClient);
            }
        }
    }
    private void scheduleInitialTimeout(final MiotMeshLogin expectedLogin, final Fe95MiotClient expectedClient) {
        final int expectedGen = generation;
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (destroyed || !backgroundRequested || generation != expectedGen
                        || login != expectedLogin || fe95 != expectedClient
                        || !expectedLogin.isWaitingForInitialResponse()) return;
                AwaySettings.log("[away-svc] state2 timeout -> FlowPacket");
                sendLoginRetries(expectedLogin, expectedClient, expectedLogin.onTimeout());
            }
        }, 300L);
    }
    private void scheduleFlowRetry(final MiotMeshLogin expectedLogin, final Fe95MiotClient expectedClient) {
        final int expectedGen = generation;
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (destroyed || !backgroundRequested || generation != expectedGen
                        || login != expectedLogin || fe95 != expectedClient
                        || !expectedLogin.isWaitingForFlowAck()) return;
                List<byte[]> retryFrames = expectedLogin.onTimeout();
                if (retryFrames.isEmpty()) {
                    failed("Mesh 登录握手超时");
                    return;
                }
                AwaySettings.log("[away-svc] state3 FlowPacket retry");
                sendLoginRetries(expectedLogin, expectedClient, retryFrames);
            }
        }, 900L);
    }
    private void sendLoginRetries(MiotMeshLogin expectedLogin, Fe95MiotClient expectedClient, List<byte[]> frames) {
        for (byte[] frame : frames) {
            expectedClient.write16(frame);
            if (isFlowPacket(frame)) scheduleFlowRetry(expectedLogin, expectedClient);
        }
    }
    private static boolean isFlowPacket(byte[] frame) {
        return frame != null && frame.length == 6 && frame[0] == 0 && frame[1] == 0
                && frame[2] == 0 && frame[3] == 3;
    }
    @Override public void onFe95Error(String message) { if (backgroundRequested) failed("BLE 写入失败：" + message); }
    @Override public void onFe95Log(String line) { }
    @Override public void onLoginComplete(byte[] sessionKey) {
        if (!backgroundRequested || sessionKey == null || sessionKey.length != 64) { failed("Mesh 登录失败"); return; }
        AwaySettings.log("[away-svc] login complete");
        ctl = new MiotMeshControl(sessionKey);
        if (fe95 == null || !fe95.hasMiotBle()) { failed("灯泡没有 mi.miot.ble 通道"); return; }
        fe95.subscribeMiotBle();
    }
    @Override public void onLoginFailed(String reason) { failed("Mesh 登录失败：" + reason); }
    @Override public void onMiotBleReady() {
        if (!backgroundRequested || ctl == null) return;
        AwaySettings.log("[away-svc] mi.miot.ble ready");
        connecting = false;
        ready = true;
        main.removeCallbacks(connectTimeout);
        timer.configure(AwaySettings.enabled(this), AwaySettings.cancelling(this), AwaySettings.minutes(this));
        timer.connected(true);
        if (pendingWidgetPower >= 0 && AwaySettings.enabled(this) && !AwaySettings.cancelling(this)) {
            boolean turnOn = (pendingWidgetPower == 1);
            pendingWidgetPower = -1;
            timer.requestPower(turnOn, SystemClock.elapsedRealtime());
            update(turnOn ? "已连接；正在开灯并续期倒计时" : "已连接；正在关灯并取消倒计时");
        } else {
            pendingWidgetPower = -1;
            timer.tick(SystemClock.elapsedRealtime());
            update("已连接；正在读取真实状态");
        }
    }
    @Override public void onMiotBleNotify(byte[] data) {
        if (!ready || ctl == null || data == null) return;
        try {
            byte[] plain = ctl.decryptMiotFrame(data);
            if (plain == null) return;
            if (plain.length >= 3 && (plain[0] & 0xff) == 0x03) {
                long now = SystemClock.elapsedRealtime();
                MiotMeshControl.YglcState state = MiotMeshControl.parseYglcNotify(plain);
                if (state != null && state.siid == 2 && state.piid == 1) {
                    AwaySettings.log("[away-svc] rx power=" + state.value);
                    timer.power(state.value, now);
                } else if (state != null && state.siid == 3 && state.piid == 3) {
                    AwaySettings.log("[away-svc] rx delay=" + state.value);
                    timer.timer(state.value, now);
                }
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
