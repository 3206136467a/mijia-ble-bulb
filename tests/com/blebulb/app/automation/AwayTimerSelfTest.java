package com.blebulb.app.automation;

import java.util.ArrayList;
import java.util.List;

public final class AwayTimerSelfTest {
    private static final class Request {
        final boolean power;
        final int value;
        final String tag;
        Request(boolean power, int value, String tag) {
            this.power = power;
            this.value = value;
            this.tag = tag;
        }
    }

    private static final class FakeDriver implements AwayTimer.Driver {
        final List<Request> requests = new ArrayList<Request>();
        int confirmed = -1;
        int reconnects;
        boolean accept = true;
        @Override public boolean queue(boolean power, int value, String tag) {
            if (!accept) return false;
            requests.add(new Request(power, value, tag));
            return true;
        }
        @Override public void discard(String tag) { }
        @Override public void status(String message) { }
        @Override public void confirmed(int minutes) { confirmed = minutes; }
        @Override public void reconnect() { reconnects++; }
        Request last() { return requests.get(requests.size() - 1); }
        int size() { return requests.size(); }
    }

    public static void main(String[] args) {
        renewsOnlyAfterPowerReadback();
        offStateNeverTurnsBulbOn();
        explicitPowerOffClearsDeviceTimer();
        cancellationStopsRenewal();
        repeatedTimeoutRequestsReconnect();
        cancellationTimeoutAlsoRequestsReconnect();
        unsolicitedPowerOnDoesNotTriggerEarlyRenewal();
        unsolicitedPowerOnAfterStandbyTriggersRenewal();
        manualPowerOnSetsTimerAfterPowerReadback();
        System.out.println("AwayTimerSelfTest OK");
    }

    private static void renewsOnlyAfterPowerReadback() {
        FakeDriver d = new FakeDriver();
        AwayTimer t = new AwayTimer(d);
        t.configure(true, false, 3);
        t.connected(true);
        t.tick(0L);
        check(d.last().power && d.last().value == -1, "first operation must read power");
        t.dispatched(d.last().tag, 1L);
        t.power(1, 2L);
        check(!d.last().power && d.last().value == 3, "on bulb must receive timer SET");
        String stale = d.last().tag;
        t.dispatched("not-current", 10L);
        t.tick(601L);
        check(d.size() == 2, "timer GET must wait 600ms after accepted SET");
        t.dispatched(stale, 602L);
        t.tick(1202L);
        check(d.last().value == -1 && !d.last().power, "timer SET must be followed by timer GET");
        t.dispatched(d.last().tag, 1203L);
        t.timer(3, 1204L);
        check(d.confirmed == 3, "timer must be confirmed by device readback");
        int count = d.size();
        t.tick(30601L);
        check(d.size() == count, "renewal must not occur before 30 seconds from write dispatch");
        t.tick(30602L);
        check(d.last().power && d.last().value == -1, "renewal cycle must begin by reading power");
    }

    private static void offStateNeverTurnsBulbOn() {
        FakeDriver d = new FakeDriver();
        AwayTimer t = new AwayTimer(d);
        t.configure(true, false, 4);
        t.connected(true);
        t.tick(0L);
        t.dispatched(d.last().tag, 1L);
        t.power(0, 2L);
        check(d.size() == 1, "off bulb must not receive a power SET");
        t.tick(20002L);
        check(d.size() == 2 && d.last().power && d.last().value == -1,
                "off bulb should only be polled after idle interval");
    }

    private static void explicitPowerOffClearsDeviceTimer() {
        FakeDriver d = new FakeDriver();
        AwayTimer t = new AwayTimer(d);
        t.configure(true, false, 3);
        t.connected(true);
        check(t.requestPower(false, 0L), "manual off should be queued");
        check(d.last().power && d.last().value == 0, "manual off must set bulb power off");
        t.dispatched(d.last().tag, 1L);
        t.tick(601L);
        t.dispatched(d.last().tag, 602L);
        t.power(0, 603L);
        check(!d.last().power && d.last().value == 0, "confirmed power-off must clear timer");
        t.dispatched(d.last().tag, 604L);
        t.tick(1204L);
        t.dispatched(d.last().tag, 1205L);
        t.timer(3, 1206L);
        check(d.confirmed != 0, "stale positive timer readback must not undo manual power-off");
        t.tick(1806L);
        t.dispatched(d.last().tag, 1807L);
        t.timer(0, 1808L);
        check(d.confirmed == 0, "power-off timer clear must be read back");
    }

    private static void cancellationStopsRenewal() {
        FakeDriver d = new FakeDriver();
        AwayTimer t = new AwayTimer(d);
        t.configure(false, true, 3);
        t.connected(true);
        t.tick(0L);
        check(!d.last().power && d.last().value == 0, "cancel must set bulb timer to zero");
        t.dispatched(d.last().tag, 1L);
        t.tick(601L);
        t.dispatched(d.last().tag, 602L);
        t.timer(0, 603L);
        int count = d.size();
        t.tick(100000L);
        check(d.confirmed == 0 && d.size() == count, "confirmed cancellation must stop all further commands");
    }

    private static void repeatedTimeoutRequestsReconnect() {
        FakeDriver d = new FakeDriver();
        AwayTimer t = new AwayTimer(d);
        t.configure(true, false, 3);
        t.connected(true);
        t.tick(0L);
        t.tick(8000L);
        t.tick(18000L);
        t.tick(26000L);
        check(d.reconnects == 1, "two operation timeouts must request reconnect");
    }

    private static void cancellationTimeoutAlsoRequestsReconnect() {
        FakeDriver d = new FakeDriver();
        AwayTimer t = new AwayTimer(d);
        t.configure(false, true, 3);
        t.connected(true);
        t.tick(0L);
        t.tick(8000L);
        t.tick(18000L);
        t.tick(26000L);
        check(d.reconnects == 1, "two cancellation timeouts must request reconnect to recover stale BLE link");
    }

    private static void unsolicitedPowerOnDoesNotTriggerEarlyRenewal() {
        FakeDriver d = new FakeDriver();
        AwayTimer t = new AwayTimer(d);
        t.configure(true, false, 3);
        t.connected(true);
        t.tick(0L);
        t.dispatched(d.last().tag, 1L);
        t.power(1, 2L);
        t.dispatched(d.last().tag, 3L);
        t.tick(603L);
        t.dispatched(d.last().tag, 604L);
        t.timer(3, 605L);
        int count = d.size();
        // Unsolicited power=1 (e.g. manual refresh) while already on must not reset the 30s renewal schedule.
        t.power(1, 2000L);
        t.tick(5000L);
        check(d.size() == count, "steady power=1 notify must not cause premature renewal");
        t.tick(30003L);
        check(d.size() == count + 1 && d.last().power && d.last().value == -1,
                "renewal should still fire at 30s mark");
    }

    private static void unsolicitedPowerOnAfterStandbyTriggersRenewal() {
        FakeDriver d = new FakeDriver();
        AwayTimer t = new AwayTimer(d);
        t.configure(true, false, 3);
        t.connected(true);
        t.tick(0L);
        t.dispatched(d.last().tag, 1L);
        t.power(0, 2L);
        int count = d.size();
        // External turn-on while in standby must trigger immediate renewal on next tick.
        t.power(1, 5000L);
        t.tick(5001L);
        check(d.size() == count + 1 && d.last().power && d.last().value == -1,
                "transition from off to on must trigger immediate power readback and timer renewal");
    }

    private static void manualPowerOnSetsTimerAfterPowerReadback() {
        FakeDriver d = new FakeDriver();
        AwayTimer t = new AwayTimer(d);
        t.configure(true, false, 5);
        t.connected(true);
        check(t.requestPower(true, 0L), "manual power-on should be queued");
        check(d.last().power && d.last().value == 1, "manual power-on must set power=1");
        t.dispatched(d.last().tag, 1L);
        t.tick(601L);
        check(d.last().power && d.last().value == -1, "manual power-on must read back power");
        t.dispatched(d.last().tag, 602L);
        t.power(1, 603L);
        check(!d.last().power && d.last().value == 5, "confirmed power-on must write configured delay");
        t.dispatched(d.last().tag, 604L);
        t.tick(1204L);
        t.dispatched(d.last().tag, 1205L);
        t.timer(5, 1206L);
        check(d.confirmed == 5, "manual power-on timer must be confirmed by readback");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
