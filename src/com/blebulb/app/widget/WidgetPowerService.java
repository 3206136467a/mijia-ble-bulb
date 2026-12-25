package com.blebulb.app.widget;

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

import com.blebulb.app.R;
import com.blebulb.app.automation.AwayMonitorService;
import com.blebulb.app.automation.AwaySettings;
import com.blebulb.app.ble.BleBulbManager;
import com.blebulb.app.mesh.Fe95MiotClient;
import com.blebulb.app.mesh.MiotMeshControl;
import com.blebulb.app.mesh.MiotMeshLogin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/** Handles an explicit home-widget power tap without launching an Activity. */
public final class WidgetPowerService extends Service implements BleBulbManager.Listener,
        BleBulbManager.MeshBridge, Fe95MiotClient.Callback, MiotMeshLogin.Listener {

    public static final String ACTION_POWER_ON = "com.blebulb.app.widget.POWER_ON";
    public static final String ACTION_POWER_OFF = "com.blebulb.app.widget.POWER_OFF";
    public static final String EXTRA_POWER = "widget_power";
    private static final String PREF = "blebulb_session";
    private static final String CHANNEL_ID = "widget_ble_control";
    private static final int NOTIFICATION_ID = 4107;
    private static final long CONNECT_TIMEOUT_MS = 18000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private BleBulbManager ble;
    private Fe95MiotClient fe95;
    private MiotMeshLogin login;
    private MiotMeshControl ctl;
    private String mac = "";
    private String ltmk = "";
    private int requestedPower = -1;
    private int activePower = -1;
    private int queuedPower = -1;
    private int commandGeneration;
    private boolean loginStarted;
    private boolean miotReady;
    private boolean commandSent;
    private boolean finished;
    private boolean foregroundStarted;

    private final Runnable connectTimeout = new Runnable() {
        @Override public void run() {
            if (!finished && !commandSent) finishWith("连接超时，请打开 App 检查蓝牙和设备");
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !intent.hasExtra(EXTRA_POWER)) {
            finishBeforeForeground(startId, "没有收到开关命令");
            return START_NOT_STICKY;
        }
        int power = intent.getIntExtra(EXTRA_POWER, -1);
        if (power != 0 && power != 1) {
            finishBeforeForeground(startId, "开关命令无效");
            return START_NOT_STICKY;
        }
        if (ble != null) {
            if (commandSent) {
                queuedPower = power;
            } else {
                requestedPower = power;
                if (miotReady) sendPower();
            }
            return START_NOT_STICKY;
        }
        requestedPower = power;
        if (!loadTarget()) {
            finishBeforeForeground(startId, "尚未配置灯泡，请先打开 App 登录并选择设备");
            return START_NOT_STICKY;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            finishBeforeForeground(startId, "缺少蓝牙连接权限，请打开 App 授权后重试");
            return START_NOT_STICKY;
        }
        BluetoothManager manager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            finishBeforeForeground(startId, "蓝牙未开启，请打开蓝牙后重试");
            return START_NOT_STICKY;
        }
        try {
            startForegroundNotice("正在连接灯泡…", ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } catch (RuntimeException e) {
            finishBeforeForeground(startId, "无法启动蓝牙前台服务，请重试");
            return START_NOT_STICKY;
        }
        if (AwayMonitorService.isRunning()
                && AwaySettings.enabled(this)
                && !AwaySettings.cancelling(this)
                && AwaySettings.OWNER_SERVICE.equals(AwaySettings.owner(this))
                && AwaySettings.matches(this, mac)) {
            Intent fwd = new Intent(this, AwayMonitorService.class)
                    .setAction(AwayMonitorService.ACTION_WIDGET_POWER)
                    .putExtra(EXTRA_POWER, power);
            try {
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(fwd);
                else startService(fwd);
                finishWith(power == 1 ? "已交给离家服务执行开灯" : "已交给离家服务执行关灯");
                return START_NOT_STICKY;
            } catch (RuntimeException ignore) {
                // Fallback to direct BLE connection below.
            }
        }
        ble = new BleBulbManager(this, this);
        ble.setMeshBridge(this);
        main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS);
        updateNotification("正在连接灯泡…", false);
        try {
            ble.connect(mac);
        } catch (RuntimeException e) {
            finishWith("无法连接灯泡，请检查蓝牙权限和设备");
        }
        return START_NOT_STICKY;
    }

    private boolean loadTarget() {
        android.content.SharedPreferences p = getSharedPreferences(PREF, MODE_PRIVATE);
        boolean local = p.getBoolean("localKeyMode", false);
        int selected = Math.max(0, p.getInt("selectedIndex", 0));
        try {
            if (local) {
                mac = p.getString("directBleMac", "");
                ltmk = p.getString("localLtmk", "");
            } else {
                JSONArray details = new JSONArray(p.getString("detailsJson", "[]"));
                JSONArray keys = new JSONArray(p.getString("ltmksJson", "[]"));
                if (selected >= details.length() || selected >= keys.length()) return false;
                JSONObject detail = new JSONObject(details.optString(selected, "{}"));
                JSONObject device = detail.optJSONObject("device");
                if (device == null) device = detail;
                mac = device.optString("mac", "");
                ltmk = keys.optString(selected, "");
            }
        } catch (Exception e) {
            return false;
        }
        return mac != null && mac.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")
                && ltmk != null && ltmk.matches("(?i)[0-9a-f]{64}");
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "桌面灯泡控制",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("显示桌面组件开关灯的连接与执行状态");
        manager.createNotificationChannel(channel);
    }

    private void updateNotification(String message, boolean done) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(done ? "灯泡" : "桌面灯泡控制")
                .setContentText(message)
                .setOnlyAlertOnce(true)
                .setOngoing(!done)
                .setCategory(Notification.CATEGORY_SERVICE);
        Notification notification = builder.build();
        if (!foregroundStarted) {
            startForegroundNotice(message, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) manager.notify(NOTIFICATION_ID, notification);
        }
    }

    private void startForegroundNotice(String message, int type) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("桌面灯泡控制")
                .setContentText(message)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE);
        Notification notification = builder.build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, type);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        foregroundStarted = true;
    }

    private void finishBeforeForeground(int startId, String message) {
        if (finished) return;
        finished = true;
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("灯泡")
                .setContentText(message)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_STATUS);
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTIFICATION_ID, builder.build());
        if (foregroundStarted) stopForeground(false);
        stopSelf(startId);
    }

    private void finishWith(String message) {
        if (finished) return;
        finished = true;
        main.removeCallbacks(connectTimeout);
        updateNotification(message, true);
        if (ble != null) ble.disconnect();
        if (foregroundStarted) stopForeground(false);
        stopSelf();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        finished = true;
        main.removeCallbacksAndMessages(null);
        if (ble != null) ble.disconnect();
        super.onDestroy();
    }

    @Override public void onScanState(boolean scanning) { }
    @Override public void onDeviceFound(BleBulbManager.DeviceInfo info) { }
    @Override public void onConnected(String name, String address, String svc, String tx, String rx) { }
    @Override public void onDisconnected() {
        if (!finished) finishWith(commandSent ? "状态确认前连接已断开" : "灯泡连接已断开");
    }
    @Override public void onError(String message) {
        if (!finished) finishWith("控灯失败：" + message);
    }
    @Override public void onLog(String line) { }

    @Override public void onMeshGattConnected(android.bluetooth.BluetoothGatt gatt) { }

    @Override
    public void onMeshServicesDiscovered(android.bluetooth.BluetoothGatt gatt, int status) {
        if (status != android.bluetooth.BluetoothGatt.GATT_SUCCESS) {
            finishWith("发现灯泡服务失败");
            return;
        }
        if (gatt.getService(Fe95MiotClient.SVC_FE95) == null) {
            finishWith("设备不支持 FE95 Mesh 控制");
            return;
        }
        if (fe95 == null) {
            fe95 = new Fe95MiotClient(this);
            fe95.onServicesDiscovered(gatt);
        }
    }

    @Override
    public void onMeshCharacteristicChanged(android.bluetooth.BluetoothGatt gatt,
            android.bluetooth.BluetoothGattCharacteristic characteristic) {
        if (fe95 != null) fe95.onCharacteristicChanged(gatt, characteristic, null);
    }

    @Override public void onMeshDescriptorWrite(android.bluetooth.BluetoothGatt gatt,
            android.bluetooth.BluetoothGattDescriptor descriptor, int status) {
        if (status != android.bluetooth.BluetoothGatt.GATT_SUCCESS) {
            finishWith("灯泡通知订阅失败");
        } else if (fe95 != null) {
            fe95.onDescriptorWrite(status);
        }
    }

    @Override public void onMeshCharacteristicWrite(android.bluetooth.BluetoothGatt gatt,
            android.bluetooth.BluetoothGattCharacteristic characteristic, int status) {
        if (status != android.bluetooth.BluetoothGatt.GATT_SUCCESS) {
            finishWith("灯泡数据写入失败");
        } else if (fe95 != null) {
            fe95.onCharacteristicWrite(status);
        }
    }

    @Override public void onMeshMtuChanged(android.bluetooth.BluetoothGatt gatt, int mtu, int status) {
        if (fe95 != null) fe95.onMtuChanged(mtu, status);
    }

    @Override public void onMeshDisconnected() {
        if (!finished) finishWith(commandSent ? "状态确认前连接已断开" : "灯泡连接已断开");
    }

    @Override public void onFe95Ready() {
        if (loginStarted || finished) return;
        loginStarted = true;
        login = new MiotMeshLogin(this);
        try {
            login.setLtmk(MiotMeshLogin.hexBytes(ltmk));
            fe95.write10(login.start());
        } catch (Exception e) {
            finishWith("Mesh 登录启动失败");
        }
    }

    @Override
    public void onFe95Notify(byte[] data, boolean from0010) {
        if (login == null || fe95 == null || finished || data == null) return;
        List<byte[]> writes;
        try {
            writes = login.notify(from0010, data);
        } catch (RuntimeException e) {
            finishWith("Mesh 登录响应无效，请重试");
            return;
        }
        for (byte[] frame : writes) {
            if (frame.length == 4 && (frame[0] == 0x50 || (frame[0] & 0xff) == 0xa4)) {
                fe95.write10(frame);
                if (frame[0] == 0x50) scheduleInitialTimeout(login, fe95);
            } else {
                fe95.write16(frame);
                if (isFlowPacket(frame)) scheduleFlowRetry(login, fe95);
            }
        }
    }

    private void scheduleInitialTimeout(final MiotMeshLogin expectedLogin, final Fe95MiotClient expectedClient) {
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (finished || login != expectedLogin || fe95 != expectedClient
                        || !expectedLogin.isWaitingForInitialResponse()) return;
                sendLoginRetries(expectedLogin, expectedClient, expectedLogin.onTimeout());
            }
        }, 300L);
    }

    private void scheduleFlowRetry(final MiotMeshLogin expectedLogin, final Fe95MiotClient expectedClient) {
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (finished || login != expectedLogin || fe95 != expectedClient
                        || !expectedLogin.isWaitingForFlowAck()) return;
                List<byte[]> retry = expectedLogin.onTimeout();
                if (retry.isEmpty()) {
                    finishWith("Mesh 登录超时，请重试");
                    return;
                }
                sendLoginRetries(expectedLogin, expectedClient, retry);
            }
        }, 900L);
    }

    private void sendLoginRetries(MiotMeshLogin expectedLogin, Fe95MiotClient expectedClient,
            List<byte[]> frames) {
        for (byte[] frame : frames) {
            expectedClient.write16(frame);
            if (isFlowPacket(frame)) scheduleFlowRetry(expectedLogin, expectedClient);
        }
    }

    private boolean isFlowPacket(byte[] frame) {
        return frame.length == 6 && frame[0] == 0 && frame[1] == 0
                && frame[2] == 0 && frame[3] == 3;
    }

    @Override public void onFe95Error(String message) {
        if (!finished) finishWith("BLE 写入失败：" + message);
    }
    @Override public void onFe95Log(String line) { }

    @Override public void onLoginComplete(byte[] sessionKey) {
        if (finished || sessionKey == null || sessionKey.length != 64) {
            finishWith("Mesh 登录失败");
            return;
        }
        ctl = new MiotMeshControl(sessionKey);
        if (fe95 == null || !fe95.hasMiotBle()) {
            finishWith("设备没有 mi.miot.ble 控制通道");
            return;
        }
        fe95.subscribeMiotBle();
    }

    @Override public void onLoginFailed(String reason) {
        if (!finished) finishWith("Mesh 登录失败：" + reason);
    }

    @Override public void onMiotBleReady() {
        if (finished || ctl == null) return;
        miotReady = true;
        sendPower();
    }

    private void sendPower() {
        if (finished || commandSent || !miotReady || ctl == null || fe95 == null) return;
        final int sentPower = requestedPower;
        final int generation = ++commandGeneration;
        activePower = sentPower;
        commandSent = true;
        boolean on = sentPower == 1;
        updateNotification(on ? "正在开灯…" : "正在关灯…", false);
        fe95.writeMiotBle(ctl.buildEncryptedFrame(ctl.buildYglcSetOn(on)));
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (finished || !commandSent || commandGeneration != generation || ctl == null || fe95 == null) return;
                fe95.writeMiotBle(ctl.buildEncryptedFrame(ctl.buildYglcGetOn()));
            }
        }, 450L);
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (!finished && commandSent && commandGeneration == generation) {
                    completePower(sentPower, on ? "开灯指令已发送" : "关灯指令已发送");
                }
            }
        }, 2200L);
    }

    private void completePower(int power, String message) {
        if (queuedPower >= 0 && queuedPower != power) {
            requestedPower = queuedPower;
            queuedPower = -1;
            commandSent = false;
            sendPower();
            return;
        }
        queuedPower = -1;
        finishWith(message);
    }

    @Override public void onMiotBleNotify(byte[] data) {
        if (!commandSent || ctl == null || data == null) return;
        try {
            byte[] plain = ctl.decryptMiotFrame(data);
            MiotMeshControl.YglcState state = MiotMeshControl.parseYglcNotify(plain);
            if (state != null && "on".equals(state.name) && state.value == activePower) {
                completePower(activePower, activePower == 1 ? "灯泡已开启" : "灯泡已关闭");
            }
        } catch (RuntimeException e) {
            finishWith("状态回读失败，请检查灯泡连接");
        }
    }

    @Override public void onMiotBleWriteDispatched(String tag) { }

    @Override public void onMiotSpecNotify(byte[] data) { }
}
