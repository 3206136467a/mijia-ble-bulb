package com.blebulb.app.mesh;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.UUID;

/**
 * 小米 MiOT BLE Mesh（mbulb3）的 FE95 直连通道。
 *
 * 服务 0xFE95，特征：
 *   0x0010  prepare 通道（写 + notify）
 *   0x0016  main 通道（写 + notify）
 *
 * 架构优化：
 * - 修复 Android 13+/14+ writeDescriptor 新 API 路径与 requestMtu(247) 无回调挂死（增加 1.2s MTU 看门狗）
 * - 缩短帧间硬等待（空闲时 0ms 立即发出，连续帧 12ms 间隔），显著缩短握手与读取耗时
 * - 增加单次 GATT 写操作 3.5s 看门狗，防止底层回调丢失导致队列永久卡死
 * - onDisconnected 彻底清理本实例挂起的定时回调，避免旧实例污染新连接
 * - 增加 onFe95WriteComplete(tag, status) 回调，精准触发 state==2 FlowPacket 计时
 */
public class Fe95MiotClient {

    public interface Callback {
        void onFe95Ready();
        void onFe95Notify(byte[] data, boolean from0010);
        void onFe95Error(String msg);
        void onFe95Log(String line);
        /** 可选：某帧写入完成（默认空实现，旧调用方无需改动）。 */
        default void onFe95WriteComplete(String tag, int status) { }
        /** mi.miot.ble 0102 通知订阅完成后回调 */
        void onMiotBleReady();
        void onMiotBleNotify(byte[] data);
        void onMiotBleWriteDispatched(String tag);
        /** FE95 001b 通知：MIoT Spec v2 数据通道（sessionKey AES-CCM 加密） */
        void onMiotSpecNotify(byte[] data);
    }

    public static final UUID SVC_FE95 = UUID.fromString("0000fe95-0000-1000-8000-00805f9b34fb");
    public static final UUID CHR_0010 = UUID.fromString("00000010-0000-1000-8000-00805f9b34fb");
    public static final UUID CHR_0016 = UUID.fromString("00000016-0000-1000-8000-00805f9b34fb");
    public static final UUID CHR_001A = UUID.fromString("0000001a-0000-1000-8000-00805f9b34fb");
    public static final UUID CHR_001B = UUID.fromString("0000001b-0000-1000-8000-00805f9b34fb");
    public static final UUID SVC_MIOT_BLE = UUID.fromString("00000100-0065-6c62-2e74-6f696d2e696d");
    public static final UUID CHR_MIOT_WRITE = UUID.fromString("00000101-0065-6c62-2e74-6f696d2e696d");
    public static final UUID CHR_MIOT_NOTIFY = UUID.fromString("00000102-0065-6c62-2e74-6f696d2e696d");
    public static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final long MIN_OP_GAP_MS = com.blebulb.app.ble.ConnectionSpeedPolicy.OP_GAP_MS;
    private static final long OP_STALL_TIMEOUT_MS = 3500L;
    private static final long MTU_WATCHDOG_MS = com.blebulb.app.ble.ConnectionSpeedPolicy.MTU_WATCHDOG_MS;

    private final Callback cb;
    private final Handler main = new Handler(Looper.getMainLooper());
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic c10, c16, c1a, c1b;
    private BluetoothGattCharacteristic cMiotWrite, cMiotNotify;
    private boolean miotBleFound = false;
    private boolean miotSubscribed = false;
    private boolean activeIsMiot = false;
    private String activeWhat = "";
    private boolean mtuRequested = false;
    private boolean fe95ReadyDelivered = false;
    private boolean disconnected = false;
    private long lastOpCompletedAtMs = 0L;

    private static final class Op {
        final BluetoothGattCharacteristic chr;
        final byte[] data;      // null = 写 CCCD 开启通知
        final BluetoothGattDescriptor desc;
        final String what;

        Op(BluetoothGattCharacteristic chr, byte[] data, BluetoothGattDescriptor desc, String what) {
            this.chr = chr;
            this.data = data;
            this.desc = desc;
            this.what = what;
        }
    }

    private final ArrayDeque<Op> queue = new ArrayDeque<>();
    private boolean busy = false;
    private boolean scheduled = false;

    private final Runnable pumpTask = new Runnable() {
        @Override
        public void run() {
            scheduled = false;
            if (!disconnected) doPump();
        }
    };

    private final Runnable opWatchdogTask = new Runnable() {
        @Override
        public void run() {
            if (disconnected || !busy) return;
            String stuck = activeWhat;
            busy = false;
            activeIsMiot = false;
            activeWhat = "";
            cb.onFe95Error("GATT 写入超时 " + stuck);
        }
    };

    private final Runnable mtuWatchdogTask = new Runnable() {
        @Override
        public void run() {
            if (disconnected || fe95ReadyDelivered) return;
            cb.onFe95Log("MTU 协商超时，继续启动握手");
            deliverFe95Ready();
        }
    };

    public Fe95MiotClient(Callback cb) {
        this.cb = cb;
    }

    public BluetoothGattCharacteristic getMiotBleWrite() { return cMiotWrite; }
    public BluetoothGattCharacteristic getMiot1a() { return c1a; }
    public BluetoothGattCharacteristic get0016() { return c16; }
    public BluetoothGattCharacteristic getChar10() { return c10; }
    public BluetoothGattCharacteristic getChar16() { return c16; }
    public boolean hasMiotBle() { return miotBleFound; }

    private void findMiotBle(BluetoothGatt g) {
        BluetoothGattService s = g.getService(SVC_MIOT_BLE);
        if (s == null) return;
        cb.onFe95Log("miot-ble svc " + s.getUuid().toString().toLowerCase());
        for (BluetoothGattCharacteristic ch : s.getCharacteristics()) {
            int props = ch.getProperties();
            UUID cu = ch.getUuid();
            cb.onFe95Log("miot-ble chr " + cu.toString().toLowerCase()
                    + " props=0x" + Integer.toHexString(props));
            if (CHR_MIOT_WRITE.equals(cu)) {
                cMiotWrite = ch;
            } else if (CHR_MIOT_NOTIFY.equals(cu)) {
                cMiotNotify = ch;
            }
        }
        for (BluetoothGattCharacteristic ch : s.getCharacteristics()) {
            int props = ch.getProperties();
            boolean canWrite = (props & (BluetoothGattCharacteristic.PROPERTY_WRITE
                    | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0;
            boolean canNotify = (props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
            if (cMiotWrite == null && canWrite && ch != cMiotNotify) cMiotWrite = ch;
            if (cMiotNotify == null && canNotify) cMiotNotify = ch;
        }
        miotBleFound = (cMiotWrite != null && cMiotNotify != null);
    }

    public void subscribeMiotBle() {
        if (disconnected || cMiotNotify == null || gatt == null) {
            cb.onFe95Error("无法订阅 miot-ble 通知");
            return;
        }
        if (miotSubscribed) {
            cb.onMiotBleReady();
            return;
        }
        try { gatt.setCharacteristicNotification(cMiotNotify, true); } catch (Exception ignore) {}
        BluetoothGattDescriptor d = cMiotNotify.getDescriptor(CCCD);
        if (d != null) {
            enqueue(new Op(cMiotNotify, null, d, "cccdMiot"));
        } else {
            miotSubscribed = true;
            cb.onMiotBleReady();
        }
    }

    public void sendMiotBle(byte[] data) {
        if (cMiotWrite == null) { cb.onFe95Error("无 miot-ble 写特征"); return; }
        subscribeMiotBle();
        enqueue(new Op(cMiotWrite, data, null, "miotble"));
    }

    public boolean writeMiotBle(byte[] data) {
        return writeMiotBle(data, "miotble");
    }

    public boolean writeMiotBle(byte[] data, String tag) {
        if (disconnected || cMiotWrite == null || data == null || gatt == null) {
            cb.onFe95Error("无 miot-ble 写特征");
            return false;
        }
        enqueue(new Op(cMiotWrite, data, null, tag == null ? "miotble" : tag));
        return true;
    }

    public void cancelPendingMiotBle(String tag) {
        if (tag == null) return;
        Iterator<Op> it = queue.iterator();
        while (it.hasNext()) {
            Op op = it.next();
            if (op.chr == cMiotWrite && tag.equals(op.what)) it.remove();
        }
    }

    public boolean onServicesDiscovered(BluetoothGatt g) {
        this.gatt = g;
        this.disconnected = false;
        requestHighConnectionPriority();
        BluetoothGattService svc = g.getService(SVC_FE95);
        if (svc == null) return false;
        findMiotBle(g);
        c10 = svc.getCharacteristic(CHR_0010);
        c16 = svc.getCharacteristic(CHR_0016);
        c1a = svc.getCharacteristic(CHR_001A);
        c1b = svc.getCharacteristic(CHR_001B);
        cb.onFe95Log("FE95 miotBle=" + miotBleFound + " c1a=" + (c1a != null) + " c1b=" + (c1b != null));
        if (c10 == null || c16 == null) {
            cb.onFe95Error("FE95 缺少 0010/0016 特征");
            return false;
        }
        try {
            g.setCharacteristicNotification(c10, true);
            g.setCharacteristicNotification(c16, true);
            if (!miotBleFound && c1a != null) g.setCharacteristicNotification(c1a, true);
            if (!miotBleFound && c1b != null) g.setCharacteristicNotification(c1b, true);
        } catch (Exception e) {
            cb.onFe95Error("enableNotification: " + e);
            return false;
        }
        enqueue(new Op(c10, null, c10.getDescriptor(CCCD), "cccd10"));
        enqueue(new Op(c16, null, c16.getDescriptor(CCCD), "cccd16"));
        if (!miotBleFound && c1a != null) enqueue(new Op(c1a, null, c1a.getDescriptor(CCCD), "cccd1a"));
        if (!miotBleFound && c1b != null) enqueue(new Op(c1b, null, c1b.getDescriptor(CCCD), "cccd1b"));
        if (cMiotNotify != null) {
            try { g.setCharacteristicNotification(cMiotNotify, true); } catch (Exception ignore) {}
        }
        return true;
    }

    private void enqueue(Op op) {
        if (disconnected) return;
        queue.addLast(op);
        pump();
    }

    private void pump() {
        if (disconnected || busy || scheduled || queue.isEmpty()) return;
        long since = SystemClock.elapsedRealtime() - lastOpCompletedAtMs;
        long delay = (lastOpCompletedAtMs == 0L || since >= MIN_OP_GAP_MS) ? 0L : (MIN_OP_GAP_MS - since);
        scheduled = true;
        if (delay == 0L) {
            main.post(pumpTask);
        } else {
            main.postDelayed(pumpTask, delay);
        }
    }

    private void doPump() {
        if (disconnected || busy) return;
        Op op = queue.pollFirst();
        if (op == null) return;
        if (gatt == null) {
            cb.onFe95Error("GATT 已断开");
            return;
        }
        busy = true;
        activeWhat = op.what;
        main.removeCallbacks(opWatchdogTask);
        main.postDelayed(opWatchdogTask, OP_STALL_TIMEOUT_MS);
        try {
            if (op.data == null) {
                if (op.desc == null) {
                    cb.onFe95Log(op.what + " 无 CCCD 描述符，跳过");
                    main.removeCallbacks(opWatchdogTask);
                    busy = false;
                    activeWhat = "";
                    lastOpCompletedAtMs = SystemClock.elapsedRealtime();
                    if (op.chr == cMiotNotify) {
                        miotSubscribed = true;
                        cb.onMiotBleReady();
                    }
                    pump();
                    return;
                }
                activeIsMiot = (op.chr == cMiotNotify);
                boolean ok;
                if (Build.VERSION.SDK_INT >= 33) {
                    ok = gatt.writeDescriptor(op.desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                            == BluetoothGatt.GATT_SUCCESS;
                } else {
                    op.desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    ok = gatt.writeDescriptor(op.desc);
                }
                cb.onFe95Log(op.what + " writeDescriptor ok=" + ok);
                if (!ok) {
                    main.removeCallbacks(opWatchdogTask);
                    busy = false;
                    activeIsMiot = false;
                    activeWhat = "";
                    cb.onFe95Error(op.what + " writeDescriptor 失败");
                }
            } else {
                activeIsMiot = (op.chr == cMiotWrite);
                boolean ok;
                int props = op.chr.getProperties();
                int wt;
                if (op.chr == cMiotWrite && (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                    wt = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
                } else if ((props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
                    wt = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
                } else {
                    wt = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    ok = gatt.writeCharacteristic(op.chr, op.data, wt) == BluetoothGatt.GATT_SUCCESS;
                } else {
                    op.chr.setWriteType(wt);
                    op.chr.setValue(op.data);
                    ok = gatt.writeCharacteristic(op.chr);
                }
                cb.onFe95Log("write " + op.what + " wt=" + wt + " len=" + op.data.length + " ok=" + ok);
                if (!ok) {
                    main.removeCallbacks(opWatchdogTask);
                    busy = false;
                    activeIsMiot = false;
                    activeWhat = "";
                    cb.onFe95Error("FE95 写失败 " + op.what);
                } else if (op.chr == cMiotWrite) {
                    cb.onMiotBleWriteDispatched(op.what);
                }
            }
        } catch (Exception e) {
            main.removeCallbacks(opWatchdogTask);
            busy = false;
            activeIsMiot = false;
            activeWhat = "";
            cb.onFe95Error("FE95 写异常 " + op.what + ": " + e);
        }
    }

    public void onDescriptorWrite(int status) {
        if (disconnected) return;
        main.removeCallbacks(opWatchdogTask);
        cb.onFe95Log("descriptorWrite " + activeWhat + " status=" + status);
        boolean wasMiot = activeIsMiot;
        busy = false;
        activeIsMiot = false;
        activeWhat = "";
        lastOpCompletedAtMs = SystemClock.elapsedRealtime();

        if (status != BluetoothGatt.GATT_SUCCESS) {
            cb.onFe95Error("CCCD 写入失败 status=" + status);
            return;
        }
        if (wasMiot) {
            miotSubscribed = true;
            cb.onFe95Log("miot-ble subscribed");
            cb.onMiotBleReady();
            pump();
            return;
        }
        if (queue.isEmpty()) {
            if (!mtuRequested) {
                mtuRequested = true;
                boolean ok = false;
                if (gatt != null) {
                    try {
                        ok = gatt.requestMtu(247);
                    } catch (Exception e) {
                        cb.onFe95Log("requestMtu 异常: " + e.getClass().getSimpleName());
                    }
                }
                cb.onFe95Log("requestMtu(247) ok=" + ok);
                if (!ok) {
                    deliverFe95Ready();
                } else {
                    main.removeCallbacks(mtuWatchdogTask);
                    main.postDelayed(mtuWatchdogTask, MTU_WATCHDOG_MS);
                }
            } else {
                deliverFe95Ready();
            }
        } else {
            pump();
        }
    }

    public void onMtuChanged(int mtu, int status) {
        if (disconnected) return;
        main.removeCallbacks(mtuWatchdogTask);
        cb.onFe95Log("MTU 协商完成 mtu=" + mtu + " status=" + status);
        deliverFe95Ready();
    }

    private void deliverFe95Ready() {
        if (disconnected || fe95ReadyDelivered) return;
        fe95ReadyDelivered = true;
        cb.onFe95Log("FE95 通道就绪");
        cb.onFe95Ready();
    }

    public void requestHighConnectionPriority() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP || gatt == null) return;
        try {
            boolean ok = gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
            cb.onFe95Log("requestConnectionPriority(HIGH) ok=" + ok);
        } catch (Exception e) {
            cb.onFe95Log("requestConnectionPriority failed: " + e.getClass().getSimpleName());
        }
    }

    public void onCharacteristicWrite(int status) {
        if (disconnected) return;
        main.removeCallbacks(opWatchdogTask);
        String completedTag = activeWhat;
        cb.onFe95Log("characteristicWrite " + completedTag + " status=" + status);
        busy = false;
        activeIsMiot = false;
        activeWhat = "";
        lastOpCompletedAtMs = SystemClock.elapsedRealtime();
        cb.onFe95WriteComplete(completedTag, status);
        if (status != BluetoothGatt.GATT_SUCCESS) {
            cb.onFe95Error("特征写入失败 " + completedTag + " status=" + status);
            return;
        }
        pump();
    }

    public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
        if (disconnected || c == null) return;
        if (value == null) value = c.getValue();
        UUID cu = c.getUuid();
        if (cu.equals(CHR_0010) || cu.equals(CHR_0016)) {
            cb.onFe95Log("notify " + (cu.equals(CHR_0010) ? "0010 " : "0016 ")
                    + (value == null ? "null" : toHex(value)));
            cb.onFe95Notify(value, cu.equals(CHR_0010));
        } else if (c1a != null && cu.equals(c1a.getUuid())) {
            cb.onFe95Log("notify 001a " + (value == null ? "null" : toHex(value)));
            cb.onMiotBleNotify(value == null ? new byte[0] : value);
        } else if (c1b != null && cu.equals(c1b.getUuid())) {
            cb.onFe95Log("notify 001b " + (value == null ? "null" : toHex(value)));
            cb.onMiotSpecNotify(value == null ? new byte[0] : value);
        } else if (cMiotNotify != null && cu.equals(cMiotNotify.getUuid())) {
            cb.onFe95Log("notify miotble " + (value == null ? "null" : toHex(value)));
            cb.onMiotBleNotify(value == null ? new byte[0] : value);
        } else {
            String shortUuid = cu.toString().substring(4, 8);
            cb.onFe95Log("notify " + shortUuid + " " + (value == null ? "null" : toHex(value)));
        }
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    public void write10(byte[] data) {
        write10(data, "0010");
    }

    public void write10(byte[] data, String tag) {
        enqueue(new Op(c10, data, null, tag == null ? "0010" : tag));
    }

    public void write16(byte[] data) {
        write16(data, "0016");
    }

    public void write16(byte[] data, String tag) {
        enqueue(new Op(c16, data, null, tag == null ? "0016" : tag));
    }

    public void write1a(byte[] data) {
        if (c1a == null) {
            cb.onFe95Error("无 001a 特征");
            return;
        }
        enqueue(new Op(c1a, data, null, "001a"));
    }

    public void onDisconnected() {
        disconnected = true;
        main.removeCallbacks(pumpTask);
        main.removeCallbacks(opWatchdogTask);
        main.removeCallbacks(mtuWatchdogTask);
        busy = false;
        scheduled = false;
        queue.clear();
        miotSubscribed = false;
        activeIsMiot = false;
        activeWhat = "";
        mtuRequested = false;
        fe95ReadyDelivered = false;
        gatt = null;
    }
}
