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
import android.os.ParcelUuid;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * BLE 灯泡连接与指令发送。
 *
 * 自动识别常见透传服务/特征：
 *   服务优先顺序：0000ffe0-... , 0000ffe5-... , 0000fff0-... , 00001800/1801 保留
 *   写入特征：优先可写(WRITE_NO_RESPONSE/WRITE)的 ffe1 / fff2 / fff1 / fff3
 *   通知特征：0000ffe1 / 0000fff1 / 0000ffe2（连接后开启 notify）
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
    // 扫描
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
                // 名称变化或首次出现才上报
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
    // 连接
    // ------------------------------------------------------------------

    public void connect(String address) {
        if (adapter == null) return;
        if (!adapter.isEnabled()) {
            listener.onError("蓝牙未开启");
            return;
        }
        stopScan();
        disconnect();

        BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(address);
        } catch (Exception e) {
            listener.onError("无效地址: " + address);
            return;
        }

        log("连接 " + address + " ...");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            gatt = dev.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } else {
            gatt = dev.connectGatt(appContext, false, gattCallback);
        }
        if (gatt == null) {
            listener.onError("connectGatt 返回 null");
        }
    }

    public void disconnect() {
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

    /** Mesh 桥：BleBulbManager 把 GATT 生命周期与收发转发给 MeshNode。 */
    public interface MeshBridge {
        void onMeshGattConnected(android.bluetooth.BluetoothGatt g);
        void onMeshServicesDiscovered(android.bluetooth.BluetoothGatt g, int status);
        void onMeshCharacteristicChanged(android.bluetooth.BluetoothGatt g, android.bluetooth.BluetoothGattCharacteristic c);
        void onMeshDescriptorWrite(android.bluetooth.BluetoothGatt g, android.bluetooth.BluetoothGattDescriptor d, int status);
        void onMeshCharacteristicWrite(android.bluetooth.BluetoothGatt g, android.bluetooth.BluetoothGattCharacteristic c, int status);
        void onMeshMtuChanged(android.bluetooth.BluetoothGatt g, int mtu, int status);
        void onMeshDisconnected();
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
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (meshBridge != null) {
                    meshBridge.onMeshGattConnected(g);
                    try {
                        g.discoverServices();
                    } catch (SecurityException e) {
                        listener.onError("缺少蓝牙连接权限");
                    }
                    return;
                }
                try {
                    g.discoverServices();
                    log("已连接，正在发现服务...");
                } catch (SecurityException e) {
                    listener.onError("缺少蓝牙连接权限");
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                boolean wasConnected = connected != null;
                connected = null;
                txChar = null;
                rxChar = null;
                try {
                    g.close();
                } catch (Exception ignore) {
                }
                if (gatt == g) gatt = null;
                if (meshBridge != null) meshBridge.onMeshDisconnected();
                if (wasConnected) listener.onDisconnected();
            }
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
            if (meshBridge != null) {
                meshBridge.onMeshCharacteristicChanged(g, c);
                return;
            }
            log("通知 " + BulbProtocol.hex(c.getValue()));
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            // API 33+ 的新回调
            if (meshBridge != null) {
                if (c != null && value != null) c.setValue(value);
                meshBridge.onMeshCharacteristicChanged(g, c);
                return;
            }
            if (c != null && value != null) c.setValue(value);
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

        // 1) 按优先级匹配服务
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

        // 2) 兜底：任意服务中找可写特征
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
            listener.onError("protocol"); // 特殊标记：无控制通道
            try {
                g.disconnect();
            } catch (Exception ignore) {
            }
            return;
        }

        txChar = bestWrite;
        // 找通知特征（与写特征同服务优先）
        rxChar = findNotify(bestSvc, txChar);
        writeCharProp = false;

        try {
            g.setCharacteristicNotification(rxChar != null ? rxChar : txChar, true);
        } catch (Exception ignore) {
        }

        // 写 notify 的 CCCD
        BluetoothGattCharacteristic notif = rxChar != null ? rxChar : txChar;
        BluetoothGattDescriptor cccd = notif.getDescriptor(uuid("00002902-0000-1000-8000-00805f9b34fb"));
        if (cccd != null) {
            try {
                cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                g.writeDescriptor(cccd);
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
            // 优先 ffe1 / fff2 / fff1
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
        // 没有其他特征则用 tx 自身（部分模块安全起见）
        return null;
    }

    public static String shortUuid(UUID u) {
        String s = u.toString().toUpperCase();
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

    /**
     * 发送原始帧。返回 false 表示当前无法发送（未连接/无通道）。
     */
    public boolean send(byte[] payload, String what) {
        if (gatt == null || txChar == null) {
            listener.onError("not_connected");
            return false;
        }
        synchronized (this) {
            // 队列里只保留最新的同类指令，避免滑条拖动堆积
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

    /** 按特征实际支持的属性选择写类型：有带响应写优先，其次无响应写。 */
    private int pickWriteType() {
        int p = txChar == null ? 0 : txChar.getProperties();
        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            return BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        }
        return BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
    }
}
