package com.blebulb.app.mesh;

import android.bluetooth.BluetoothGatt;

import java.util.UUID;

/**
 * Mesh 节点：持有 NetKey/AppKey/IV Index，驱动 GattProxyClient 收发，
 * 组装/解析 Access 消息。
 */
public class MeshNode {

    public interface Listener {
        void onNodeState(String state, String detail);
        void onNodeLog(String line);
        void onIncoming(MeshStack.IncomingMessage msg);
    }

    public static final UUID SVC_PROXY = GattProxyClient.SVC_PROXY;

    private final Listener listener;

    private byte[] netKey;
    private byte[] appKey;
    private byte[] netEncKey;
    private byte[] netPrivKey;
    private int nid;
    private int ivIndex;
    private int seq = 1;
    private int unicast = 0x7FFF; // 手机节点源地址（高位以避开网关 0x0001）
    private int tid = 1;

    private GattProxyClient proxy;
    private boolean proxyReady = false;

    public MeshNode(Listener listener) {
        this.listener = listener;
    }

    public void setKeys(byte[] netKey, byte[] appKey, int ivIndex) {
        this.netKey = netKey;
        this.appKey = appKey;
        this.ivIndex = ivIndex;
        byte[][] k2 = MeshCrypto.k2(netKey, new byte[]{0x00});
        this.nid = k2[0][0] & 0xFF;
        this.netEncKey = k2[1];
        this.netPrivKey = k2[2];
    }

    public void setUnicastAddress(int addr) {
        this.unicast = addr & 0xFFFF;
    }

    public int getUnicast() {
        return unicast;
    }

    public int getNid() {
        return nid;
    }

    public int getIvIndex() {
        return ivIndex;
    }

    /** 绑定一个已连接的 GATT 实例 */
    public void bindGatt(BluetoothGatt gatt, android.content.Context ctx) {
        this.proxy = new GattProxyClient(ctx, new GattProxyClient.Callback() {
            @Override
            public void onProxyConnected() {
                proxyReady = true;
                listener.onNodeState("proxy_connected", "GATT Proxy 已就绪");
            }

            @Override
            public void onProxyDisconnected() {
                proxyReady = false;
                listener.onNodeState("proxy_disconnected", "GATT 断开");
            }

            @Override
            public void onProxyData(byte[] proxyPdu) {
                handleProxyPdu(proxyPdu);
            }

            @Override
            public void onProxyError(String msg) {
                listener.onNodeState("error", msg);
            }

            @Override
            public void onProxyLog(String msg) {
                listener.onNodeLog(msg);
            }
        });
        this.proxy.connect(gatt);
    }

    /** 在外部 GATT 回调 onServicesDiscovered 时调用 */
    public void onServicesDiscovered(BluetoothGatt g) {
        if (proxy != null) proxy.onServicesDiscovered(g);
    }

    public void onCharacteristicChanged(BluetoothGatt g, android.bluetooth.BluetoothGattCharacteristic c) {
        if (proxy != null) proxy.onCharacteristicChanged(g, c);
    }

    public void onDescriptorWrite(BluetoothGatt g, android.bluetooth.BluetoothGattDescriptor d, int status) {
        if (proxy != null) proxy.onDescriptorWrite(g, d, status);
    }

    public void onDisconnected() {
        if (proxy != null) proxy.onDisconnected();
    }

    public boolean isReady() {
        return proxyReady && netEncKey != null && appKey != null;
    }

    // ------------------------------------------------------------------
    // 接收 Proxy PDU
    // ------------------------------------------------------------------

    private void handleProxyPdu(byte[] pdu) {
        if (pdu == null || pdu.length < 1) return;
        int sar = (pdu[0] >> 6) & 3;
        int type = pdu[0] & 0x3F;
        if (type != 0x00) {
            listener.onNodeLog("proxy type 0x" + Integer.toHexString(type) + " ignored");
            return;
        }
        if (sar != 0) {
            // 完整消息在单个 Proxy PDU 内（绝大多数设备如此）；分段消息暂忽略
            listener.onNodeLog("proxy sar=" + sar + " ignored len=" + pdu.length);
            return;
        }
        byte[] netPdu = new byte[pdu.length - 1];
        System.arraycopy(pdu, 1, netPdu, 0, netPdu.length);
        MeshCrypto.DecryptedNetworkPdu net = MeshCrypto.decryptNetworkPdu(nid, netEncKey, netPrivKey, ivIndex, netPdu);
        if (net == null) {
            listener.onNodeLog("network decrypt failed len=" + netPdu.length);
            return;
        }
        MeshStack.IncomingMessage msg = MeshStack.handleIncoming(appKey, net);
        if (msg != null) {
            listener.onIncoming(msg);
        }
    }

    // ------------------------------------------------------------------
    // 发送
    // ------------------------------------------------------------------

    private byte[] buildNetwork(int dst, int ttl, byte[] accessPayload) {
        int s = nextSeq();
        return MeshStack.buildNetworkPdu(netEncKey, netPrivKey, nid, ivIndex, unicast, dst, ttl, s, appKey, accessPayload);
    }

    private int nextSeq() {
        int s = seq;
        seq = (seq + 1) & 0xFFFFFF;
        if (seq == 0) seq = 1;
        return s;
    }

    public boolean sendAccess(int dst, int ttl, int opcode, byte[] params) {
        if (!isReady()) {
            listener.onNodeState("not_ready", "Mesh 未就绪");
            return false;
        }
        byte[] access = MeshStack.accessPayload(opcode, params);
        byte[] netPdu = buildNetwork(dst, ttl, access);
        boolean ok = proxy.sendNetworkPduSegmented(netPdu);
        listener.onNodeLog("send op=0x" + Integer.toHexString(opcode) + " dst=0x" + Integer.toHexString(dst)
                + " len=" + netPdu.length + (ok ? "" : " FAILED"));
        return ok;
    }

    public int nextTid() {
        tid = (tid + 1) & 0xFF;
        if (tid == 0) tid = 1;
        return tid;
    }

    public boolean sendOnOff(int dst, boolean on) {
        return sendAccess(dst, 5, MeshStack.OP_ONOFF_SET, MeshStack.onOffParams(on, nextTid()));
    }

    public boolean sendLightness(int dst, int lightness) {
        return sendAccess(dst, 5, MeshStack.OP_LIGHT_LIGHTNESS_SET, MeshStack.lightnessParams(lightness, nextTid()));
    }

    public boolean sendCtl(int dst, int lightness, int temperature, int deltaUv) {
        return sendAccess(dst, 5, MeshStack.OP_LIGHT_CTL_SET, MeshStack.ctlParams(lightness, temperature, deltaUv, nextTid()));
    }

    public boolean sendHsl(int dst, int lightness, int hue, int saturation) {
        return sendAccess(dst, 5, MeshStack.OP_LIGHT_HSL_SET, MeshStack.hslParams(lightness, hue, saturation, nextTid()));
    }

    public void close() {
        if (proxy != null) proxy.close();
        proxyReady = false;
    }
}
