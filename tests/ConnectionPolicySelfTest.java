import com.blebulb.app.ble.ConnectionPolicy;

/**
 * ConnectionPolicy 的 JVM 自测：不依赖 Android，直接验证连接阶梯的状态迁移与预算。
 * 运行：javac --release 8 -d <out> src/com/blebulb/app/ble/ConnectionPolicy.java tests/ConnectionPolicySelfTest.java
 *       java -cp <out> ConnectionPolicySelfTest
 */
public final class ConnectionPolicySelfTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        fastAttemptThenScan();
        scanHitThenRefresh();
        scanMissStillRefresh();
        recoverFailureGivesUp();
        invalidMacGivesUp();
        connectedStopsLadder();
        cancelStopsLadder();
        budgetMatchesLegacyTimeout();

        System.out.println("PASS=" + pass + " FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }

    private static void fastAttemptThenScan() {
        ConnectionPolicy p = new ConnectionPolicy();
        check("start->direct", ConnectionPolicy.Action.CONNECT_DIRECT, p.start("AA:BB:CC:DD:EE:FF"));
        check("attempt=1", 1, p.attempt());
        check("fast timeout", ConnectionPolicy.FAST_TIMEOUT_MS, p.attemptTimeoutMs());
        check("first fail->scan", ConnectionPolicy.Action.SCAN_TARGETED, p.onAttemptFailed());
        check("attempt=2", 2, p.attempt());
        check("recover timeout", ConnectionPolicy.RECOVER_TIMEOUT_MS, p.attemptTimeoutMs());
    }

    private static void scanHitThenRefresh() {
        ConnectionPolicy p = new ConnectionPolicy();
        p.start("AA:BB:CC:DD:EE:FF");
        p.onAttemptFailed();
        check("scan hit->refresh", ConnectionPolicy.Action.CONNECT_REFRESH, p.onScanFound());
        check("still active", true, p.isActive());
    }

    private static void scanMissStillRefresh() {
        ConnectionPolicy p = new ConnectionPolicy();
        p.start("AA:BB:CC:DD:EE:FF");
        p.onAttemptFailed();
        check("scan miss->refresh", ConnectionPolicy.Action.CONNECT_REFRESH, p.onScanMissed());
    }

    private static void recoverFailureGivesUp() {
        ConnectionPolicy p = new ConnectionPolicy();
        p.start("AA:BB:CC:DD:EE:FF");
        p.onAttemptFailed();
        p.onScanMissed();
        check("second fail->give up", ConnectionPolicy.Action.GIVE_UP, p.onAttemptFailed());
        check("inactive after give up", false, p.isActive());
        check("fail after give up is noop", ConnectionPolicy.Action.NONE, p.onAttemptFailed());
    }

    private static void invalidMacGivesUp() {
        ConnectionPolicy p = new ConnectionPolicy();
        check("null mac", ConnectionPolicy.Action.GIVE_UP, p.start(null));
        check("null mac inactive", false, p.isActive());
        check("short mac", ConnectionPolicy.Action.GIVE_UP, p.start("AA:BB:CC"));
        check("non-hex mac", ConnectionPolicy.Action.GIVE_UP, p.start("ZZ:BB:CC:DD:EE:FF"));
        check("illegal after start", ConnectionPolicy.Action.NONE, p.onAttemptFailed());
    }

    private static void connectedStopsLadder() {
        ConnectionPolicy p = new ConnectionPolicy();
        p.start("aa:bb:cc:dd:ee:ff");
        p.onConnected();
        check("connected inactive", false, p.isActive());
        check("connected then fail noop", ConnectionPolicy.Action.NONE, p.onAttemptFailed());
        check("mac normalized upper", "aa:bb:cc:dd:ee:ff", p.mac());
    }

    private static void cancelStopsLadder() {
        ConnectionPolicy p = new ConnectionPolicy();
        p.start("AA:BB:CC:DD:EE:FF");
        p.onAttemptFailed();
        p.cancel();
        check("cancel inactive", false, p.isActive());
        check("cancel then scan found noop", ConnectionPolicy.Action.NONE, p.onScanFound());
    }

    private static void budgetMatchesLegacyTimeout() {
        check("total budget == 3.5s+1.2s+7s", 11700L, ConnectionPolicy.TOTAL_BUDGET_MS);
    }

    private static void check(String name, Object expected, Object actual) {
        boolean ok;
        if (expected instanceof Long && actual instanceof Long) {
            ok = ((Long) expected).longValue() == ((Long) actual).longValue();
        } else {
            ok = expected == null ? actual == null : expected.equals(actual);
        }
        if (ok) {
            pass++;
            System.out.println("ok   " + name);
        } else {
            fail++;
            System.out.println("FAIL " + name + " expected=" + expected + " actual=" + actual);
        }
    }
}
