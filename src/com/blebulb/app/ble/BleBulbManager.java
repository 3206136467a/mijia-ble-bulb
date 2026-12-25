package com.blebulb.app.ble;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * BLE 灯泡连接、定向扫描与指令发送。
 *
 * 优化点：
 * - 支持按单个目标 MAC 进行低延迟定向扫描（刷新系统地址类型缓存并确认灯泡在线广播）
 * - 支持直接用扫描到的 BluetoothDevice 建连，以及恢复阶段 best-effort GATT cache refresh
 * - 严格检查 onConnectionStateChange status != GATT_SUCCESS，避免对异常 GATT 调用 discoverServices
 * - 在 MeshBridge 中直接透传拷贝后的 notify payload 与断开 status，消除 API 33+ setValue 竞争
 */
public class BleBulbManager {

    public interface Listener {
        void onScanState(boolean scanning);
        void onDeviceFound(DeviceInfo info);
        void onConnected(String name, String address, String svc, String tx, String rx);
        void onDisconnected();
        void onError(String message);
        void onLog(String line);
    }

    public interface TargetedScanCallback {
        void onFound(BluetoothDevice device, int rssi);
        void onFallback(String reason);
    }

    public static final class DeviceInfo {
        public final String name;
        public final String address;
        public final int rssi;

        public DeviceInfo(String name, String address, int rssi) {
            this.name = name;
            this.address = address;
            this.rssi = rssi;
        }
    }

    // 常见透传服务的 UUID（按优先级）
    private static final UUID[] SERVICE_PRIORITY = {
            uuid("0000ffe0-0000-1000-8000-00805f9b34fb"),
            uuid("0000ffe5-0000-1000-8000-00805f9b34fb"),
            uuid("0000fff0-0000-1000-8000-00805f9b34fb"),
            uuid("0000fff5-0000-1000-8000-00805f9b34fb"),
    };

    private static UUID uuid(String s) {
        return UUID.fromString(s);
    }

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private ScanCallback scanCallback;

    private ScanCallback targetedScanCallback;
    private TargetedScanCallback targetedListener;
    private String targetedMac = "";
    private final Runnable targetedScanTimeout = new Runnable() {
        @Override
        public void run() {
            TargetedScanCallback cb = targetedListener;
            stopTargetedScan();
            if (cb != null) cb.onFallback("scan_timeout");
        }
    };

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic txChar;
    private BluetoothGattCharacteristic rxChar;
    private boolean writeCharProp = false;

    private boolean scanning = false;
    private ConnectedInfo connected = null;
    private final Map<String, DeviceInfo> found = new HashMap<>();

    public static final class ConnectedInfo {
        public final String name;
        public final String address;
        public final String service;
        public final String tx;
        public final String rx;

        ConnectedInfo(String name, String address, String service, String tx, String rx) {
            this.name = name;
            this.address = address;
            this.service = service;
            this.tx = tx;
            this.rx = rx;
        }
    }

    public BleBulbManager(Context ctx, Listener listener) {
        this.appContext = ctx.getApplicationContext();
        this.listener = listener;
        BluetoothManager bm = (BluetoothManager) appContext.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null) {
            this.adapter = bm.getAdapter();
        }
    }

    public boolean isSupported() {
        return adapter != null;
    }

    public boolean isEnabled() {
        return adapter != null && adapter.isEnabled();
    }

    public boolean isScanning() {
        return scanning;
    }

    public boolean isConnected() {
        return gatt != null && connected != null;
    }

    public ConnectedInfo connectedInfo() {
        return connected;
    }

    public List<DeviceInfo> foundDevices() {
        return new ArrayList<>(found.values());
    }

    private void log(String s) {
        if (listener != null) listener.onLog(s);
    }

    private static final long SCAN_TIMEOUT_MS = 12000;
    private final Runnable scanTimeout = new Runnable() {
        @Override
        public void run() {
            if (scanning) {
                log("扫描超时，自动停止");
                stopScan();
            }
        }
    };

    // ------------------------------------------------------------------
    // 常规扫描（设置页设备列表）
    // ------------------------------------------------------------------

    public void startScan() {
        if (adapter == null) {
            listener.onError("此设备不支持蓝牙");
            return;
        }
        if (!adapter.isEnabled()) {
            listener.onError("蓝牙未开启");
            return;
        }
        if (scanning) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            scanner = adapter.getBluetoothLeScanner();
        }
        if (scanner == null) {
            listener.onError("无法获取 BLE 扫描器");
            return;
        }

        found.clear();
        scanning = true;
        listener.onScanState(true);
        main.removeCallbacks(scanTimeout);
        main.postDelayed(scanTimeout, SCAN_TIMEOUT_MS);

        List<ScanFilter> filters = new ArrayList<>();
        ScanSettings.Builder sb = new ScanSettings.Builder();
        sb.setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            sb.setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE);
            sb.setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT);
        }

        scanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                if (result == null || result.getDevice() == null) return;
                BluetoothDevice d = result.getDevice();
                String addr = d.getAddress();
                String name = null;
                try {
                    if (result.getScanRecord() != null) {
                        name = result.getScanRecord().getDeviceName();
                    }
                } catch (Exception ignore) {
                }
                if (name == null || name.isEmpty()) {
                    try {
                        name = d.getName();
                    } catch (SecurityException ignore) {
                    }
                }
                if (name == null) name = "";
                int rssi = result.getRssi();
                DeviceInfo old = found.get(addr);
                DeviceInfo info = new DeviceInfo(name.isEmpty() ? "(未命名设备)" : name, addr, rssi);
                found.put(addr, info);
                if (old == null || !old.name.equals(info.name)) {
                    listener.onDeviceFound(info);
                }
            }

            @Override
            public void onScanFailed(int errorCode) {
                log("扫描失败 errorCode=" + errorCode);
                stopScan();
                listener.onError("扫描失败 errorCode=" + errorCode);
            }
        };

        try {
            scanner.startScan(filters, sb.build(), scanCallback);
            log("开始扫描 BLE 设备...");
        } catch (SecurityException se) {
            scanning = false;
            listener.onScanState(false);
            listener.onError("缺少蓝牙扫描权限");
        }
    }

    public void stopScan() {
        main.removeCallbacks(scanTimeout);
        if (!scanning) return;
        scanning = false;
        try {
            if (scanner != null && scanCallback != null) {
                scanner.stopScan(scanCallback);
            }
        } catch (Exception ignore) {
        }
        scanCallback = null;
        listener.onScanState(false);
        log("扫描停止，共发现 " + found.size() + " 个设备");
    }

    // ------------------------------------------------------------------
    // 定向单 MAC 快速扫描（用于建连失败后的恢复，刷新系统 BLE 缓存）
    // ------------------------------------------------------------------

    public void startTargetedScan(String mac, long timeoutMs, final TargetedScanCallback cb) {
        stopTargetedScan();
        if (cb == null) return;
        if (adapter == null || !adapter.isEnabled()) {
            cb.onFallback("ble_off");
            return;
        }
        if (mac == null) {
            cb.onFallback("bad_mac");
            return;
        }
        final String upper = mac.trim().toUpperCase(Locale.US);
        if (!upper.matches("[0-9A-F]{2}(:[0-9A-F]{2}){5}")) {
            cb.onFallback("bad_mac");
            return;
        }
        BluetoothLeScanner leScanner = Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
                ? adapter.getBluetoothLeScanner() : null;
        if (leScanner == null) {
            cb.onFallback("scan_error");
            return;
        }
        scanner = leScanner;
        targetedMac = upper;
        targetedListener = cb;

        List<ScanFilter> filters = new ArrayList<>();
        try {
            filters.add(new ScanFilter.Builder().setDeviceAddress(upper).build());
        } catch (IllegalArgumentException e) {
            stopTargetedScan();
            cb.onFallback("bad_mac");
            return;
        }
        ScanSettings.Builder sb = new ScanSettings.Builder();
        sb.setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            sb.setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE);
            sb.setNumOfMatches(ScanSettings.MATCH_NUM_ONE_ADVERTISEMENT);
        }

        final ScanCallback[] selfRef = new ScanCallback[1];
        final ScanCallback callback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, final ScanResult result) {
                if (result == null || result.getDevice() == null) return;
                final BluetoothDevice dev = result.getDevice();
                final int rssi = result.getRssi();
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (targetedScanCallback != selfRef[0]) return;
                        String addr = dev.getAddress();
                        if (addr != null && upper.equalsIgnoreCase(addr)) {
                            TargetedScanCallback targetCb = targetedListener;
                            stopTargetedScan();
                            log("定向扫描命中 " + upper + " rssi=" + rssi);
                            if (targetCb != null) targetCb.onFound(dev, rssi);
                        }
                    }
                });
            }

            @Override
            public void onScanFailed(final int errorCode) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (targetedScanCallback != selfRef[0]) return;
                        TargetedScanCallback targetCb = targetedListener;
                        stopTargetedScan();
                        log("定向扫描失败 errorCode=" + errorCode);
                        if (targetCb != null) targetCb.onFallback("scan_error");
                    }
                });
            }
        };
        selfRef[0] = callback;
        targetedScanCallback = callback;

        try {
            leScanner.startScan(filters, sb.build(), callback);
            log("定向扫描 " + upper + " (" + timeoutMs + "ms)...");
            main.removeCallbacks(targetedScanTimeout);
            main.postDelayed(targetedScanTimeout, Math.max(500L, timeoutMs));
        } catch (SecurityException se) {
            stopTargetedScan();
            log("无蓝牙扫描权限，回退直连");
            cb.onFallback("no_scan_perm");
        } catch (RuntimeException e) {
            stopTargetedScan();
            log("定向扫描异常: " + e.getClass().getSimpleName());
            cb.onFallback("scan_error");
        }
    }

    public void stopTargetedScan() {
        main.removeCallbacks(targetedScanTimeout);
        ScanCallback cb = targetedScanCallback;
        targetedScanCallback = null;
        targetedListener = null;
        targetedMac = "";
        if (cb != null && scanner != null) {
            try {
                scanner.stopScan(cb);
            } catch (Exception ignore) {
            }
        }
    }

    // ------------------------------------------------------------------
    // 连接
    // ------------------------------------------------------------------

    public void connect(String address) {
        connect(address, false);
    }

    public void connect(String address, boolean refreshCache) {
        if (adapter == null) return;
        if (!adapter.isEnabled()) {
            listener.onError("蓝牙未开启");
            return;
        }
        if (address == null) {
            listener.onError("无效地址");
            return;
        }
        String upper = address.trim().toUpperCase(Locale.US);
        BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(upper);
        } catch (Exception e) {
            listener.onError("无效地址: " + address);
            return;
        }
        connectDevice(dev, refreshCache);
    }

    public void connectDevice(BluetoothDevice dev, boolean refreshCache) {
        if (adapter == null || dev == null) return;
        if (!adapter.isEnabled()) {
            listener.onError("蓝牙未开启");
            return;
        }
        stopScan();
        stopTargetedScan();
        disconnect();

        log("连接 " + dev.getAddress() + (refreshCache ? " (refresh)" : "") + " ...");
        BluetoothGatt created;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                created = dev.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            } else {
                created = dev.connectGatt(appContext, false, gattCallback);
            }
        } catch (SecurityException se) {
            listener.onError("缺少蓝牙连接权限");
            return;
        }
        gatt = created;
        if (gatt == null) {
            listener.onError("connectGatt 返回 null");
            return;
        }
        if (refreshCache) {
            refreshGattCache(gatt);
        }
    }

    /** Best-effort 清理 Android GATT 服务缓存（仅在恢复重试阶段调用）。 */
    public boolean refreshGattCache(BluetoothGatt g) {
        if (g == null) return false;
        try {
            Method m = g.getClass().getMethod("refresh");
            Object r = m.invoke(g);
            boolean ok = r instanceof Boolean && ((Boolean) r).booleanValue();
            log("gatt.refresh() ok=" + ok);
            return ok;
        } catch (Throwable ignore) {
            return false;
        }
    }

    public void disconnect() {
        stopTargetedScan();
        BluetoothGatt old = gatt;
        // Invalidate first: late callbacks must not clear a newer login/session.
        gatt = null;
        if (old != null) {
            try {
                old.disconnect();
            } catch (Exception ignore) {
            }
            try {
                old.close();
            } catch (Exception ignore) {
            }
        }
        txChar = null;
        rxChar = null;
        synchronized (this) {
            writeQueue.clear();
            writeNames.clear();
            writing = false;
        }
        if (connected != null) {
            connected = null;
            listener.onDisconnected();
        }
    }

    /** Mesh 桥：BleBulbManager 把 GATT 生命周期与收发转发给上层协议引擎。 */
    public interface MeshBridge {
        void onMeshGattConnected(BluetoothGatt g);
        void onMeshServicesDiscovered(BluetoothGatt g, int status);
        void onMeshCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c);
        void onMeshDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status);
        void onMeshCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status);
        void onMeshMtuChanged(BluetoothGatt g, int mtu, int status);
        void onMeshDisconnected();

        /** 兼容旧实现的带 status 版本：默认转调无参版本。 */
        default void onMeshDisconnected(int status) { onMeshDisconnected(); }

        /** 带已拷贝 payload 的版本：默认回落到特征自带的 value。 */
        default void onMeshCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            onMeshCharacteristicChanged(g, c);
        }
    }

    private MeshBridge meshBridge;

    public void setMeshBridge(MeshBridge bridge) {
        this.meshBridge = bridge;
    }

    private void dispatchGatt(final BluetoothGatt source, final Runnable event) {
        main.post(new Runnable() {
            @Override public void run() {
                if (source != gatt) return;
                event.run();
            }
        });
    }

    // All owners, crypto counters and FE95 operation queues run on the main looper.
    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(final BluetoothGatt g, final int status, final int state) {
            dispatchGatt(g, new Runnable() { @Override public void run() { gattEvents.onConnectionStateChange(g, status, state); } });
        }
        @Override public void onServicesDiscovered(final BluetoothGatt g, final int status) {
            dispatchGatt(g, new Runnable() { @Override public void run() { gattEvents.onServicesDiscovered(g, status); } });
        }
        @Override public void onCharacteristicWrite(final BluetoothGatt g, final BluetoothGattCharacteristic c, final int status) {
            dispatchGatt(g, new Runnable() { @Override public void run() { gattEvents.onCharacteristicWrite(g, c, status); } });
        }
        @Override public void onCharacteristicChanged(final BluetoothGatt g, final BluetoothGattCharacteristic c) {
            final byte[] value = c.getValue() == null ? null : c.getValue().clone();
            dispatchGatt(g, new Runnable() { @Override public void run() { gattEvents.onCharacteristicChanged(g, c, value); } });
        }
        @Override public void onCharacteristicChanged(final BluetoothGatt g, final BluetoothGattCharacteristic c, byte[] value) {
            final byte[] copy = value == null ? null : value.clone();
            dispatchGatt(g, new Runnable() { @Override public void run() { gattEvents.onCharacteristicChanged(g, c, copy); } });
        }
        @Override public void onDescriptorWrite(final BluetoothGatt g, final BluetoothGattDescriptor d, final int status) {
            dispatchGatt(g, new Runnable() { @Override public void run() { gattEvents.onDescriptorWrite(g, d, status); } });
        }
        @Override public void onMtuChanged(final BluetoothGatt g, final int mtu, final int status) {
            dispatchGatt(g, new Runnable() { @Override public void run() { gattEvents.onMtuChanged(g, mtu, status); } });
        }
    };

    private final BluetoothGattCallback gattEvents = new BluetoothGattCallback() {

        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            log("连接状态变化 status=" + status + " newState=" + newState);
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                if (meshBridge != null) {
                    meshBridge.onMeshGattConnected(g);
                    try {
                        boolean ok = g.discoverServices();
                        if (!ok) {
                            log("discoverServices 返回 false");
                            closeBrokenGatt(g, -1);
                        }
                    } catch (SecurityException e) {
                        listener.onError("缺少蓝牙连接权限");
                        closeBrokenGatt(g, -1);
                    }
                    return;
                }
                try {
                    g.discoverServices();
                    log("已连接，正在发现服务...");
                } catch (SecurityException e) {
                    listener.onError("缺少蓝牙连接权限");
                }
            } else {
                // Both STATE_DISCONNECTED and abnormal status != GATT_SUCCESS terminate this attempt cleanly.
                closeBrokenGatt(g, status);
            }
        }

        private void closeBrokenGatt(BluetoothGatt g, int status) {
            boolean wasConnected = connected != null;
            connected = null;
            txChar = null;
            rxChar = null;
            try {
                g.disconnect();
            } catch (Exception ignore) {
            }
            try {
                g.close();
            } catch (Exception ignore) {
            }
            if (gatt == g) gatt = null;
            if (meshBridge != null) meshBridge.onMeshDisconnected(status);
            if (wasConnected) listener.onDisconnected();
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (meshBridge != null) {
                meshBridge.onMeshServicesDiscovered(g, status);
                return;
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("服务发现失败 status=" + status);
                listener.onError("服务发现失败 status=" + status);
                return;
            }
            try {
                pickCharacteristics(g);
            } catch (SecurityException e) {
                listener.onError("缺少蓝牙连接权限");
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (meshBridge != null) {
                meshBridge.onMeshCharacteristicWrite(g, c, status);
                return;
            }
            log("写入 " + BulbProtocol.hex(c.getValue()) + " status=" + status);
            writing = false;
            pumpWrite();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] val = c == null ? null : c.getValue();
            if (meshBridge != null) {
                meshBridge.onMeshCharacteristicChanged(g, c, val);
                return;
            }
            log("通知 " + BulbProtocol.hex(val));
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            if (meshBridge != null) {
                meshBridge.onMeshCharacteristicChanged(g, c, value);
                return;
            }
            log("通知 " + BulbProtocol.hex(value));
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (meshBridge != null) {
                meshBridge.onMeshDescriptorWrite(g, d, status);
                return;
            }
            log("描述符写入 status=" + status);
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            if (meshBridge != null) {
                meshBridge.onMeshMtuChanged(g, mtu, status);
                return;
            }
            log("MTU 变化 mtu=" + mtu + " status=" + status);
        }
    };

    /**
     * 从已发现的服务中挑选控制通道：优先透传服务，其次任意含可写特征的 FFE0/FFF0。
     */
    private void pickCharacteristics(BluetoothGatt g) throws SecurityException {
        BluetoothGattService bestSvc = null;
        BluetoothGattCharacteristic bestWrite = null;

        List<BluetoothGattService> svcs = g.getServices();
        if (svcs == null) svcs = new ArrayList<>();

        for (UUID wanted : SERVICE_PRIORITY) {
            for (BluetoothGattService s : svcs) {
                if (s == null || !wanted.equals(s.getUuid())) continue;
                BluetoothGattCharacteristic w = findWritable(s);
                if (w != null && bestWrite == null) {
                    bestSvc = s;
                    bestWrite = w;
                }
            }
            if (bestWrite != null) break;
        }

        if (bestWrite == null) {
            for (BluetoothGattService s : svcs) {
                if (s == null) continue;
                BluetoothGattCharacteristic w = findWritable(s);
                if (w != null) {
                    bestSvc = s;
                    bestWrite = w;
                    break;
                }
            }
        }

        if (bestWrite == null || bestSvc == null) {
            log("未找到可写控制特征");
            listener.onError("protocol");
            try {
                g.disconnect();
            } catch (Exception ignore) {
            }
            return;
        }

        txChar = bestWrite;
        rxChar = findNotify(bestSvc, txChar);
        writeCharProp = false;

        try {
            g.setCharacteristicNotification(rxChar != null ? rxChar : txChar, true);
        } catch (Exception ignore) {
        }

        BluetoothGattCharacteristic notif = rxChar != null ? rxChar : txChar;
        BluetoothGattDescriptor cccd = notif.getDescriptor(uuid("00002902-0000-1000-8000-00805f9b34fb"));
        if (cccd != null) {
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                } else {
                    cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    g.writeDescriptor(cccd);
                }
            } catch (Exception ignore) {
            }
        }

        connected = new ConnectedInfo(
                safeName(g),
                safeAddr(g),
                shortUuid(bestSvc.getUuid()),
                shortUuid(txChar.getUuid()),
                rxChar != null ? shortUuid(rxChar.getUuid()) : shortUuid(txChar.getUuid()));

        log("控制通道 " + connected.service + " tx=" + connected.tx + " rx=" + connected.rx);
        listener.onConnected(connected.name, connected.address, connected.service, connected.tx, connected.rx);
    }

    private static String safeName(BluetoothGatt g) {
        try {
            String n = g.getDevice().getName();
            return (n == null || n.isEmpty()) ? "灯泡" : n;
        } catch (Exception e) {
            return "灯泡";
        }
    }

    private static String safeAddr(BluetoothGatt g) {
        try {
            return g.getDevice().getAddress();
        } catch (Exception e) {
            return "";
        }
    }

    private static BluetoothGattCharacteristic findWritable(BluetoothGattService s) {
        if (s.getCharacteristics() == null) return null;
        BluetoothGattCharacteristic fallback = null;
        for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
            if (c == null) continue;
            int p = c.getProperties();
            boolean noResp = (p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
            boolean write = (p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0;
            if (!noResp && !write) continue;
            String u = shortUuid(c.getUuid());
            if (u.endsWith("ffe1") || u.endsWith("fff1") || u.endsWith("fff2") || u.endsWith("fff3")
                    || u.endsWith("fff4") || u.endsWith("ffe2")) {
                return c;
            }
            if (fallback == null) fallback = c;
        }
        return fallback;
    }

    private static BluetoothGattCharacteristic findNotify(BluetoothGattService s, BluetoothGattCharacteristic tx) {
        if (s.getCharacteristics() == null) return null;
        for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
            if (c == null || c == tx) continue;
            int p = c.getProperties();
            if ((p & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                    || (p & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                return c;
            }
        }
        return null;
    }

    public static String shortUuid(UUID u) {
        String s = u.toString().toUpperCase(Locale.US);
        if (s.startsWith("0000") && s.endsWith("-0000-1000-8000-00805F9B34FB")) {
            return "0x" + s.substring(4, 8);
        }
        return s;
    }

    // ------------------------------------------------------------------
    // 发送指令（串行队列：BLE 同一时刻只能有一个未完成写操作）
    // ------------------------------------------------------------------

    private final java.util.ArrayDeque<byte[]> writeQueue = new java.util.ArrayDeque<>();
    private final java.util.ArrayDeque<String> writeNames = new java.util.ArrayDeque<>();
    private boolean writing = false;

    public boolean send(byte[] payload, String what) {
        if (gatt == null || txChar == null) {
            listener.onError("not_connected");
            return false;
        }
        synchronized (this) {
            if (writeQueue.size() >= 8) {
                writeQueue.clear();
                writeNames.clear();
            }
            writeQueue.addLast(payload);
            writeNames.addLast(what == null ? "" : what);
        }
        pumpWrite();
        return true;
    }

    private void pumpWrite() {
        if (writing) return;
        byte[] payload;
        String what;
        synchronized (this) {
            if (writeQueue.isEmpty()) return;
            payload = writeQueue.removeFirst();
            what = writeNames.isEmpty() ? "" : writeNames.removeFirst();
        }
        if (gatt == null || txChar == null) {
            listener.onError("not_connected");
            return;
        }
        writing = true;
        try {
            boolean ok;
            if (Build.VERSION.SDK_INT >= 33) {
                int wt = pickWriteType();
                ok = gatt.writeCharacteristic(txChar, payload, wt) == BluetoothGatt.GATT_SUCCESS;
            } else {
                txChar.setWriteType(pickWriteType());
                txChar.setValue(payload);
                ok = gatt.writeCharacteristic(txChar);
            }
            log("发送 " + what + " -> " + BulbProtocol.hex(payload) + (ok ? "" : " (失败)"));
            if (!ok) {
                writing = false;
                listener.onError("write_failed");
            }
        } catch (SecurityException e) {
            writing = false;
            listener.onError("缺少蓝牙权限");
        } catch (Exception e) {
            writing = false;
            log("发送异常: " + e);
        }
    }

    private int pickWriteType() {
        int p = txChar == null ? 0 : txChar.getProperties();
        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            return BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        }
        return BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
    }
}
