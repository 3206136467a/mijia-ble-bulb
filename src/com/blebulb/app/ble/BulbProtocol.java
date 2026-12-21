package com.blebulb.app.ble;

/**
 * 常见 BLE 透传 LED 灯泡（HM-10 / FFE0 类模块）的指令编码器。
 *
 * 依据：同类灯泡普遍使用 "0x55 0xAA + 命令码 + 数据字节" 的 7 字节帧；
 * 本工程支持以下两种在售最多的帧格式（可在 BulbController 选择）：
 *
 *  A. 7 字节 RGB 帧：  55 AA 07 02 RR GG BB
 *  B. 7 字节 RGBW 帧： 55 AA 07 03 RR GG BB WW   （带混白通道，白光=色温模拟）
 *
 * 开/关：55 AA 0A 00 01 00 00   /   55 AA 0A 00 00 00 00
 * 亮度：55 AA 10 00 BB 00 00   （BB = 0x00..0x64，0..100%）
 * 色温：55 AA 0F 00 TT 00 00   （TT = 0x00..0x64，0 暖 → 0x64 冷）
 */
public final class BulbProtocol {

    public static final int CMD_POWER = 0x0A;
    public static final int CMD_TEMP = 0x0F;
    public static final int CMD_BRIGHT = 0x10;
    public static final int CMD_COLOR = 0x07;

    private BulbProtocol() {
    }

    public static byte[] power(boolean on) {
        return frame(CMD_POWER, new int[]{0x00, on ? 0x01 : 0x00, 0x00, 0x00});
    }

    public static byte[] brightness(int percent) {
        int v = clamp(percent, 0, 100);
        return frame(CMD_BRIGHT, new int[]{0x00, v, 0x00, 0x00});
    }

    public static byte[] colorTemp(int percent) {
        int v = clamp(percent, 0, 100);
        return frame(CMD_TEMP, new int[]{0x00, v, 0x00, 0x00});
    }

    /** RGB 模式：7 字节 55 AA 07 02 RR GG BB */
    public static byte[] rgb(int r, int g, int b) {
        return frame(CMD_COLOR, new int[]{0x02, clamp(r, 0, 255), clamp(g, 0, 255), clamp(b, 0, 255)});
    }

    /** RGBW 模式：7 字节 55 AA 07 03 RR GG BB WW （ww=0 表示纯 RGB） */
    public static byte[] rgbw(int r, int g, int b, int w) {
        return frame(CMD_COLOR, new int[]{0x03, clamp(r, 0, 255), clamp(g, 0, 255), clamp(b, 0, 255), clamp(w, 0, 255)});
    }

    /**
     * 通用帧：55 AA <cmd> <b0..b3>，总长 7 字节，不足补 0。
     */
    static byte[] frame(int cmd, int[] data) {
        byte[] out = new byte[7];
        out[0] = 0x55;
        out[1] = (byte) 0xAA;
        out[2] = (byte) (cmd & 0xFF);
        out[3] = (byte) (data.length > 0 ? data[0] & 0xFF : 0);
        out[4] = (byte) (data.length > 1 ? data[1] & 0xFF : 0);
        out[5] = (byte) (data.length > 2 ? data[2] & 0xFF : 0);
        out[6] = (byte) (data.length > 3 ? data[3] & 0xFF : 0);
        return out;
    }

    static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    public static String hex(byte[] bs) {
        if (bs == null) return "";
        StringBuilder sb = new StringBuilder(bs.length * 3);
        for (byte b : bs) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(String.format("%02X", b & 0xFF));
        }
        return sb.toString();
    }
}
