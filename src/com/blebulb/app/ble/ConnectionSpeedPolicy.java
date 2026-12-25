package com.blebulb.app.ble;

/**
 * 连接后的提速参数：握手就绪后更早发起状态读取，命令队列与 GATT 写间隙收窄。
 * 纯 Java，不引用 Android 类型，便于 JVM 自测。
 */
public final class ConnectionSpeedPolicy {
    /** 蓝牙直连就绪后多久开始拉取 YGLC 全量状态（原来是等服务端推送与其它回调）。 */
    public static final long YGLC_QUERY_DELAY_MS = 0L;
    /** YGLC 同 key 合并 / 连续写入间隙（原 400ms）。 */
    public static final long BLE_CMD_GAP_MS = 160L;
    /** 0x50 mesh-login step3 之后允许重发 FlowPacket 的等待（原 300ms）。 */
    public static final long LOGIN_FLOW_RETRY_MS = 160L;
    /** FlowPacket ACK 重试间隔（原 900ms）。 */
    public static final long FLOW_ACK_RETRY_MS = 520L;
    /** MTU 协商看门狗（原 1200ms）：未收到 onMtuChanged 就继续握手，避免白等。 */
    public static final long MTU_WATCHDOG_MS = 650L;
    /** FE95 GATT 队列里两帧之间的最小间隔（原 12ms）。 */
    public static final long OP_GAP_MS = 8L;

    private ConnectionSpeedPolicy() {}
}
