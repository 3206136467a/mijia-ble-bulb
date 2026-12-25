package com.blebulb.app.automation;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Automation is bound to an explicit bulb, not a mutable device-list index. */
public final class AwaySettings {
    private AwaySettings() { }
    public static final String OWNER_NONE = "NONE";
    public static final String OWNER_ACTIVITY = "ACTIVITY";
    public static final String OWNER_SERVICE = "SERVICE";
    public static final String OWNER_PENDING = "PENDING";
    private static final StringBuilder LOG_BUF = new StringBuilder();
    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("blebulb_session", Context.MODE_PRIVATE);
    }
    public static boolean enabled(Context c) { return prefs(c).getBoolean("awayEnabled", false); }
    public static boolean cancelling(Context c) { return prefs(c).getBoolean("awayCancelPending", false); }
    public static boolean hasWork(Context c) { return enabled(c) || cancelling(c); }
    public static String mac(Context c) { return prefs(c).getString("awayMac", ""); }
    public static String key(Context c) { return prefs(c).getString("awayLtmk", ""); }
    public static int minutes(Context c) { return Math.max(2, Math.min(10, prefs(c).getInt("awayMinutes", 3))); }
    public static boolean matches(Context c, String address) {
        return address != null && !address.isEmpty() && address.equalsIgnoreCase(mac(c));
    }
    public static void enable(Context c, String address, String ltmk, int minutes) {
        if (address == null || !address.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")
                || ltmk == null || !ltmk.matches("(?i)[0-9a-f]{64}")) {
            throw new IllegalArgumentException("灯泡资料不完整");
        }
        prefs(c).edit().putString("awayMac", address).putString("awayLtmk", ltmk)
                .putInt("awayMinutes", Math.max(2, Math.min(10, minutes)))
                .putBoolean("awayEnabled", true).putBoolean("awayCancelPending", false)
                .putLong("awayConfirmedAt", 0L)
                .putString("awayStatus", "等待灯泡倒计时回读确认").apply();
    }
    public static void disable(Context c) {
        prefs(c).edit().putBoolean("awayEnabled", false).putBoolean("awayCancelPending", true)
                .putInt("awayOpGen", prefs(c).getInt("awayOpGen", 0) + 1)
                .putString("awayStatus", "正在取消；未确认前倒计时可能仍有效").apply();
    }
    public static int opGeneration(Context c) { return prefs(c).getInt("awayOpGen", 0); }
    public static int handoffSeq(Context c) { return prefs(c).getInt("awayHandoffSeq", 0); }
    public static int nextHandoffSeq(Context c) {
        int next = prefs(c).getInt("awayHandoffSeq", 0) + 1;
        prefs(c).edit().putInt("awayHandoffSeq", next).apply();
        return next;
    }
    public static void cancelled(Context c) {
        prefs(c).edit().putBoolean("awayEnabled", false).putBoolean("awayCancelPending", false)
                .remove("awayLtmk").putString("awayStatus", "已关闭，灯泡倒计时已确认取消").apply();
    }
    public static void status(Context c, String text) { prefs(c).edit().putString("awayStatus", text).apply(); }
    public static String status(Context c) { return prefs(c).getString("awayStatus", "未开启"); }
    public static void confirmed(Context c) { prefs(c).edit().putLong("awayConfirmedAt", System.currentTimeMillis()).apply(); }
    public static long confirmedAt(Context c) { return prefs(c).getLong("awayConfirmedAt", 0L); }
    public static void markCancelled(Context c) { prefs(c).edit().putLong("awayConfirmedAt", System.currentTimeMillis()).apply(); }
    public static void resumeAfterHandoff(Context c) {
        prefs(c).edit().putBoolean("awayCancelPending", false)
                .putString("awayStatus", "前台已接管；正在恢复设备倒计时续期").apply();
    }
    public static String owner(Context c) { return prefs(c).getString("awayGattOwner", OWNER_NONE); }
    public static void owner(Context c, String value) { prefs(c).edit().putString("awayGattOwner", value).apply(); }
    public static void clear(Context c, String text) {
        prefs(c).edit().putBoolean("awayEnabled", false).putBoolean("awayCancelPending", false)
                .putLong("awayConfirmedAt", 0L)
                .remove("awayLtmk").putString("awayStatus", text).apply();
    }
    public static void log(String line) {
        if (line == null || line.isEmpty()) return;
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        synchronized (LOG_BUF) {
            LOG_BUF.append(ts).append(' ').append(line).append('\n');
            if (LOG_BUF.length() > 4000) {
                LOG_BUF.delete(0, LOG_BUF.length() - 4000);
            }
        }
    }
    public static String dumpLogs() {
        synchronized (LOG_BUF) {
            return LOG_BUF.toString();
        }
    }
}
