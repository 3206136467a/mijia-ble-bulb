package com.blebulb.app.automation;

/** Single-threaded; all times are elapsedRealtime milliseconds. The bulb owns the deadline. */
public final class AwayTimer {
    public static final long RENEW_MS = 30000L;
    private static final long IDLE_POLL_MS = 20000L;
    private static final long TIMEOUT_MS = 8000L;
    private static final long RETRY_MS = 10000L;
    private static final long READ_BACK_MS = 600L;

    public interface Driver {
        // Negative value = GET, zero or positive = SET. Accepted does not mean dispatched.
        boolean queue(boolean power, int value, String tag);
        void discard(String tag);
        void status(String message);
        void confirmed(int minutes);
        void reconnect();
    }

    private enum Phase { IDLE, SET_QUEUED, SET_SENT, GET_QUEUED, GET_SENT }
    private final Driver driver;
    private Phase phase = Phase.IDLE;
    private boolean enabled, cancelling, connected, powerOperation;
    private boolean clearTimerAfterPowerOff, timerAfterPowerOff;
    private int minutes = 3, expected, failures, sequence, lastPower = -1;
    private long due, started, written;
    private String tag;

    public AwayTimer(Driver driver) { this.driver = driver; }

    public void configure(boolean enable, boolean cancel, int delay) {
        delay = Math.max(2, Math.min(10, delay));
        boolean nextEnabled = enable && !cancel;
        if (enabled == nextEnabled && cancelling == cancel && minutes == delay) return;
        reset();
        clearTimerAfterPowerOff = false;
        timerAfterPowerOff = false;
        enabled = nextEnabled;
        cancelling = cancel;
        minutes = delay;
    }

    public void connected(boolean ready) {
        reset();
        connected = ready;
    }

    private void reset() {
        clearOperation();
        failures = 0;
        due = 0;
        lastPower = -1;
    }

    private void clearOperation() {
        if (tag != null) driver.discard(tag);
        tag = null;
        phase = Phase.IDLE;
    }

    /** User power taps are explicit; reconnects and polling never issue a power SET. */
    public boolean requestPower(boolean on, long now) {
        if (!connected || !enabled || cancelling) return false;
        clearOperation();
        clearTimerAfterPowerOff = !on;
        timerAfterPowerOff = false;
        driver.status(on ? "正在开灯，等待开关和倒计时回读" : "正在关灯并取消灯泡倒计时");
        return begin(true, on ? 1 : 0, now);
    }

    public void tick(long now) {
        if (!connected || (!enabled && !cancelling)) return;
        if (phase != Phase.IDLE) {
            if (now - started >= TIMEOUT_MS) fail(now);
            else if (phase == Phase.SET_SENT && now - written >= READ_BACK_MS) queue(-1, now);
            return;
        }
        if (now < due) return;
        if (cancelling) begin(false, 0, now);
        else begin(true, -1, now);
    }

    private boolean begin(boolean power, int value, long now) {
        powerOperation = power;
        expected = value;
        started = now;
        written = 0;
        return queue(value, now);
    }

    private boolean queue(int value, long now) {
        phase = value < 0 ? Phase.GET_QUEUED : Phase.SET_QUEUED;
        tag = "away:" + (++sequence);
        if (driver.queue(powerOperation, value, tag)) return true;
        fail(now);
        return false;
    }

    /** Only an accepted GATT dispatch opens the notification acceptance window. */
    public void dispatched(String actual, long now) {
        if (tag == null || !tag.equals(actual) || now - started >= TIMEOUT_MS) return;
        if (phase == Phase.SET_QUEUED) {
            phase = Phase.SET_SENT;
            written = now;
        } else if (phase == Phase.GET_QUEUED) {
            phase = Phase.GET_SENT;
        }
    }

    public void power(int value, long now) {
        if (!connected || (value != 0 && value != 1)) return;
        if (phase == Phase.IDLE) {
            int prev = lastPower;
            lastPower = value;
            if (enabled && !cancelling && value == 1) {
                if (prev != 1) due = Math.min(due, now);
            } else if (value == 0 && !cancelling) {
                standby(now);
            }
            return;
        }
        if (!powerOperation || phase != Phase.GET_SENT || now - started >= TIMEOUT_MS) return;
        if (expected >= 0 && value != expected) return;
        clearOperation();
        lastPower = value;
        if (value == 1 && enabled && !cancelling) {
            clearTimerAfterPowerOff = false;
            timerAfterPowerOff = false;
            driver.status("灯已开，正在设置并核对关灯倒计时");
            begin(false, minutes, now);
        } else if (value == 0 && clearTimerAfterPowerOff) {
            timerAfterPowerOff = true;
            driver.status("灯已关，正在确认取消倒计时");
            begin(false, 0, now);
        } else {
            standby(now);
        }
    }

    private void standby(long now) {
        clearOperation();
        failures = 0;
        due = now + IDLE_POLL_MS;
        driver.status("灯已关闭，监测待机（不会自动开灯）");
    }

    public void timer(int value, long now) {
        if (!connected || powerOperation || phase != Phase.GET_SENT || now - started >= TIMEOUT_MS
                || value != expected) return;
        if (timerAfterPowerOff) {
            if (value != 0) return;
        } else if (value == 0 ? !(cancelling || clearTimerAfterPowerOff) : !enabled || cancelling) return;
        clearOperation();
        failures = 0;
        due = value > 0 ? written + RENEW_MS : now + IDLE_POLL_MS;
        if (cancelling && value == 0) cancelling = false;
        if (clearTimerAfterPowerOff && value == 0) clearTimerAfterPowerOff = false;
        timerAfterPowerOff = false;
        driver.confirmed(value);
    }

    private void fail(long now) {
        clearOperation();
        due = now + RETRY_MS;
        driver.status(cancelling ? "取消未确认，仍可能按原倒计时关灯；将重试"
                : "续期未确认，灯泡可能按原倒计时关闭；将重试");
        if (++failures >= 2) {
            failures = 0;
            driver.reconnect();
        }
    }
}
