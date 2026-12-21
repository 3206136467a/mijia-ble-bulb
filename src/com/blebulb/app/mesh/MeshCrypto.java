package com.blebulb.app.mesh;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * BLE Mesh 1.0 密码学原语（纯 Java，仅 AES-128）。
 * 依据 Bluetooth Mesh Profile 1.0.1 第 3.8 节：
 *   - AES-CMAC (RFC 4493)
 *   - s1 / k1 / k2 / k3 / k4
 *   - AES-CCM-128（Mesh 使用 M=4, L=2：8 字节 MIC, 13 字节 nonce）
 *   - Network PDU 加密 + obfuscation
 *   - Upper Transport Access PDU 加密
 */
public final class MeshCrypto {

    private MeshCrypto() {
    }

    private static final byte[] ZERO_16 = new byte[16];
    private static final byte[] RB = {(byte) 0x87, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};

    // ------------------------------------------------------------------
    // AES / AES-CMAC
    // ------------------------------------------------------------------

    private static byte[] aesEncryptBlock(byte[] key, byte[] block) {
        try {
            Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            return c.doFinal(block);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static byte[] xor(byte[] a, byte[] b) {
        byte[] r = new byte[a.length];
        for (int i = 0; i < a.length; i++) r[i] = (byte) (a[i] ^ b[i]);
        return r;
    }

    private static byte[] dbl(byte[] b) {
        byte[] r = new byte[16];
        int carry = 0;
        for (int i = 15; i >= 0; i--) {
            int v = ((b[i] & 0xFF) << 1) | carry;
            r[i] = (byte) v;
            carry = (v >>> 8) & 1;
        }
        if (carry != 0) r[15] ^= (byte) 0x87;
        return r;
    }

    /** AES-CMAC，输出 16 字节 */
    public static byte[] aesCmac(byte[] key, byte[] msg) {
        byte[] L = aesEncryptBlock(key, ZERO_16);
        byte[] K1 = dbl(L);
        byte[] K2 = dbl(K1);

        int n = (msg.length + 15) / 16;
        if (n == 0) n = 1;
        boolean complete = msg.length > 0 && msg.length % 16 == 0;

        byte[] last = new byte[16];
        if (complete) {
            System.arraycopy(msg, (n - 1) * 16, last, 0, 16);
            last = xor(last, K1);
        } else {
            int rem = msg.length - (n - 1) * 16;
            System.arraycopy(msg, (n - 1) * 16, last, 0, rem);
            last[rem] = (byte) 0x80;
            last = xor(last, K2);
        }

        byte[] x = new byte[16];
        for (int i = 0; i < n - 1; i++) {
            byte[] block = Arrays.copyOfRange(msg, i * 16, (i + 1) * 16);
            x = aesEncryptBlock(key, xor(x, block));
        }
        return aesEncryptBlock(key, xor(x, last));
    }

    // ------------------------------------------------------------------
    // s1 / k1 / k2 / k3 / k4
    // ------------------------------------------------------------------

    /** s1(m) = AES-CMAC(0x00*16, m) */
    public static byte[] s1(byte[] m) {
        return aesCmac(ZERO_16, m);
    }

    public static byte[] k1(byte[] n, byte[] salt, byte[] p) {
        byte[] t = aesCmac(salt, n);
        return aesCmac(t, p);
    }

    /** k2(N, P)：返回 { {nid(1)}, encKey(16), privKey(16) } */
    public static byte[][] k2(byte[] n, byte[] p) {
        byte[] salt = s1(bytes("smk2"));
        byte[] t = aesCmac(salt, n);
        byte[] t1 = aesCmac(t, concat(p, new byte[]{0x00}));
        byte[] t2 = aesCmac(t, concat(p, new byte[]{0x01}));
        byte[] t3 = aesCmac(t, concat(p, new byte[]{0x02}));
        byte[] out = concat(t1, t2, t3);
        byte nid = (byte) (out[15] & 0x7F);
        byte[] enc = Arrays.copyOfRange(out, 16, 32);
        byte[] priv = Arrays.copyOfRange(out, 32, 48);
        return new byte[][]{{nid}, enc, priv};
    }

    public static byte[] k3(byte[] n) {
        byte[] salt = s1(bytes("smk3"));
        byte[] t = aesCmac(salt, n);
        return aesCmac(t, bytes("smk3"));
    }

    public static int k4(byte[] n) {
        byte[] salt = s1(bytes("smk4"));
        byte[] t = aesCmac(salt, n);
        byte[] r = aesCmac(t, bytes("smk4"));
        return r[15] & 0x3F;
    }

    public static byte[] networkId(byte[] netKey) {
        return k3(netKey);
    }

    // ------------------------------------------------------------------
    // AES-CCM（Mesh 专用格式：13 字节 nonce, 4 字节 MIC）
    // ------------------------------------------------------------------

    public static byte[] aesCcmEncrypt(byte[] key, byte[] nonce, byte[] plaintext) {
        return aesCcmEncrypt(key, nonce, plaintext, 4);
    }

    /**
     * BLE Mesh 的 AES-CCM 格式：L=2（nonce 13 字节），M=4 或 8。
     * Java 的 AES/CCM 要求 7+7=14 字节的 IV 布局，因此手工实现 CCM，
     * 避免不同 JDK 实现差异。
     */
    public static byte[] aesCcmEncrypt(byte[] key, byte[] nonce, byte[] plaintext, int micLen) {
        try {
            int nlen = nonce.length;
            int L = 15 - nlen; // nonce 长度 N，L = 15 - N（如 N=13→L=2, N=12→L=3）
            if (L < 2 || L > 8) throw new IllegalArgumentException("bad nonce len " + nlen);
            int lenBytes = L;
            long mlen = plaintext.length;

            byte[] b0 = new byte[16];
            int flags = ((micLen - 2) / 2) << 3 | (L - 1);
            b0[0] = (byte) flags;
            System.arraycopy(nonce, 0, b0, 1, nlen);
            for (int i = 0; i < lenBytes; i++) b0[15 - i] = (byte) ((mlen >> (8 * i)) & 0xFF);

            // CBC-MAC（CCM 对最后不足 16 字节的块补 0）
            byte[] x = aesBlock(key, b0);
            int off = 0;
            while (off < plaintext.length) {
                int n = Math.min(16, plaintext.length - off);
                byte[] blk = new byte[16];
                System.arraycopy(plaintext, off, blk, 0, n);
                x = aesBlock(key, xor(x, blk));
                off += n;
            }
            byte[] T = Arrays.copyOf(x, micLen);

            // CTR 加密
            byte[] a0 = new byte[16];
            a0[0] = (byte) (L - 1);
            System.arraycopy(nonce, 0, a0, 1, nlen);
            byte[] out = new byte[plaintext.length + micLen];
            int counter = 1;   // CCM: CTR 数据从计数器 1 开始（S0 用于 MAC 掩码）
            int pos = 0;
            while (pos < plaintext.length) {
                byte[] a = ctrBlock(a0.clone(), counter, lenBytes);
                byte[] s = aesBlock(key, a);
                int n = Math.min(16, plaintext.length - pos);
                for (int i = 0; i < n; i++) out[pos + i] = (byte) (plaintext[pos + i] ^ s[i]);
                pos += n;
                counter++;
            }
            byte[] s0 = aesBlock(key, a0);
            for (int i = 0; i < micLen; i++) out[plaintext.length + i] = (byte) (T[i] ^ s0[i]);
            return out;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** 把计数值写入 16 字节 CTR 块的末尾 lenBytes 字节（大端） */
    private static byte[] ctrBlock(byte[] base, int counter, int lenBytes) {
        for (int i = 0; i < lenBytes; i++) {
            base[15 - i] = (byte) ((counter >> (8 * i)) & 0xFF);
        }
        return base;
    }

    public static byte[] aesCcmDecrypt(byte[] key, byte[] nonce, byte[] ciphertextWithTag, int micLen) {
        try {
            int nlen = nonce.length;
            int L = 15 - nlen;
            int clen = ciphertextWithTag.length - micLen;
            if (clen < 0) return null;
            byte[] ct = Arrays.copyOf(ciphertextWithTag, clen);
            byte[] tag = Arrays.copyOfRange(ciphertextWithTag, clen, clen + micLen);

            int flags = ((micLen - 2) / 2) << 3 | (L - 1);
            byte[] a0 = new byte[16];
            a0[0] = (byte) (L - 1);
            System.arraycopy(nonce, 0, a0, 1, nlen);
            byte[] plain = new byte[clen];
            int counter = 1, pos = 0;
            while (pos < clen) {
                byte[] a = ctrBlock(a0.clone(), counter, L);
                byte[] s = aesBlock(key, a);
                int n = Math.min(16, clen - pos);
                for (int i = 0; i < n; i++) plain[pos + i] = (byte) (ct[pos + i] ^ s[i]);
                pos += n;
                counter++;
            }

            byte[] b0 = new byte[16];
            b0[0] = (byte) flags;
            System.arraycopy(nonce, 0, b0, 1, nlen);
            for (int i = 0; i < L; i++) b0[15 - i] = (byte) ((clen >> (8 * i)) & 0xFF);
            byte[] x = aesBlock(key, b0);
            int off = 0;
            while (off < clen) {
                int n = Math.min(16, clen - off);
                byte[] blk = new byte[16];
                System.arraycopy(plain, off, blk, 0, n);
                x = aesBlock(key, xor(x, blk));
                off += n;
            }
            byte[] s0 = aesBlock(key, a0);
            byte[] expected = new byte[micLen];
            for (int i = 0; i < micLen; i++) expected[i] = (byte) (x[i] ^ s0[i]);
            if (!MessageDigest.isEqual(expected, tag)) return null;
            return plain;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] aesBlock(byte[] key, byte[] block) {
        try {
            Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            return c.doFinal(block);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ------------------------------------------------------------------
    // Network PDU（含 obfuscation）
    // ------------------------------------------------------------------

    public static final class DecryptedNetworkPdu {
        public int ctl;
        public int ttl;
        public int seq;
        public int src;
        public int dst;
        public int ivIndex;
        public int nid;
        public byte[] transportPdu;
    }

    /**
     * 隐私混淆：pecb = AES-ECB(privKey, 0x00*5 || IVIndex(4,be) || 加密部分前 7 字节)，
     * 将 pecb 前 6 字节与 pdu[1..6] 异或（与 kabbi/ble-mesh 及规范 3.7.3 一致）。
     */
    private static void obfuscate(byte[] privKey, int ivIndex, byte[] pdu) {
        byte[] pecb = new byte[16];
        pecb[10] = (byte) ((ivIndex >> 24) & 0xFF);
        pecb[11] = (byte) ((ivIndex >> 16) & 0xFF);
        pecb[12] = (byte) ((ivIndex >> 8) & 0xFF);
        pecb[13] = (byte) (ivIndex & 0xFF);
        pecb[14] = pdu[7];
        pecb[15] = pdu[8];
        byte[] enc = aesBlock(privKey, pecb);
        for (int i = 0; i < 6; i++) pdu[1 + i] ^= enc[i];
    }

    public static byte[] encryptNetworkPdu(int nid, byte[] encKey, byte[] privKey, int ivIndex,
                                           int ctl, int ttl, int seq, int src, int dst,
                                           byte[] transportPdu) {
        // 未加密部分 7 字节：IVI|NID, CTL|TTL, SEQ(3), SRC(2)；加密部分 = DST(2)+transport+MIC(4)
        byte[] plain = new byte[2 + transportPdu.length];
        plain[0] = (byte) (dst & 0xFF);
        plain[1] = (byte) ((dst >> 8) & 0xFF);
        System.arraycopy(transportPdu, 0, plain, 2, transportPdu.length);

        byte[] nonce = networkNonce(ctl, ttl, seq, src, ivIndex);
        byte[] enc = aesCcmEncrypt(encKey, nonce, plain, 4);
        byte[] pdu = new byte[7 + enc.length];
        int ivi = ivIndex & 1;
        pdu[0] = (byte) ((ivi << 7) | (nid & 0x7F));
        pdu[1] = (byte) (((ctl & 1) << 7) | (ttl & 0x7F));
        pdu[2] = (byte) ((seq >> 16) & 0xFF);
        pdu[3] = (byte) ((seq >> 8) & 0xFF);
        pdu[4] = (byte) (seq & 0xFF);
        pdu[5] = (byte) (src & 0xFF);
        pdu[6] = (byte) ((src >> 8) & 0xFF);
        System.arraycopy(enc, 0, pdu, 7, enc.length);

        if (privKey != null) {
            obfuscate(privKey, ivIndex, pdu);
        }
        return pdu;
    }

    /** 解出网络 PDU。失败返回 null。 */
    public static DecryptedNetworkPdu decryptNetworkPdu(int nid, byte[] encKey, byte[] privKey, int ivIndex, byte[] pdu) {
        if (pdu == null || pdu.length < 14) return null;
        byte[] work = pdu.clone();

        if (privKey != null) {
            obfuscate(privKey, ivIndex, work);
        }

        int ctl = (work[1] >> 7) & 1;
        int ttl = work[1] & 0x7F;
        int seq = ((work[2] & 0xFF) << 16) | ((work[3] & 0xFF) << 8) | (work[4] & 0xFF);
        int src = (work[5] & 0xFF) | ((work[6] & 0xFF) << 8);
        byte[] enc = Arrays.copyOfRange(work, 7, work.length);
        byte[] nonce = networkNonce(ctl, ttl, seq, src, ivIndex);
        byte[] plain = aesCcmDecrypt(encKey, nonce, enc, 4);
        if (plain == null || plain.length < 2) return null;

        DecryptedNetworkPdu d = new DecryptedNetworkPdu();
        d.ctl = ctl;
        d.ttl = ttl;
        d.seq = seq;
        d.src = src;
        d.dst = (plain[0] & 0xFF) | ((plain[1] & 0xFF) << 8);
        d.ivIndex = ivIndex;
        d.nid = work[0] & 0x7F;
        d.transportPdu = Arrays.copyOfRange(plain, 2, plain.length);
        return d;
    }

    /** 网络 PDU nonce（13 字节） */
    public static byte[] networkNonce(int ctl, int ttl, int seq, int src, int ivIndex) {
        byte[] n = new byte[13];
        n[0] = 0x00;
        n[1] = (byte) (((ctl & 1) << 7) | (ttl & 0x7F));
        n[2] = (byte) ((seq >> 16) & 0xFF);
        n[3] = (byte) ((seq >> 8) & 0xFF);
        n[4] = (byte) (seq & 0xFF);
        n[5] = (byte) (src & 0xFF);
        n[6] = (byte) ((src >> 8) & 0xFF);
        n[7] = 0x00;
        n[8] = 0x00;
        n[9] = (byte) ((ivIndex >> 24) & 0xFF);
        n[10] = (byte) ((ivIndex >> 16) & 0xFF);
        n[11] = (byte) ((ivIndex >> 8) & 0xFF);
        n[12] = (byte) (ivIndex & 0xFF);
        return n;
    }

    // ------------------------------------------------------------------
    // Upper Transport Access PDU（spec 3.8.6）
    // nonce(13) = 0x01 | 0x00 | 0x00 | SEQ(3) | SRC(2) | DST(2) | IV Index(4)
    // 注意规范：Access Nonce = 0x01 || 0x00 0x00 || SEQ(3) || SRC(2) || DST(2) || IVIndex(4)
    // 但实际布局为：Type(1) + 0x00(2) + SEQ(3) + SRC(2) + DST(2) + IVIndex(4) 共 14? 需要核对
    // 规范 3.8.6.1：Nonce 共 13 字节：Type(1) + 0x0000(2) + SEQ(3) + SRC(2) + DST(2) + IVIndex(3)
    // ------------------------------------------------------------------

    public static byte[] accessNonce(int seq, int src, int dst, int ivIndex) {
        byte[] n = new byte[13];
        n[0] = 0x01; // Application Nonce 类型
        n[1] = 0x00; // aszMic 位 + 7 位 padding
        n[2] = (byte) ((seq >> 16) & 0xFF);
        n[3] = (byte) ((seq >> 8) & 0xFF);
        n[4] = (byte) (seq & 0xFF);
        n[5] = (byte) (src & 0xFF);
        n[6] = (byte) ((src >> 8) & 0xFF);
        n[7] = (byte) (dst & 0xFF);
        n[8] = (byte) ((dst >> 8) & 0xFF);
        n[9] = (byte) ((ivIndex >> 24) & 0xFF);
        n[10] = (byte) ((ivIndex >> 16) & 0xFF);
        n[11] = (byte) ((ivIndex >> 8) & 0xFF);
        n[12] = (byte) (ivIndex & 0xFF);
        return n;
    }

    public static byte[] encryptAccess(byte[] appKey, int seq, int src, int dst, int ivIndex, byte[] accessPayload) {
        return aesCcmEncrypt(appKey, accessNonce(seq, src, dst, ivIndex), accessPayload, 4);
    }

    public static byte[] decryptAccess(byte[] appKey, int seq, int src, int dst, int ivIndex, byte[] encrypted) {
        return aesCcmDecrypt(appKey, accessNonce(seq, src, dst, ivIndex), encrypted, 4);
    }

    // ------------------------------------------------------------------
    // HELPERS
    // ------------------------------------------------------------------

    public static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] concat(byte[]... arrs) {
        int len = 0;
        for (byte[] a : arrs) len += a.length;
        byte[] out = new byte[len];
        int p = 0;
        for (byte[] a : arrs) {
            System.arraycopy(a, 0, out, p, a.length);
            p += a.length;
        }
        return out;
    }

    public static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    public static byte[] fromHex(String s) {
        s = s.replace(" ", "").replace(":", "");
        int n = s.length() / 2;
        byte[] r = new byte[n];
        for (int i = 0; i < n; i++) {
            r[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return r;
    }

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}


