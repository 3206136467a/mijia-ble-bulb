package com.blebulb.app.mesh;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * miot-mesh-login 登录后的 MIoT Spec v2 数据通道（FE95 001a 写 / 001b 通知）。
 *
 * 依据原版米家 APK 反编译：
 *   - 写通道 s2f.OooO00o = SpecWriteChannelManager(wc1.OooOOOO=0x001a)，writeNoRsp
 *   - 读通道 aye.OooO00o = SpecChannelManager(wc1.OooOOOo=0x001b)，notify
 *   - 加密：AES-CCM-128，tag 4 字节，无 AAD（_m_j.d81 / _m_j.a1i）
 *       App→Dev: key = sessionKey[16..32]，iv = sessionKey[36..40]
 *       Dev→App: key = sessionKey[0..16]， iv = sessionKey[32..36]
 *   - 帧 = [seq16 LE][密文][tag4]
 *   - nonce(12) = iv(4) || 00 00 00 00 || seq16 LE || ctr16 LE
 *       计数器 c81：低 16 位为 seq，seq 回绕（bit15 翻转）时高 16 位 ctr 加 1；
 *       每次登录成功后原 App 重置计数器为 0。
 *
 * 明文为 MIoT Spec v2 帧（j9e / hv4 / q9e / p00）：
 *   [len16 LE][tid16 LE][op][...]
 *   len16 = (ver=2 << 12) | total_len
 *   op = 0x00 set_properties： [count u8] ( [siid u8][piid u16 LE][type16 u16 LE][value...] ) × count
 *   op = 0x01 set response：   [count u8] ( [siid u8][piid u16 LE][result u16 LE] ) × count
 *   op = 0x02 get_properties： [count u8] ( [siid u8][piid u16 LE] ) × count
 *   op = 0x03 get response：   [count u8] ( [siid u8][piid u16 LE][result u16 LE][type16][value] ) × count
 *   op = 0x04 properties_changed：[count u8] ( [siid u8][piid u16 LE][type16][value] ) × count
 *   op = 0xF0 protocol exchange：5 字节 [05 20][tid16 LE][0xF0]，登录后先发，设备应答后再 set/get
 *   type16 = (SpecValueType.bitValue << 12) | byteLength，与 APK 内枚举一致：
 *       BOOL=0, UINT8=1, INT8=2, UINT16=3, INT16=4, UINT32=5, INT32=6, UINT64=7, INT64=8, FLOAT=9, STRING=10
 *
 * 本灯（yeelink.light.mbulb3）的 Spec：
 *   siid=2 light: piid=1 on(bool) / piid=2 brightness(uint16, 1..65535) / piid=3 color-temperature(uint32, 2700..6500 K)
 */
public class MiotMeshControl {

    private final byte[] sessionKey;
    private byte[] txKey;   // sessionKey[16..32]
    private byte[] txIv;    // sessionKey[36..40]
    private byte[] rxKey;   // sessionKey[0..16]
    private byte[] rxIv;    // sessionKey[32..36]
    private int txSeq = 0, txCtr = 0;   // 与 d81/c81 一致：低16位 seq，bit15 翻转时高16位 ctr+1
    private int rxSeq = 0, rxCtr = 0;
    private int tid = 1;

    public MiotMeshControl(byte[] sessionKey) {
        this.sessionKey = sessionKey;
        this.txKey = slice(sessionKey, 16, 16);
        this.txIv = slice(sessionKey, 36, 4);
        this.rxKey = slice(sessionKey, 0, 16);
        this.rxIv = slice(sessionKey, 32, 4);
    }

    public byte[] txKey() { return txKey; }
    public byte[] txIv() { return txIv; }

    // ------------------------------------------------------------------
    // MIoT Spec v2 明文帧
    // ------------------------------------------------------------------

    /** set_properties 请求帧：每个参数 [siid, piid, type, value] */
    public static final class Prop {
        public final int siid, piid, type, value;

        public Prop(int siid, int piid, int type, int value) {
            this.siid = siid; this.piid = piid; this.type = type; this.value = value;
        }
    }

    /** SpecValueType.bitValue（原版 APK 枚举 clinit 实测：BOOL=0, UINT8=1, ...） */
    public static final int TYPE_BOOL = 0, TYPE_U8 = 1, TYPE_I8 = 2, TYPE_U16 = 3, TYPE_I16 = 4,
            TYPE_U32 = 5, TYPE_I32 = 6, TYPE_U64 = 7, TYPE_I64 = 8, TYPE_FLOAT = 9, TYPE_STRING = 10;

    /** 解析后的 Spec 响应条目 */
    public static final class SpecResult {
        public int op;
        public int tid;
        public int siid = -1, piid = -1;
        public int result = -1;   // set/get response 的 result；changed 无 result
        public int type = -1;
        public int value;
    }

    private int nextTid() {
        tid = (tid + 1) & 0xFFFF;
        if (tid == 0) tid = 1;
        return tid;
    }

    /** 构造 set_properties 明文帧 */
    public byte[] buildSetFrame(List<Prop> props) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(props.size());
        for (Prop p : props) {
            body.write(p.siid & 0xFF);
            body.write(p.piid & 0xFF);
            body.write((p.piid >> 8) & 0xFF);
            int type = p.type;
            int len;
            byte[] vb;
            switch (type) {
                case TYPE_BOOL:
                case TYPE_U8:
                case TYPE_I8:
                    len = 1; vb = new byte[]{(byte) p.value}; break;
                case TYPE_U16:
                case TYPE_I16:
                    len = 2; vb = new byte[]{(byte) p.value, (byte) (p.value >> 8)}; break;
                case TYPE_U32:
                case TYPE_I32:
                case TYPE_FLOAT:
                default:
                    len = 4; vb = new byte[]{(byte) p.value, (byte) (p.value >> 8),
                            (byte) (p.value >> 16), (byte) (p.value >> 24)}; break;
            }
            int type16 = (type << 12) | len;
            body.write(type16 & 0xFF);
            body.write((type16 >> 8) & 0xFF);
            body.write(vb, 0, vb.length);
        }
        byte[] b = body.toByteArray();
        int total = 5 + b.length;           // len16 + tid16 + op(1) + body
        int t = nextTid();
        byte[] frame = new byte[total];
        int len16 = (2 << 12) | (total & 0x0FFF);
        frame[0] = (byte) (len16 & 0xFF);
        frame[1] = (byte) ((len16 >> 8) & 0xFF);
        frame[2] = (byte) (t & 0xFF);
        frame[3] = (byte) ((t >> 8) & 0xFF);
        frame[4] = 0x00; // set_properties
        System.arraycopy(b, 0, frame, 5, b.length);
        return frame;
    }

    // ------------------------------------------------------------------
    // 加密并封装为 001a 数据通道帧
    // ------------------------------------------------------------------

    /** 加密：nonce = txIv(4) || 0000 0000 || seq16 LE || ctr16 LE（12 字节）；帧 = [seq16 LE][ct][tag4] */
    public byte[] buildEncryptedFrame(byte[] plaintext) {
        int s = txSeq & 0xFFFF;
        int ctr = txCtr & 0xFFFF;
        byte[] nonce = new byte[12];
        System.arraycopy(txIv, 0, nonce, 0, 4);
        nonce[8] = (byte) (s & 0xFF);
        nonce[9] = (byte) ((s >> 8) & 0xFF);
        nonce[10] = (byte) (ctr & 0xFF);
        nonce[11] = (byte) ((ctr >> 8) & 0xFF);
        byte[] ct = MeshCrypto.aesCcmEncrypt(txKey, nonce, plaintext, 4);
        // c81.OooO00o(): seq 自增，bit15 翻转时 ctr+1
        int old = txSeq;
        txSeq = (txSeq + 1) & 0xFFFF;
        if (((old & 0x8000) >> 15) != ((txSeq & 0x8000) >> 15)) txCtr = (txCtr + 1) & 0xFFFF;
        byte[] frame = new byte[2 + ct.length];
        frame[0] = (byte) (s & 0xFF);
        frame[1] = (byte) ((s >> 8) & 0xFF);
        System.arraycopy(ct, 0, frame, 2, ct.length);
        return frame;
    }

    /** 解密设备通知帧：[seq16 LE][ct][tag4]，nonce = rxIv(4) || 0000 || seq16 LE || ctr16 LE（共 12 字节；d81 中 arraycopy 目标偏移 v8=8，非 4） */
    public byte[] decryptMiotFrame(byte[] frame) {
        if (frame == null || frame.length < 6) return null;
        int s = (frame[0] & 0xFF) | ((frame[1] & 0xFF) << 8);
        int old = rxSeq;
        rxSeq = s;
        if (((old & 0x8000) >> 15) != ((s & 0x8000) >> 15)) rxCtr = (rxCtr + 1) & 0xFFFF;
        byte[] nonce = new byte[12];
        System.arraycopy(rxIv, 0, nonce, 0, 4);
        nonce[8] = (byte) (s & 0xFF);
        nonce[9] = (byte) ((s >> 8) & 0xFF);
        nonce[10] = (byte) (rxCtr & 0xFF);
        nonce[11] = (byte) ((rxCtr >> 8) & 0xFF);
        byte[] ct = new byte[frame.length - 2];
        System.arraycopy(frame, 2, ct, 0, ct.length);
        return MeshCrypto.aesCcmDecrypt(rxKey, nonce, ct, 4);
    }

    // ------------------------------------------------------------------
    // 常用命令
    // ------------------------------------------------------------------

    public byte[] setOn(boolean on) {
        return buildSetFrame(singleton(new Prop(2, 1, TYPE_BOOL, on ? 1 : 0)));
    }

    public byte[] setBrightness(int brightness) {
        // 1..65535
        int b = Math.max(1, Math.min(65535, brightness));
        return buildSetFrame(singleton(new Prop(2, 2, TYPE_U16, b)));
    }

    public byte[] setColorTemp(int kelvin) {
        int k = Math.max(2700, Math.min(6500, kelvin));
        return buildSetFrame(singleton(new Prop(2, 3, TYPE_U32, k)));
    }

    /** 0xF0 协议协商帧：登录后发送一次，之后才能 set/get。 */
    public byte[] buildProtocolExchangeFrame() {
        int total = 5;  // len16 + tid16 + op(0xF0)
        int t = nextTid();
        byte[] frame = new byte[total];
        int len16 = (2 << 12) | (total & 0x0FFF);
        frame[0] = (byte) (len16 & 0xFF);
        frame[1] = (byte) ((len16 >> 8) & 0xFF);
        frame[2] = (byte) (t & 0xFF);
        frame[3] = (byte) ((t >> 8) & 0xFF);
        frame[4] = (byte) 0xF0;
        return frame;
    }

    /** get_properties 请求帧（op 0x02）：[count][siid][piid(2LE)] × count */
    public byte[] buildGetFrame(List<Prop> props) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(props.size());
        for (Prop p : props) {
            body.write(p.siid & 0xFF);
            body.write(p.piid & 0xFF);
            body.write((p.piid >> 8) & 0xFF);
        }
        byte[] b = body.toByteArray();
        int total = 5 + b.length;
        int t = nextTid();
        byte[] frame = new byte[total];
        int len16 = (2 << 12) | (total & 0x0FFF);
        frame[0] = (byte) (len16 & 0xFF);
        frame[1] = (byte) ((len16 >> 8) & 0xFF);
        frame[2] = (byte) (t & 0xFF);
        frame[3] = (byte) ((t >> 8) & 0xFF);
        frame[4] = 0x02; // get_properties
        System.arraycopy(b, 0, frame, 5, b.length);
        return frame;
    }

    // ------------------------------------------------------------------
    // Spec 响应解析（对应原版 p00 / ff6 / tce）
    // ------------------------------------------------------------------

    private static int u8(byte[] f, int p) { return f[p] & 0xFF; }
    private static int u16(byte[] f, int p) { return (f[p] & 0xFF) | ((f[p + 1] & 0xFF) << 8); }
    private static int u32(byte[] f, int p) {
        return (f[p] & 0xFF) | ((f[p + 1] & 0xFF) << 8) | ((f[p + 2] & 0xFF) << 16) | ((f[p + 3] & 0xFF) << 24);
    }

    /** 解析设备回来的 Spec 明文（op 0xF0/0x01/0x03/0x04），异常/截断返回已解析部分 */
    public static List<SpecResult> parseSpecFrame(byte[] f) {
        List<SpecResult> out = new ArrayList<>();
        if (f == null || f.length < 5) return out;
        int tid = u16(f, 2);
        int op = u8(f, 4);
        if (op == 0xF0) {
            SpecResult r = new SpecResult();
            r.op = op; r.tid = tid;
            out.add(r);
            return out;
        }
        if (op != 0x01 && op != 0x03 && op != 0x04) return out;
        if (f.length < 6) return out;
        int p = 5;
        int count = u8(f, p++);
        for (int i = 0; i < count; i++) {
            if (p + 3 > f.length) break;
            SpecResult r = new SpecResult();
            r.op = op; r.tid = tid;
            r.siid = u8(f, p++);
            r.piid = u16(f, p); p += 2;
            if (op == 0x01) {
                // set response 每条只有 result16，没有 type/value
                if (p + 2 > f.length) break;
                r.result = u16(f, p); p += 2;
                out.add(r);
                continue;
            }
            if (op == 0x03) {
                if (p + 2 > f.length) break;
                r.result = u16(f, p); p += 2;
                if (r.result != 0) { out.add(r); continue; }
            }
            if (p + 2 > f.length) break;
            int t16 = u16(f, p); p += 2;
            r.type = t16 >>> 12;
            int len = t16 & 0x0FFF;
            if (p + len > f.length) break;
            if (len >= 4) r.value = u32(f, p);
            else if (len == 2) r.value = u16(f, p);
            else if (len == 1) r.value = u8(f, p);
            p += len;
            out.add(r);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // yeelink.light.mbulb3（Yeelight BLE Mesh 灯泡）mi.miot.ble（0100/0101/0102）直连协议
    // 依据官方 RN 插件 main.bundle module 10022 (translateFromPayload / handleBleConnectData)：
    //   写 00000101-0065-6c62-2e74-6f696d2e696d（writeWithoutResponse），经 AES-CCM 加密：
    //     SET 开头 0xAA，GET 开头 0xBB：
    //       开关 siid=2 piid=1 : SET AA 03 06 [01|00] 00   / GET BB 03 06
    //       亮度 siid=2 piid=2 : SET AA 03 01 [01..64]     / GET BB 03 01  (1..100%)
    //       色温 siid=2 piid=3 : SET AA 03 02 [hi] [lo]    / GET BB 03 02  (2700..6500K 大端)
    //   通知 00000102-0065-6c62-2e74-6f696d2e696d，经 AES-CCM 解密：
    //     03 06 [01|00] ...       -> 开关
    //     03 01 [pct] ...         -> 亮度 1..100%
    //     03 02 [hi] [lo] ...     -> 色温 Kelvin（大端）
    // ------------------------------------------------------------------

    /** 解析后的 0102 灯泡状态回包 */
    public static final class YglcState {
        public int siid;
        public int piid;
        public int value;
        public String name;
        public boolean initPowerOn;
        public boolean saveLastState;
    }

    public byte[] buildYglcSetOn(boolean on) {
        return new byte[]{(byte) 0xAA, 0x03, 0x06, (byte) (on ? 1 : 0), 0x00};
    }

    public byte[] buildYglcSetBrightness(int percent) {
        int p = Math.max(1, Math.min(100, percent));
        return new byte[]{(byte) 0xAA, 0x03, 0x01, (byte) p};
    }

    public byte[] buildYglcSetColorTemp(int kelvin) {
        int k = Math.max(2700, Math.min(6500, kelvin));
        return new byte[]{(byte) 0xAA, 0x03, 0x02, (byte) ((k >> 8) & 0xFF), (byte) (k & 0xFF)};
    }

    /** 延时关灯（siid=3, piid=3）：0=关闭，1..60 分钟 */
    public byte[] buildYglcSetDelayOff(int minutes) {
        int m = Math.max(0, Math.min(60, minutes));
        return new byte[]{(byte) 0xAA, 0x03, 0x03, (byte) m};
    }

    /** 凌动开关（siid=3, piid=5）：0=关闭，1=开启 */
    public byte[] buildYglcSetSmartSwitch(boolean enabled) {
        return new byte[]{(byte) 0xAA, 0x03, 0x05, (byte) (enabled ? 1 : 0)};
    }

    /**
     * 通电默认状态（siid=3, piid=11）：
     *   initPowerOn: 通电后默认开灯
     *   saveLastState: 恢复断电前灯光
     *   saveCurrentAsDefault: 将当前灯光保存为默认灯光（为 true 时 saveLastState 置 0）
     */
    public byte[] buildYglcSetPowerup(boolean initPowerOn, boolean saveLastState, boolean saveCurrentAsDefault) {
        byte b0 = (byte) (initPowerOn ? 1 : 0);
        byte b1 = (byte) (saveCurrentAsDefault ? 0 : (saveLastState ? 1 : 0));
        byte b2 = (byte) (saveCurrentAsDefault ? 1 : 0);
        return new byte[]{(byte) 0xAA, 0x03, 0x0B, b0, b1, b2};
    }

    public byte[] buildYglcGetOn() {
        return new byte[]{(byte) 0xBB, 0x03, 0x06};
    }

    public byte[] buildYglcGetBrightness() {
        return new byte[]{(byte) 0xBB, 0x03, 0x01};
    }

    public byte[] buildYglcGetColorTemp() {
        return new byte[]{(byte) 0xBB, 0x03, 0x02};
    }

    public byte[] buildYglcGetDelayOff() {
        return new byte[]{(byte) 0xBB, 0x03, 0x03};
    }

    public byte[] buildYglcGetSmartSwitch() {
        return new byte[]{(byte) 0xBB, 0x03, 0x05};
    }

    public byte[] buildYglcGetPowerup() {
        return new byte[]{(byte) 0xBB, 0x03, 0x0B};
    }

    public static YglcState parseYglcNotify(byte[] f) {
        if (f == null || f.length < 3 || (f[0] & 0xFF) != 0x03) return null;
        int sub = f[1] & 0xFF;
        YglcState st = new YglcState();
        switch (sub) {
            case 0x06:
                st.siid = 2; st.piid = 1; st.value = ((f[2] & 0xFF) == 1) ? 1 : 0; st.name = "on";
                return st;
            case 0x01:
                st.siid = 2; st.piid = 2; st.value = f[2] & 0xFF; st.name = "brightness";
                return st;
            case 0x02:
                if (f.length < 4) return null;
                st.siid = 2; st.piid = 3; st.value = ((f[2] & 0xFF) << 8) | (f[3] & 0xFF); st.name = "color_temp";
                return st;
            case 0x03:
                st.siid = 3; st.piid = 3; st.value = f[2] & 0xFF; st.name = "delay_off";
                return st;
            case 0x05:
                st.siid = 3; st.piid = 5; st.value = f[2] & 0xFF; st.name = "smart_switch";
                return st;
            case 0x0B:
                if (f.length < 4) return null;
                st.siid = 3; st.piid = 11;
                st.initPowerOn = (f[2] & 0xFF) == 1;
                st.saveLastState = (f[3] & 0xFF) == 1;
                st.value = ((f[2] & 0xFF) << 8) | (f[3] & 0xFF);
                st.name = "powerup";
                return st;
            default:
                return null;
        }
    }

    /** 诊断：构造整帧不进入异步队列的 MIoT BLE-RUDP 明文，1..255 个可自定义字节。 */
    public byte[] buildRudpProbe(byte[] payload) {
        if (payload == null || payload.length < 1 || payload.length > 255) {
            throw new IllegalArgumentException("RUDP payload must be 1..255 bytes");
        }
        int total = 12 + payload.length;
        byte[] f = new byte[total];
        f[0] = 0x00;
        f[1] = 0x00;
        f[2] = sequenceNumber();
        f[3] = 0x00; // stdio channel, fragmentation off
        f[9] = (byte) payload.length;
        System.arraycopy(payload, 0, f, 12, payload.length);
        return f;
    }

    private int rudpSeq;

    private byte sequenceNumber() {
        int n = rudpSeq;
        rudpSeq = (rudpSeq + 1) & 0xFF;
        return (byte) n;
    }

    /**
     * 兼容旧调用：001a 与 002b 一样都是 16 位 seq 前缀（d81 实现），
     * 之前 001a 用 8 位 seq 是错的。on001a 参数保留但不再改变格式。
     */
    public byte[] buildEncryptedFrame(byte[] plaintext, boolean on001a) {
        return buildEncryptedFrame(plaintext);
    }

    public byte[] decryptMiotFrame(byte[] frame, boolean on001a) {
        return decryptMiotFrame(frame);
    }

    private static List<Prop> singleton(Prop p) {
        List<Prop> l = new ArrayList<>();
        l.add(p);
        return l;
    }

    public static byte[] slice(byte[] a, int off, int len) {
        byte[] r = new byte[len];
        System.arraycopy(a, off, r, 0, len);
        return r;
    }

    public static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }
}
