package de.vnm.navigation.service;

import de.vnm.navigation.exception.ApiException;
import static de.vnm.navigation.ConcurrencyGates.awaitCalls;
import static de.vnm.navigation.ConcurrencyGates.awaitParkedInRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Deterministic: a follower is "joined" only when its thread is WAITING inside
 * {@code SingleFlight.run}; no sleeps decide an outcome, every wait is bounded.
 */
@Timeout(20)
class SingleFlightTest {

    private final SingleFlight<String> flight = new SingleFlight<>();

    @Test
    void sequentialCalls_eachRunTheirOwnFetch() {
        AtomicInteger calls = new AtomicInteger();

        assertThat(flight.run("k", () -> "v" + calls.incrementAndGet())).isEqualTo("v1");
        assertThat(flight.run("k", () -> "v" + calls.incrementAndGet())).isEqualTo("v2");
    }

    @Test
    void concurrentCallsSameKey_shareOneFetch() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newCachedThreadPool(r -> daemon(r));
        try {
            Future<String> leader = pool.submit(() -> flight.run("k", () -> {
                calls.incrementAndGet();
                await(release);
                return "shared";
            }));
            awaitCalls(calls, 1);
            List<Thread> followerThreads = new java.util.concurrent.CopyOnWriteArrayList<>();
            List<Future<String>> followers = new java.util.concurrent.CopyOnWriteArrayList<>();
            for (int i = 0; i < 3; i++) {
                followers.add(pool.submit(() -> {
                    followerThreads.add(Thread.currentThread());
                    return flight.run("k", () -> {
                        calls.incrementAndGet();
                        return "second fetch";
                    });
                }));
            }
            awaitParkedInRun(followers.size(), followerThreads);
            release.countDown();

            assertThat(leader.get(10, TimeUnit.SECONDS)).isEqualTo("shared");
            for (Future<String> f : followers) {
                assertThat(f.get(10, TimeUnit.SECONDS)).isEqualTo("shared");
            }
            assertThat(calls).hasValue(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void differentKeys_doNotCoalesce() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ExecutorService pool = Executors.newCachedThreadPool(r -> daemon(r));
        try {
            Future<String> a = pool.submit(() -> flight.run("a", () -> {
                calls.incrementAndGet();
                await(release);
                return "A";
            }));
            awaitCalls(calls, 1);
            // "b" completes while "a" is still in flight: it is its own flight.
            assertThat(flight.run("b", () -> "B")).isEqualTo("B");
            release.countDown();
            assertThat(a.get(10, TimeUnit.SECONDS)).isEqualTo("A");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void failure_reachesEveryFollowerAsTheSameInstance_andClearsTheKey() throws Exception {
        ApiException boom = new ApiException(HttpStatus.TOO_MANY_REQUESTS, "slow down");
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newCachedThreadPool(r -> daemon(r));
        try {
            Future<String> leader = pool.submit(() -> flight.run("k", () -> {
                calls.incrementAndGet();
                await(release);
                throw boom;
            }));
            awaitCalls(calls, 1);
            List<Thread> followerThreads = new java.util.concurrent.CopyOnWriteArrayList<>();
            Future<String> follower = pool.submit(() -> {
                followerThreads.add(Thread.currentThread());
                return flight.run("k", () -> "unused");
            });
            awaitParkedInRun(1, followerThreads);
            release.countDown();

            assertThatThrownBy(() -> leader.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).cause().isSameAs(boom);
            assertThatThrownBy(() -> follower.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).cause().isSameAs(boom);

            // The failed flight left nothing behind: the next call fetches afresh.
            assertThat(flight.run("k", () -> "recovered")).isEqualTo("recovered");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void awaitLive_returnsAtOnceWhenNothingIsInFlight_andRegistersNothing() {
        flight.awaitLive("k");

        // no entry was registered: the next run is a leader of its own
        assertThat(flight.run("k", () -> "own")).isEqualTo("own");
    }

    @Test
    void awaitLive_waitsForTheLiveEntry_runsNoFetchOfItsOwn_andLeavesNothingBehind() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newCachedThreadPool(r -> daemon(r));
        try {
            Future<String> leader = pool.submit(() -> flight.run("k", () -> {
                calls.incrementAndGet();
                await(release);
                return "walk";
            }));
            awaitCalls(calls, 1);
            List<Thread> waiters = new java.util.concurrent.CopyOnWriteArrayList<>();
            Future<?> waiter = pool.submit(() -> {
                waiters.add(Thread.currentThread());
                flight.awaitLive("k");
                return null;
            });
            awaitParkedInRun(1, waiters);
            assertThat(waiter.isDone()).isFalse();
            release.countDown();

            waiter.get(10, TimeUnit.SECONDS);
            assertThat(leader.get(10, TimeUnit.SECONDS)).isEqualTo("walk");
            assertThat(calls).hasValue(1);
            assertThat(flight.run("k", () -> "fresh")).isEqualTo("fresh");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void awaitLive_ignoresHowTheLiveEntryEnded() throws Exception {
        ApiException boom = new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "down");
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newCachedThreadPool(r -> daemon(r));
        try {
            Future<String> leader = pool.submit(() -> flight.run("k", () -> {
                calls.incrementAndGet();
                await(release);
                throw boom;
            }));
            awaitCalls(calls, 1);
            List<Thread> waiters = new java.util.concurrent.CopyOnWriteArrayList<>();
            Future<?> waiter = pool.submit(() -> {
                waiters.add(Thread.currentThread());
                flight.awaitLive("k");
                return null;
            });
            awaitParkedInRun(1, waiters);
            release.countDown();

            waiter.get(10, TimeUnit.SECONDS);   // returns normally, the failure is the leader's
            assertThatThrownBy(() -> leader.get(10, TimeUnit.SECONDS)).cause().isSameAs(boom);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void error_isRethrownAndClearsTheKey() {
        AssertionError err = new AssertionError("fatal");

        assertThatThrownBy(() -> flight.run("k", () -> {
            throw err;
        })).isSameAs(err);

        assertThat(flight.run("k", () -> "after")).isEqualTo("after");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static Thread daemon(Runnable r) {
        Thread t = new Thread(r);
        t.setDaemon(true);
        return t;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch never released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

}
