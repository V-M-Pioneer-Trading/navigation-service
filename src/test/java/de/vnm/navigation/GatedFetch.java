package de.vnm.navigation;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * A blockable upstream fetch for coalescing tests: {@link #hold} parks inside the stubbed
 * client call until {@link #release}, {@link #follower} submits a caller and records its
 * thread so {@link #awaitFollowers} can see it parked in {@code SingleFlight.run}.
 */
public final class GatedFetch implements AutoCloseable {

    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger started = new AtomicInteger();
    private final List<Thread> followers = new CopyOnWriteArrayList<>();
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r);
        t.setDaemon(true);
        return t;
    });

    /** Body of a stubbed upstream call that must stay in flight until released. */
    public <T> T hold(Supplier<T> result) {
        started.incrementAndGet();
        try {
            if (!release.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("gate never released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return result.get();
    }

    public <T> Future<T> leader(Callable<T> call) throws TimeoutException {
        Future<T> f = pool.submit(call);
        ConcurrencyGates.awaitCalls(started, 1);
        return f;
    }

    public <T> Future<T> follower(Callable<T> call) {
        return pool.submit(() -> {
            followers.add(Thread.currentThread());
            return call.call();
        });
    }

    public void awaitFollowers(int count) throws TimeoutException {
        ConcurrencyGates.awaitParkedInRun(count, followers);
    }

    public void release() {
        release.countDown();
    }

    @Override
    public void close() {
        release.countDown();
        pool.shutdownNow();
    }
}
