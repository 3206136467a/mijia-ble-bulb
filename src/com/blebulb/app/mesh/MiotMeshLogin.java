package com.blebulb.app.mesh;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.zip.CRC32;

import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 小米 MiOT BLE Mesh 直连登录（FE95 服务，特征 0x0010 / 0x0016）。
 *
 * 帧格式（0016 通道），由 nettacker 逆向的 yeelink.light.mbulb3 序列：
 *   write 0010: A4
 *   notify 0016: 00 00 04 00 06 f2               参数 f2=242
 *   write 0016: 00 00 05 00 06 f2
 *   notify 0016: 00 00 04 01 + 0xf2 * 242
 *   write 0016: 00 00 05 01 + 0xf2 * 242
 *   write 0010: 50 00 00 00
 *   write 0016: 00 00 00 03 01 00                 FlowPacket pkgType=3 count=1
 *   notify 0016: 00 00 01 01                       ACK status=1
 *   write 0016: 01 00 + 64B P-256 客户端公钥       DataPacket
 *   notify 0016: 00 00 01 00                       ACK
 *   notify 0016: 00 00 02 03 + 64B 设备公钥        SingleCtrPacket
 *   write 0016: 00 00 03 00                        SingleAct
 *   write 0016: 00 00 00 05 01 00                 FlowPacket pkgType=5
 *   notify 0016: 00 00 01 01
 *   write 0016: 01 00 + AES-CCM(CRC32(devPub))     DataPacket
 *   notify 0016: 00 00 01 00
 *   notify 0010: 51 00 00 00                      登录完成
 *
 * 会话密钥：
 *   secretKey  = ECDH(P-256, clientPriv, devicePub)（32 字节）
 *   sessionKey = HKDF-SHA256(secretKey || gatt_ltmk(32B),
 *                            salt="miot-mesh-login-salt",
 *                            info="miot-mesh-login-info", len=64)
 *   authBlob   = AES-CCM(key=sessionKey[16..32], nonce=0x101112131415161718191a1b,
 *                        plaintext=CRC32(devicePub) 小端 4 字节, mic=4)
 */
public class MiotMeshLogin {

    public interface Listener {
        void onLog(String line);
        void onLoginComplete(byte[] sessionKey);
        void onLoginFailed(String reason);
    }

    private final Listener listener;

    private KeyPair keyPair;
    private byte[] clientPubRaw;   // 64 字节（无 0x04 前缀）
    private byte[] devicePubRaw;   // 64 字节
    private byte[] sessionKey;
    private byte[] ltmk;           // 32 字节（云端 gatt_ltmk）

    private int state = 0;
    private int a4Retries = 0;
    private int flowRetries = 0;
    private int authFlowRetries = 0;

    public MiotMeshLogin(Listener l) {
        this.listener = l;
    }

    public void setLtmk(byte[] ltmk) {
        this.ltmk = ltmk;
    }

    public byte[] getSessionKey() {
        return sessionKey;
    }

    public byte[] getDevicePubRaw() {
        return devicePubRaw;
    }

    public int getState() {
        return state;
    }

    public boolean isComplete() {
        return state >= 11;
    }

    public boolean isWaitingForA4Response() {
        return state == 0;
    }

    public boolean isWaitingForInitialResponse() {
        return state == 2;
    }

    public boolean isWaitingForFlowAck() {
        return state == 3;
    }

    public boolean isWaitingForAuthFlowAck() {
        return state == 5;
    }

    /** 生成客户端 P-256 密钥对，返回 64 字节裸公钥（x||y） */
    public byte[] generateKeyPair() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        keyPair = kpg.generateKeyPair();
        PublicKey pub = keyPair.getPublic();
        byte[] enc = pub.getEncoded();
        if (enc.length >= 65) {
            byte[] raw = new byte[64];
            System.arraycopy(enc, enc.length - 64, raw, 0, 64);
            clientPubRaw = raw;
            return raw;
        }
        throw new Exception("unexpected public key encoding len=" + enc.length);
    }

    public byte[] getClientPubRaw() {
        return clientPubRaw;
    }

    /** 设置设备公钥（64 字节 x||y）并计算 sessionKey（需要 ltmk 已设置） */
    public void completeAuth(byte[] devPubRaw) throws Exception {
        this.devicePubRaw = devPubRaw;
        byte[] prefix = new byte[]{
                0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2A, (byte) 0x86, 0x48, (byte) 0xCE,
                0x3D, 0x02, 0x01, 0x06, 0x08, 0x2A, (byte) 0x86, 0x48, (byte) 0xCE,
                0x3D, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00, 0x04
        };
        byte[] x509 = new byte[prefix.length + 64];
        System.arraycopy(prefix, 0, x509, 0, prefix.length);
        System.arraycopy(devPubRaw, 0, x509, prefix.length, 64);
        PublicKey devPub = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(x509));

        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(keyPair.getPrivate());
        ka.doPhase(devPub, true);
        byte[] shared = ka.generateSecret();

        if (ltmk == null || ltmk.length != 32) {
            throw new Exception("缺少 32 字节设备 ltmk（gatt_ltmk）");
        }
        sessionKey = hkdfSha256(concat(shared, ltmk),
                "miot-mesh-login-salt".getBytes(StandardCharsets.UTF_8),
                "miot-mesh-login-info".getBytes(StandardCharsets.UTF_8), 64);
        listener.onLog("sessionKey derived len=" + sessionKey.length);
    }

    /** 认证 blob：AES-CCM(sessionKey[16..32], nonce=1011...1a1b, CRC32(devPub) LE) */
    public byte[] buildAuthBlob() {
        if (sessionKey == null || devicePubRaw == null) return null;
        CRC32 crc = new CRC32();
        crc.update(devicePubRaw);
        long v = crc.getValue();
        byte[] plain = new byte[]{(byte) (v & 0xFF), (byte) ((v >> 8) & 0xFF),
                (byte) ((v >> 16) & 0xFF), (byte) ((v >> 24) & 0xFF)};
        byte[] key = new byte[16];
        System.arraycopy(sessionKey, 16, key, 0, 16);
        byte[] nonce = hexBytes("101112131415161718191a1b");
        return MeshCrypto.aesCcmEncrypt(key, nonce, plain, 4);
    }

    /** 设备公钥 CRC32 小端（用于日志/调试） */
    public byte[] devicePubCrcLe() {
        CRC32 crc = new CRC32();
        crc.update(devicePubRaw);
        long v = crc.getValue();
        return new byte[]{(byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24)};
    }

    /**
     * 启动：生成密钥对并返回第一帧（写 0010: A4），随后由 onNotify 驱动。
     */
    public byte[] start() throws Exception {
        generateKeyPair();
        state = 0;
        a4Retries = 0;
        flowRetries = 0;
        authFlowRetries = 0;
        return new byte[]{(byte) 0xA4};
    }

    /**
     * 处理一条通知（来自 0010 或 0016），返回要写回的帧列表（可能多条）。
     */
    public java.util.List<byte[]> notify(boolean from0010, byte[] data) {
        java.util.List<byte[]> out = new java.util.ArrayList<>();
        if (data == null || data.length == 0) return out;

        if (from0010) {
            if (data.length >= 1 && (data[0] & 0xFF) == 0x51) {
                state = 11;
                listener.onLog("0010 51 -> 登录完成");
                listener.onLoginComplete(sessionKey);
            }
            return out;
        }

        // 0016 通知
        if (state == 0) {
            if (data.length >= 6 && data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x04 && data[3] == 0x00) {
                byte[] w = new byte[]{0x00, 0x00, 0x05, 0x00, data[4], data[5]};
                out.add(w);
                state = 1;
            }
            return out;
        }
        if (state == 1) {
            if (data.length >= 4 && data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x04 && data[3] == 0x01) {
                byte[] w = new byte[data.length];
                w[0] = 0x00; w[1] = 0x00; w[2] = 0x05; w[3] = 0x01;
                System.arraycopy(data, 4, w, 4, data.length - 4);
                out.add(w);
                out.add(new byte[]{0x50, 0x00, 0x00, 0x00}); // 0010 mesh login step 3
                state = 2;
            }
            return out;
        }
        if (state == 2) {
            listener.onLog("state2: 收到通知 while waiting 0010 resp");
            out.add(new byte[]{0x00, 0x00, 0x00, 0x03, 0x01, 0x00}); // FlowPacket pkgType=3
            state = 3;
            return out;
        }
        if (state == 3) {
            if (data.length >= 4 && data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x01) {
                byte[] w = new byte[2 + 64];
                w[0] = 0x01; w[1] = 0x00;
                System.arraycopy(clientPubRaw, 0, w, 2, 64);
                out.add(w);
                state = 4;
            }
            return out;
        }
        if (state == 4) {
            if (data.length >= 4 && data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x01) {
                state = 40;
            }
            return out;
        }
        if (state == 40) {
            if (data.length >= 68 && data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x02) {
                byte[] devPub = new byte[64];
                System.arraycopy(data, 4, devPub, 0, 64);
                try {
                    completeAuth(devPub);
                } catch (Exception e) {
                    listener.onLoginFailed("密钥派生失败: " + e);
                    return out;
                }
                out.add(new byte[]{0x00, 0x00, 0x03, 0x00}); // SingleAct
                out.add(new byte[]{0x00, 0x00, 0x00, 0x05, 0x01, 0x00}); // Flow pkgType=5
                state = 5;
            }
            return out;
        }
        if (state == 5) {
            if (data.length >= 4 && data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x01) {
                byte[] blob = buildAuthBlob();
                if (blob == null) {
                    listener.onLoginFailed("认证 blob 为空");
                    return out;
                }
                byte[] w = new byte[2 + blob.length];
                w[0] = 0x01; w[1] = 0x00;
                System.arraycopy(blob, 0, w, 2, blob.length);
                out.add(w);
                state = 6;
            }
            return out;
        }
        if (state == 6) {
            if (data.length >= 4 && data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x01) {
                state = 7;
            }
            return out;
        }
        return out;
    }

    /** 握手超时重试：state 0 重发 A4（1次）；state 2 发 FlowPacket(3)；state 3/5 重试 FlowPacket（各最多2次）。 */
    public java.util.List<byte[]> onTimeout() {
        java.util.List<byte[]> out = new java.util.ArrayList<>();
        if (state == 0 && a4Retries < 1) {
            a4Retries++;
            listener.onLog("state0 A4 timeout -> retry " + a4Retries);
            out.add(new byte[]{(byte) 0xA4});
        } else if (state == 2) {
            listener.onLog("state2 timeout -> 发 FlowPacket(3)");
            out.add(new byte[]{0x00, 0x00, 0x00, 0x03, 0x01, 0x00});
            state = 3;
        } else if (state == 3 && flowRetries < 2) {
            flowRetries++;
            listener.onLog("state3 FlowPacket(3) ACK timeout -> retry " + flowRetries);
            out.add(new byte[]{0x00, 0x00, 0x00, 0x03, 0x01, 0x00});
        } else if (state == 5 && authFlowRetries < 2) {
            authFlowRetries++;
            listener.onLog("state5 FlowPacket(5) ACK timeout -> retry " + authFlowRetries);
            out.add(new byte[]{0x00, 0x00, 0x00, 0x05, 0x01, 0x00});
        }
        return out;
    }

    // ------------------------------------------------------------------
    // HKDF-SHA256（RFC 5869）
    // ------------------------------------------------------------------

    public static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int length) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        if (salt == null || salt.length == 0) salt = new byte[32];
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        mac.update(ikm);
        byte[] prk = mac.doFinal();

        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        byte[] out = new byte[length];
        byte[] t = new byte[0];
        int pos = 0, counter = 1;
        while (pos < length) {
            mac.reset();
            mac.update(t);
            if (info != null) mac.update(info);
            mac.update((byte) counter);
            t = mac.doFinal();
            int n = Math.min(t.length, length - pos);
            System.arraycopy(t, 0, out, pos, n);
            pos += n;
            counter++;
        }
        return out;
    }

    public static byte[] hexBytes(String s) {
        s = s.replace(" ", "");
        byte[] r = new byte[s.length() / 2];
        for (int i = 0; i < r.length; i++) r[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return r;
    }

    public static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
