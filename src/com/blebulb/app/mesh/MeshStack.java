package com.blebulb.app.mesh;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * BLE Mesh 1.0 的 Upper Transport / Access 层：把一条 Access 消息封装成
 * Network PDU 可用的 Transport PDU（未分段或 SAR 分段），并做反向解包。
 *
 * 这里只实现发送与接收控制/状态所需的“未分段”路径 + 基本分段发送。
 */
public final class MeshStack {

    // ---- SIG Model opcodes ----
    public static final int OP_ONOFF_GET = 0x8201;
    public static final int OP_ONOFF_SET = 0x8202;
    public static final int OP_ONOFF_SET_UNACK = 0x8203;
    public static final int OP_ONOFF_STATUS = 0x8204;

    public static final int OP_LIGHT_LIGHTNESS_GET = 0x824B;
    public static final int OP_LIGHT_LIGHTNESS_SET = 0x824C;
    public static final int OP_LIGHT_LIGHTNESS_SET_UNACK = 0x824D;
    public static final int OP_LIGHT_LIGHTNESS_STATUS = 0x824E;

    public static final int OP_LIGHT_CTL_SET = 0x825F;
    public static final int OP_LIGHT_CTL_SET_UNACK = 0x8260;
    public static final int OP_LIGHT_CTL_STATUS = 0x8261;

    public static final int OP_LIGHT_HSL_SET = 0x8277;
    public static final int OP_LIGHT_HSL_SET_UNACK = 0x8278;
    public static final int OP_LIGHT_HSL_STATUS = 0x8279;

    /** 序列号提供器（24-bit，由 MeshNode 统一维护） */
    public interface SeqProvider {
        int nextSeq();
    }

    private MeshStack() {
    }

    // ------------------------------------------------------------------
    // Access 消息编码
    // ------------------------------------------------------------------

    /** 把 opcode + 参数编码为 Access payload */
    public static byte[] accessPayload(int opcode, byte[] params) {
        byte[] op;
        if (opcode <= 0x7F) {
            op = new byte[]{(byte) (opcode & 0x7F)};
        } else if (opcode <= 0x3FFF) {
            op = new byte[]{(byte) ((opcode >> 8) & 0x3F | 0x40), (byte) (opcode & 0xFF)};
        } else {
            op = new byte[]{(byte) ((opcode >> 16) & 0xFF), (byte) ((opcode >> 8) & 0xFF), (byte) (opcode & 0xFF)};
        }
        byte[] out = new byte[op.length + (params == null ? 0 : params.length)];
        System.arraycopy(op, 0, out, 0, op.length);
        if (params != null) System.arraycopy(params, 0, out, op.length, params.length);
        return out;
    }

    public static int[] parseOpcode(byte[] access) {
        if (access == null || access.length == 0) return new int[]{0, 0};
        int b0 = access[0] & 0xFF;
        if ((b0 & 0x80) == 0) return new int[]{b0, 1};
        if ((b0 & 0xC0) == 0x80) {
            if (access.length < 2) return new int[]{0, 0};
            return new int[]{((b0 & 0x3F) << 8) | (access[1] & 0xFF), 2};
        }
        if (access.length < 3) return new int[]{0, 0};
        return new int[]{((b0 & 0x3F) << 16) | ((access[1] & 0xFF) << 8) | (access[2] & 0xFF), 3};
    }

    // ------------------------------------------------------------------
    // 未分段 Upper Transport PDU
    // ------------------------------------------------------------------

    /**
     * 未分段：TransPDU = TransportControl(1B: SEG=0, akf, aid) + AccessMessage + TransMIC
     * 其中 AccessMessage 已由上层提供（明文 access payload），TransMIC 由 CCM 产生。
     * 这里返回：transport control byte 与 加密后的 access+MIC 整体？
     * 规范：未分段的 Upper Transport PDU = SEQP? 不是：Upper Transport PDU =
     *   [TransportControlField (1 byte)] [Encrypted Access Payload + TransMIC]
     * 其中 CCM 加密的就是 Access payload（AppKey），输出密文+4字节 MIC。
     */
    public static byte[] buildUnsegmentedTransport(byte[] appKey, int seq, int src, int dst, int ivIndex,
                                                    byte[] accessPayload, boolean deviceKey) {
        byte akf = (byte) (deviceKey ? 0 : 1); // AKF=1 表示用 AppKey 加密
        int aid = deviceKey ? 0 : (MeshCrypto.k4(appKey) & 0x3F);
        // TransportControl: SEG=0 | AKF(1) | AID(6)
        byte tcf = (byte) ((akf & 1) << 6 | (aid & 0x3F));
        byte[] encrypted = deviceKey
                ? MeshCrypto.aesCcmEncrypt(appKey, MeshCrypto.accessNonce(seq, src, dst, ivIndex), accessPayload, 4)
                : MeshCrypto.encryptAccess(appKey, seq, src, dst, ivIndex, accessPayload);
        byte[] out = new byte[1 + encrypted.length];
        out[0] = tcf;
        System.arraycopy(encrypted, 0, out, 1, encrypted.length);
        return out;
    }

    // ------------------------------------------------------------------
    // 完整发送一个 Access 消息：组 Network PDU（未分段）
    // ------------------------------------------------------------------

    public static byte[] buildNetworkPdu(byte[] netEncKey, byte[] netPrivKey, int nid, int ivIndex,
                                         int src, int dst, int ttl, int seq,
                                         byte[] appKey, byte[] accessPayload) {
        byte[] transport = buildUnsegmentedTransport(appKey, seq, src, dst, ivIndex, accessPayload, false);
        return MeshCrypto.encryptNetworkPdu(nid, netEncKey, netPrivKey, ivIndex, 0, ttl, seq, src, dst, transport);
    }

    // ------------------------------------------------------------------
    // 接收：解 Network PDU → 解 Access payload
    // ------------------------------------------------------------------

    public static final class IncomingMessage {
        public int src;
        public int dst;
        public int opcode;
        public byte[] params;
        public byte[] rawAccess;
    }

    /**
     * 处理一个收到的 Network PDU（已用 NetKey 解密），返回可解析的 Access 消息（未分段）。
     * 分段消息（SEG=1）暂不做重组，返回 null。
     */
    public static IncomingMessage handleIncoming(byte[] appKey, MeshCrypto.DecryptedNetworkPdu net) {
        if (net == null || net.transportPdu == null || net.transportPdu.length < 1 + 4) return null;
        int tcf = net.transportPdu[0] & 0xFF;
        int seg = (tcf >> 7) & 1;
        int akf = (tcf >> 6) & 1;
        if (seg == 1) return null; // 分段消息：暂不处理
        if (akf != 1) return null; // 只处理 AppKey 加密的 access 消息

        byte[] enc = new byte[net.transportPdu.length - 1];
        System.arraycopy(net.transportPdu, 1, enc, 0, enc.length);
        byte[] access = MeshCrypto.decryptAccess(appKey, net.seq, net.src, net.dst, net.ivIndex, enc);
        if (access == null) return null;

        IncomingMessage m = new IncomingMessage();
        m.src = net.src;
        m.dst = net.dst;
        m.rawAccess = access;
        int[] op = parseOpcode(access);
        m.opcode = op[0];
        m.params = new byte[access.length - op[1]];
        System.arraycopy(access, op[1], m.params, 0, m.params.length);
        return m;
    }

    // ------------------------------------------------------------------
    // 常见 SIG 模型命令的参数编码
    // ------------------------------------------------------------------

    /** Generic OnOff Set：onOff(1) + tid(1) [+ optional transition] */
    public static byte[] onOffParams(boolean on, int tid) {
        return new byte[]{(byte) (on ? 1 : 0), (byte) (tid & 0xFF)};
    }

    /** Light Lightness Set：lightness(2 LE) + tid(1) */
    public static byte[] lightnessParams(int lightness, int tid) {
        return new byte[]{(byte) (lightness & 0xFF), (byte) ((lightness >> 8) & 0xFF), (byte) (tid & 0xFF)};
    }

    /** Light CTL Set：lightness(2) + temperature(2) + deltaUV(2) + tid(1) */
    public static byte[] ctlParams(int lightness, int temperature, int deltaUv, int tid) {
        return new byte[]{
                (byte) (lightness & 0xFF), (byte) ((lightness >> 8) & 0xFF),
                (byte) (temperature & 0xFF), (byte) ((temperature >> 8) & 0xFF),
                (byte) (deltaUv & 0xFF), (byte) ((deltaUv >> 8) & 0xFF),
                (byte) (tid & 0xFF)
        };
    }

    /** Light HSL Set：lightness(2) + hue(2) + saturation(2) + tid(1) */
    public static byte[] hslParams(int lightness, int hue, int saturation, int tid) {
        return new byte[]{
                (byte) (lightness & 0xFF), (byte) ((lightness >> 8) & 0xFF),
                (byte) (hue & 0xFF), (byte) ((hue >> 8) & 0xFF),
                (byte) (saturation & 0xFF), (byte) ((saturation >> 8) & 0xFF),
                (byte) (tid & 0xFF)
        };
    }

    public static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    public static int sigModelId(int opcode) {
        return opcode;
    }
}
