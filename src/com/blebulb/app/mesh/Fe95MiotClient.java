package com.blebulb.app.mesh;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.os.Build;

import java.util.ArrayDeque;
import java.util.UUID;

/**
 * 小米 MiOT BLE Mesh（mbulb3）的 FE95 直连通道。
 *
 * 服务 0xFE95，特征：
 *   0x0010  prepare 通道（写 + notify）
 *   0x0016  main 通道（写 + notify）
 *
 * 所有 GATT 操作严格串行（Android BLE 同一时刻只允许一个未完成操作）：
 *   1) 依次写 0010 / 0016 的 CCCD 开启通知
 *   2) 全部完成后才回调 onFe95Ready()
 *   3) write10/write16 进入队列，onCharacteristicWrite 回调后再发下一帧
 */
public class Fe95MiotClient {

    public interface Callback {
        void onFe95Ready();
        void onFe95Notify(byte[] data, boolean from0010);
        void onFe95Error(String msg);
        void onFe95Log(String line);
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
    private static String hex(byte[] b) { if (b == null) return "null"; StringBuilder sb = new StringBuilder(); for (byte x : b) sb.append(String.format("%02x", x & 0xFF)); return sb.toString(); }

    private final Callback cb;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic c10, c16, c1a, c1b;
    /** mi.miot.ble 服务（128-bit UUID 6d692e6d696f742e626c65...）的写/通知特征 */
    private BluetoothGattCharacteristic cMiotWrite, cMiotNotify;
    private boolean miotBleFound = false;
    private boolean miotSubscribed = false;
    private boolean activeIsMiot = false;

    public BluetoothGattCharacteristic getMiotBleWrite() { return cMiotWrite; }
    public BluetoothGattCharacteristic getMiot1a() { return c1a; }
    public BluetoothGattCharacteristic get0016() { return c16; }
    public boolean hasMiotBle() { return miotBleFound; }

    /** 在 g 上找 mi.miot.ble 服务（UUID 字符串 00000100-0065-6c62-2e74-6f696d2e696d） */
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
        // 兜底：若某固件使用非 0101/0102 UUID，再按属性匹配且不覆盖精确匹配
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
        if (cMiotNotify == null || gatt == null) return;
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
        if (cMiotWrite == null || data == null || gatt == null) { cb.onFe95Error("无 miot-ble 写特征"); return false; }
        enqueue(new Op(cMiotWrite, data, null, "miotble"));
        return true;
    }

    public boolean writeMiotBle(byte[] data, String tag) {
        if (cMiotWrite == null || data == null || gatt == null) { cb.onFe95Error("无 miot-ble 写特征"); return false; }
        enqueue(new Op(cMiotWrite, data, null, tag == null ? "miotble" : tag));
        return true;
    }

    public void cancelPendingMiotBle(String tag) {
        if (tag == null) return;
        java.util.Iterator<Op> it = queue.iterator();
        while (it.hasNext()) {
            Op op = it.next();
            if (op.chr == cMiotWrite && tag.equals(op.what)) it.remove();
        }
    }

    // 串行队列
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

    public Fe95MiotClient(Callback cb) {
        this.cb = cb;
    }

    public BluetoothGattCharacteristic getChar10() {
        return c10;
    }

    public BluetoothGattCharacteristic getChar16() {
        return c16;
    }

    public boolean onServicesDiscovered(BluetoothGatt g) {
        this.gatt = g;
        requestHighConnectionPriority();
        BluetoothGattService svc = g.getService(SVC_FE95);
        if (svc == null) return false;
        for (BluetoothGattService s : g.getServices()) {
            cb.onFe95Log("svc " + s.getUuid().toString());
        }
        findMiotBle(g);
        for (BluetoothGattCharacteristic ch : svc.getCharacteristics()) {
            cb.onFe95Log("FE95 chr " + ch.getUuid().toString().substring(0, 8)
                    + " props=0x" + Integer.toHexString(ch.getProperties()));
        }
        c10 = svc.getCharacteristic(CHR_0010);
        c16 = svc.getCharacteristic(CHR_0016);
        c1a = svc.getCharacteristic(CHR_001A);
        c1b = svc.getCharacteristic(CHR_001B);
        cb.onFe95Log("spec v2 c1a=" + (c1a != null) + " c1b=" + (c1b != null));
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
        // 依次开启各特征 CCCD 通知（严格串行）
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
        queue.addLast(op);
        pump();
    }

    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean scheduled = false;

    /** 发送队首操作（每帧间隔 40ms，给设备处理时间） */
    private void pump() {
        if (busy || scheduled) return;
        if (queue.isEmpty()) return;
        scheduled = true;
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                scheduled = false;
                doPump();
            }
        }, 40);
    }

    private void doPump() {
        if (busy) return;
        Op op = queue.pollFirst();
        if (op == null) return;
        if (gatt == null) {
            cb.onFe95Error("GATT 已断开");
            return;
        }
        busy = true;
        try {
            if (op.data == null) {
                // 写 CCCD
                if (op.desc == null) {
                    cb.onFe95Log(op.what + " 无 CCCD 描述符，跳过");
                    busy = false;
                    pump();
                    return;
                }
                op.desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                activeIsMiot = (op.chr == cMiotNotify);
                boolean ok;
                if (Build.VERSION.SDK_INT >= 33) {
                    ok = gatt.writeDescriptor(op.desc);
                } else {
                    ok = gatt.writeDescriptor(op.desc);
                }
                cb.onFe95Log(op.what + " writeDescriptor ok=" + ok);
                if (!ok) {
                    busy = false;
                    cb.onFe95Error(op.what + " writeDescriptor 失败");
                }
            } else {
                activeIsMiot = (op.chr == cMiotWrite);
                boolean ok;
                int props = op.chr.getProperties();
                int wt;
                if (op.chr == cMiotWrite && (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                    // 官方插件对 0101 固定使用 writeWithoutResponse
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
                    busy = false;
                    cb.onFe95Error("FE95 写失败 " + op.what);
                } else if (op.chr == cMiotWrite) {
                    cb.onMiotBleWriteDispatched(op.what);
                }
            }
        } catch (Exception e) {
            busy = false;
            cb.onFe95Error("FE95 写异常 " + op.what + ": " + e);
        }
    }

    /** 在外部 onDescriptorWrite 回调里调用 */
    public void onDescriptorWrite(int status) {
        cb.onFe95Log("descriptorWrite status=" + status);
        busy = false;
        if (activeIsMiot) {
            activeIsMiot = false;
            miotSubscribed = true;
            cb.onFe95Log("miot-ble subscribed status=" + status);
            cb.onMiotBleReady();
            pump();
            return;
        }
        if (queue.isEmpty()) {
            if (!mtuRequested) {
                // 全部 CCCD 写完 -> 请求 MTU 247（后面需要 242 字节回显）
                mtuRequested = true;
                if (gatt != null) {
                    boolean ok = gatt.requestMtu(247);
                    cb.onFe95Log("requestMtu(247) ok=" + ok);
                }
            } else {
                cb.onFe95Log("全部 CCCD 写入完成，FE95 就绪");
                cb.onFe95Ready();
            }
        } else {
            pump();
        }
    }

    private boolean mtuRequested = false;

    /** 在外部 onMtuChanged 回调里调用 */
    public void onMtuChanged(int mtu, int status) {
        cb.onFe95Log("MTU 协商完成 mtu=" + mtu + " status=" + status);
        cb.onFe95Log("全部 CCCD 写入完成，FE95 就绪");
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

    /** 在外部 onCharacteristicWrite 回调里调用 */
    public void onCharacteristicWrite(int status) {
        cb.onFe95Log("characteristicWrite status=" + status);
        busy = false;
        activeIsMiot = false;
        pump();
    }

    public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
        if (value == null) value = c.getValue();
        String shortUuid = c.getUuid().toString().substring(4, 8);
        if (c.getUuid().equals(CHR_0010) || c.getUuid().equals(CHR_0016)) {
            cb.onFe95Log("notify " + (c.getUuid().equals(CHR_0010) ? "0010 " : "0016 ")
                    + (value == null ? "null" : toHex(value)));
            cb.onFe95Notify(value, c.getUuid().equals(CHR_0010));
        } else if (c1a != null && c.getUuid().equals(c1a.getUuid())) {
            cb.onFe95Log("notify 001a " + (value == null ? "null" : toHex(value)));
            cb.onMiotBleNotify(value == null ? new byte[0] : value);
        } else if (c1b != null && c.getUuid().equals(c1b.getUuid())) {
            cb.onFe95Log("notify 001b " + (value == null ? "null" : toHex(value)));
            cb.onMiotSpecNotify(value == null ? new byte[0] : value);
        } else if (cMiotNotify != null && c.getUuid().equals(cMiotNotify.getUuid())) {
            cb.onFe95Log("notify miotble " + (value == null ? "null" : toHex(value)));
            cb.onMiotBleNotify(value == null ? new byte[0] : value);
        } else {
            cb.onFe95Log("notify " + shortUuid + " " + (value == null ? "null" : toHex(value)));
        }
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    public void write10(byte[] data) {
        enqueue(new Op(c10, data, null, "0010"));
    }

    public void write16(byte[] data) {
        enqueue(new Op(c16, data, null, "0016"));
    }

    /** 登录后的 MIoT 加密数据帧写到 001a */
    public void write1a(byte[] data) {
        if (c1a == null) {
            cb.onFe95Error("无 001a 特征");
            return;
        }
        enqueue(new Op(c1a, data, null, "001a"));
    }

    public void onDisconnected() {
        busy = false;
        queue.clear();
        miotSubscribed = false;
        activeIsMiot = false;
        mtuRequested = false;
    }
}
