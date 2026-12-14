package de.vnm.navigation.service;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Coalesces concurrent live fetches for one key into a single upstream call.
 *
 * <p>The first caller for a key (the leader) runs {@code fetch} on its own thread; callers
 * arriving while it is in flight (followers) wait for that result instead of calling
 * upstream again. The entry is removed before the result is published, so a caller arriving
 * after completion starts a new flight. A failure is rethrown, as the same instance, to the
 * leader and every follower, and leaves nothing behind.
 *
 * <p>Never call {@link #run} inside a transaction: the Hikari pool has one connection, and a
 * follower holding it while it waits would starve the leader's upsert.
 */
final class SingleFlight<T> {

    private final ConcurrentHashMap<String, CompletableFuture<T>> calls = new ConcurrentHashMap<>();

    // shortcut: followers wait without a timeout; SpaceTradersClient sets no read timeout, so a
    // half-open gateway connection would wedge this key until restart (follow-up V-M-Pioneer-Trading/meta#275).
    T run(String key, Supplier<T> fetch) {
        CompletableFuture<T> mine = new CompletableFuture<>();
        CompletableFuture<T> existing = calls.putIfAbsent(key, mine);
        if (existing != null) {
            try {
                return existing.join();
            } catch (CompletionException e) {
                throw sneaky(e.getCause());
            }
        }
        try {
            T result = fetch.get();
            calls.remove(key, mine);
            mine.complete(result);
            return result;
        } catch (Throwable t) {
            calls.remove(key, mine);
            mine.completeExceptionally(t);
            throw sneaky(t);
        }
    }

    /**
     * Waits for the entry that is live for {@code key} right now and ignores how it ended;
     * returns at once when there is none. Never registers an entry, never runs a fetch.
     */
    void awaitLive(String key) {
        CompletableFuture<T> live = calls.get(key);
        if (live == null) {
            return;
        }
        try {
            live.join();
        } catch (CompletionException ignored) {
            // the caller only wants the walk to be over; its outcome is its own callers' business
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E sneaky(Throwable t) throws E {
        throw (E) t;
    }
}
