package de.vnm.navigation;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Deterministic gates for single-flight tests: bounded polling on observable state, never a
 * sleep that decides an outcome.
 */
public final class ConcurrencyGates {

    private ConcurrencyGates() {}

    public static void awaitCalls(AtomicInteger calls, int expected) throws TimeoutException {
        poll(() -> calls.get() >= expected, "fetch calls reached " + expected);
    }

    /** Every follower thread is WAITING with a SingleFlight.run or awaitLive frame: it lost the election. */
    public static void awaitParkedInRun(int count, List<Thread> threads) throws TimeoutException {
        poll(() -> threads.size() == count && threads.stream().allMatch(ConcurrencyGates::parkedInRun),
                count + " followers parked in SingleFlight.run/awaitLive");
    }

    private static boolean parkedInRun(Thread t) {
        if (t.getState() != Thread.State.WAITING) {
            return false;
        }
        for (StackTraceElement e : t.getStackTrace()) {
            if (e.getClassName().equals("de.vnm.navigation.service.SingleFlight")
                    && (e.getMethodName().equals("run") || e.getMethodName().equals("awaitLive"))) {
                return true;
            }
        }
        return false;
    }

    public static void poll(BooleanSupplier condition, String what) throws TimeoutException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new TimeoutException("never saw: " + what);
            }
            Thread.onSpinWait();
            Thread.yield();
        }
    }
}
