package com.blebulb.app.mesh;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.UUID;

/**
 * BLE Mesh GATT Proxy 客户端（Mesh Proxy Service 0x1828）。
 *
 * 服务：00001828-0000-1000-8000-00805f9b34fb
 *   - 2ADD（Mesh Proxy Data In）：写入 Proxy PDU
 *   - 2ADE（Mesh Proxy Data Out）：通知收到的 Proxy PDU
 */
public class GattProxyClient {

    public interface Callback {
        void onProxyConnected();
        void onProxyDisconnected();
        void onProxyData(byte[] proxyPdu);
        void onProxyError(String msg);
        void onProxyLog(String msg);
    }

    public static final UUID SVC_PROXY = UUID.fromString("00001828-0000-1000-8000-00805f9b34fb");
    public static final UUID CHR_DATA_IN = UUID.fromString("00002add-0000-1000-8000-00805f9b34fb");
    public static final UUID CHR_DATA_OUT = UUID.fromString("00002ade-0000-1000-8000-00805f9b34fb");
    public static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Context appContext;
    private final Callback callback;
    private final Handler main = new Handler(Looper.getMainLooper());

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic dataIn;
    private BluetoothGattCharacteristic dataOut;
    private volatile boolean connected;
    private volatile boolean ready;

    public GattProxyClient(Context ctx, Callback cb) {
        this.appContext = ctx.getApplicationContext();
        this.callback = cb;
    }

    public boolean isReady() {
        return ready;
    }

    public void connect(BluetoothGatt g) {
        this.gatt = g;
    }

    /** 发现 Proxy 服务并订阅通知；由外部 GATT 回调在连接后调用 */
    public void discover() {
        if (gatt == null) return;
        try {
            gatt.discoverServices();
        } catch (Exception e) {
            callback.onProxyError("discoverServices: " + e);
        }
    }

    /** 在 GATT onServicesDiscovered 回调里调用 */
    public void onServicesDiscovered(BluetoothGatt g) {
        BluetoothGattService svc = g.getService(SVC_PROXY);
        if (svc == null) {
            callback.onProxyError("device has no Mesh Proxy service 0x1828");
            return;
        }
        dataIn = svc.getCharacteristic(CHR_DATA_IN);
        dataOut = svc.getCharacteristic(CHR_DATA_OUT);
        if (dataIn == null || dataOut == null) {
            callback.onProxyError("proxy characteristics missing");
            return;
        }
        try {
            g.setCharacteristicNotification(dataOut, true);
            BluetoothGattDescriptor d = dataOut.getDescriptor(CCCD);
            if (d != null) {
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                g.writeDescriptor(d);
            }
            ready = true;
            connected = true;
            callback.onProxyConnected();
        } catch (Exception e) {
            callback.onProxyError("subscribe: " + e);
        }
    }

    public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
        callback.onProxyLog("descriptor write status=" + status);
    }

    public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
        if (CHR_DATA_OUT.equals(c.getUuid())) {
            byte[] v = c.getValue();
            if (v != null) callback.onProxyData(v);
        }
    }

    public void onDisconnected() {
        connected = false;
        ready = false;
        callback.onProxyDisconnected();
    }

    /**
     * 发送 Proxy PDU。
     * Proxy PDU 格式：SAR(2bit) | Type(6bit) + payload
     *   Type=0x00 Network（整包 Complete），后面跟完整 Network PDU
     */
    public boolean sendNetworkPdu(byte[] networkPdu) {
        if (!ready || gatt == null || dataIn == null) return false;
        byte[] pdu = new byte[1 + networkPdu.length];
        pdu[0] = 0x00; // SAR=00 Complete, Type=0x00 Network
        System.arraycopy(networkPdu, 0, pdu, 1, networkPdu.length);
        return writeChunk(pdu, 0, pdu.length);
    }

    /** Mesh Proxy PDU 单包最大 20 字节（MTU 23 - 3）；超过需 SAR 分片 */
    public boolean sendNetworkPduSegmented(byte[] networkPdu) {
        if (!ready || gatt == null || dataIn == null) return false;
        byte[] pdu = new byte[1 + networkPdu.length];
        pdu[0] = 0x00;
        System.arraycopy(networkPdu, 0, pdu, 1, networkPdu.length);
        int max = 20;
        if (pdu.length <= max) return writeChunk(pdu, 0, pdu.length);
        // SAR: 01 start, 10 continue, 11 end? 规范 0=Complete,1=Start,2=Continuation,3=End
        int off = 0;
        boolean first = true;
        while (off < pdu.length) {
            int n = Math.min(max - 1, pdu.length - off);
            boolean last = off + n >= pdu.length;
            int sar;
            if (first && last) sar = 0;
            else if (first) sar = 1;
            else if (last) sar = 3;
            else sar = 2;
            byte[] chunk = new byte[1 + n];
            chunk[0] = (byte) ((sar << 6) | 0x00);
            System.arraycopy(pdu, off, chunk, 1, n);
            if (!writeChunk(chunk, 0, chunk.length)) return false;
            off += n;
            first = false;
        }
        return true;
    }

    private boolean writeChunk(byte[] data, int off, int len) {
        try {
            byte[] payload = new byte[len];
            System.arraycopy(data, off, payload, 0, len);
            if (Build.VERSION.SDK_INT >= 33) {
                return gatt.writeCharacteristic(dataIn, payload, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                        == BluetoothGatt.GATT_SUCCESS;
            } else {
                dataIn.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                dataIn.setValue(payload);
                return gatt.writeCharacteristic(dataIn);
            }
        } catch (Exception e) {
            callback.onProxyError("write: " + e);
            return false;
        }
    }

    public void close() {
        connected = false;
        ready = false;
        if (gatt != null) {
            try {
                gatt.disconnect();
                gatt.close();
            } catch (Exception ignore) {
            }
            gatt = null;
        }
    }
}
