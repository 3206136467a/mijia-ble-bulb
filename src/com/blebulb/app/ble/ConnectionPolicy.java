package com.blebulb.app.ble;

/**
 * 连接阶梯：把一次「连不上」拆成两次有界尝试，并把总耗时钉在原来单次的 18s 预算内。
 *
 *   第 1 次  CONNECT_DIRECT   直连（快路径，3.5s 内没连上就算失败）
 *   失败后    SCAN_TARGETED    定向单 MAC 扫描（1.2s，刷新系统 BLE 设备缓存，命中即停）
 *   第 2 次  CONNECT_REFRESH  带 GATT 服务缓存刷新重连（7s）
 *   再失败    GIVE_UP          与改造前一样，交给上层走断开/重连 UI
 *
 * 扫描没命中也会走第 2 次尝试：扫描本身已经刷新了协议栈的设备缓存，
 * 真正带来差异的是第 2 次的 GATT service cache 刷新。
 *
 * 纯 Java 状态机，不引用任何 Android 类型，便于在 JVM 上直接自测。
 */
public final class ConnectionPolicy {

    public static final int ATTEMPT_FAST = 1;
    public static final int ATTEMPT_RECOVER = 2;

    /** 直连快路径预算。 */
    public static final long FAST_TIMEOUT_MS = 3500L;
    /** 定向扫描预算。 */
    public static final long SCAN_TIMEOUT_MS = 1200L;
    /** 带缓存刷新的重连预算。 */
    public static final long RECOVER_TIMEOUT_MS = 7000L;
    /** 整条阶梯的最坏耗时，与改造前的单次超时保持一致。 */
    public static final long TOTAL_BUDGET_MS = FAST_TIMEOUT_MS + SCAN_TIMEOUT_MS + RECOVER_TIMEOUT_MS;

    /** 上层需要执行的动作。 */
    public enum Action {
        /** 直连。 */
        CONNECT_DIRECT,
        /** 定向扫描目标 MAC。 */
        SCAN_TARGETED,
        /** 带 GATT 缓存刷新重连。 */
        CONNECT_REFRESH,
        /** 放弃本次连接，回到原有的断开处理。 */
        GIVE_UP,
        /** 阶梯已结束或未启动，无需动作。 */
        NONE
    }

    private boolean active = false;
    private int attempt = 0;
    private String mac = "";

    /**
     * 开始一条阶梯。MAC 非法时直接置为失败，由调用方按原逻辑报错。
     *
     * @return 第一步要执行的动作
     */
    public Action start(String targetMac) {
        mac = targetMac == null ? "" : targetMac.trim();
        if (!isMac(mac)) {
            active = false;
            attempt = 0;
            mac = "";
            return Action.GIVE_UP;
        }
        active = true;
        attempt = ATTEMPT_FAST;
        return Action.CONNECT_DIRECT;
    }

    public boolean isActive() {
        return active;
    }

    public int attempt() {
        return attempt;
    }

    public String mac() {
        return mac;
    }

    /** 当前这一次尝试的超时预算。 */
    public long attemptTimeoutMs() {
        return attempt == ATTEMPT_RECOVER ? RECOVER_TIMEOUT_MS : FAST_TIMEOUT_MS;
    }

    /** 连接成功：清空阶梯，后续超时不再生效。 */
    public void onConnected() {
        active = false;
        attempt = 0;
    }

    /**
     * 当前这次尝试失败（超时或 GATT 主动断开）。
     *
     * @return 下一步动作：第 1 次失败转定向扫描，第 2 次失败放弃
     */
    public Action onAttemptFailed() {
        if (!active) return Action.NONE;
        if (attempt == ATTEMPT_FAST) {
            attempt = ATTEMPT_RECOVER;
            return Action.SCAN_TARGETED;
        }
        active = false;
        attempt = 0;
        return Action.GIVE_UP;
    }

    /** 定向扫描命中（仍按第 2 次尝试重连）。 */
    public Action onScanFound() {
        return scanOutcome();
    }

    /** 定向扫描未命中或扫描不可用（无权限/蓝牙关闭），仍然尝试一次刷新重连。 */
    public Action onScanMissed() {
        return scanOutcome();
    }

    private Action scanOutcome() {
        if (!active || attempt != ATTEMPT_RECOVER) return Action.NONE;
        return Action.CONNECT_REFRESH;
    }

    /** 主动中止（用户关页面、切换设备等）。 */
    public void cancel() {
        active = false;
        attempt = 0;
    }

    private static boolean isMac(String value) {
        if (value == null || value.length() != 17) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (i % 3 == 2) {
                if (c != ':') return false;
            } else if (Character.digit(c, 16) < 0) {
                return false;
            }
        }
        return true;
    }
}
