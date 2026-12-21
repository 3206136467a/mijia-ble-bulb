package com.blebulb.app.cloud;

/** 极简 Base64（UTF-8 字节，无换行），供 CloudAuth 在 Android/JVM 通用。 */
final class B64 {
    private static final char[] A = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private B64() {
    }

    static String encode(byte[] b) {
        StringBuilder sb = new StringBuilder((b.length + 2) / 3 * 4);
        for (int i = 0; i < b.length; i += 3) {
            int n = (b[i] & 0xFF) << 16;
            int rem = b.length - i;
            if (rem > 1) n |= (b[i + 1] & 0xFF) << 8;
            if (rem > 2) n |= (b[i + 2] & 0xFF);
            sb.append(A[(n >> 18) & 63]);
            sb.append(A[(n >> 12) & 63]);
            sb.append(rem > 1 ? A[(n >> 6) & 63] : '=');
            sb.append(rem > 2 ? A[n & 63] : '=');
        }
        return sb.toString();
    }

    static byte[] decode(String s) {
        int[] map = new int[128];
        java.util.Arrays.fill(map, -1);
        for (int i = 0; i < A.length; i++) map[A[i]] = i;
        int n = s.length();
        while (n > 0 && (s.charAt(n - 1) == '=' || s.charAt(n - 1) == '\n' || s.charAt(n - 1) == '\r')) n--;
        byte[] out = new byte[n * 3 / 4];
        int o = 0;
        for (int i = 0; i < n; i += 4) {
            int n0 = map[s.charAt(i)];
            int n1 = i + 1 < n ? map[s.charAt(i + 1)] : 0;
            int n2 = i + 2 < n ? map[s.charAt(i + 2)] : 0;
            int n3 = i + 3 < n ? map[s.charAt(i + 3)] : 0;
            int v = (n0 << 18) | (n1 << 12) | (n2 << 6) | n3;
            out[o++] = (byte) (v >> 16);
            if (i + 2 < n) out[o++] = (byte) (v >> 8);
            if (i + 3 < n) out[o++] = (byte) v;
        }
        return out;
    }
}
