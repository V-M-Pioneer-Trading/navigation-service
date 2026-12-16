package de.vnm.navigation.service;

import de.vnm.navigation.client.AuthStatusClient;
import de.vnm.navigation.repository.UniverseStateRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Optional;

/**
 * Empties the stored universe data when the game was reset (meta#309). The signal is auth-service's
 * public status, polled at startup and every {@value #INTERVAL_MS} ms: it adds no game request, and
 * a restart compares with the date persisted in {@code universe_state}, so a reset that happened
 * while this service was down is seen and the same reset is never acted on twice.
 *
 * <p>Dates compare as instants and only move forward: an older date than the stored one keeps the
 * store. The drop of every table and the state write are one transaction, and the status call is
 * made before it opens (the pool has one connection). After a drop, the normal paths refill the
 * store: the next walk of a system reads it from the game again.
 */
@Service
public class UniverseResetWatcher {

    static final long INTERVAL_MS = 60_000;
    private static final Logger log = LoggerFactory.getLogger(UniverseResetWatcher.class);

    private final AuthStatusClient status;
    private final UniverseStateRepository state;
    private final TransactionTemplate transaction;
    private boolean failing;
    /** The older date last warned about, so a 60 s poll of one stale answer logs once. */
    private Instant warnedOlder;

    public UniverseResetWatcher(AuthStatusClient status, UniverseStateRepository state,
                                PlatformTransactionManager transactionManager) {
        this.status = status;
        this.state = state;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /** One poll. Never throws: a failure is one WARN per streak, then the next poll tries again. */
    @Scheduled(initialDelay = 0, fixedDelay = INTERVAL_MS)
    public void poll() {
        try {
            Optional<Instant> observed = status.resetDate();
            // An absent date (auth-service mid re-registration) says nothing: keep the store.
            observed.ifPresent(this::observe);
            if (failing) {
                log.info("auth-service status readable again");
                failing = false;
            }
        } catch (RuntimeException e) {
            if (!failing) {
                log.warn("Universe reset check failed, will retry every {} s: {}", INTERVAL_MS / 1000, e.getMessage());
                failing = true;
            }
        }
    }

    /** Applies one observed reset date; returns whether the store was emptied. */
    boolean observe(Instant observed) {
        Boolean dropped = transaction.execute(txn -> {
            Optional<Instant> stored = state.resetDate();
            boolean drop = stored.isPresent()
                    ? observed.isAfter(stored.get())
                    // First run with this feature: rows stored before it may be of an older universe.
                    : state.hasRowOlderThan(observed);
            if (stored.isPresent() && !drop) {
                if (observed.isBefore(stored.get()) && !observed.equals(warnedOlder)) {
                    warnedOlder = observed;
                    log.warn("auth-service reports reset date {}, older than the stored {}: keeping the stored universe data", observed, stored.get());
                }
                return false;
            }
            long generation = state.generation();
            if (drop) {
                state.dropUniverse();
                generation++;
            }
            state.save(observed, generation);
            return drop;
        });
        if (Boolean.TRUE.equals(dropped)) {
            log.info("Universe reset seen (reset date {}): dropped all stored universe data", observed);
        }
        return Boolean.TRUE.equals(dropped);
    }
}
