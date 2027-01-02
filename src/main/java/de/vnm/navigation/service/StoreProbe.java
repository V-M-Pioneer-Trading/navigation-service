package de.vnm.navigation.service;

import de.vnm.navigation.repository.SqliteCopy;
import de.vnm.navigation.repository.Store;
import de.vnm.navigation.repository.UniverseStateRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Service;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Makes the store ready at startup (collections, the one-off copy), and keeps knowing whether it
 * answers, so health never has to ask. The first attempt runs during startup, after the port is
 * open: health answers meanwhile, API routes are 503. A failed one is repeated every
 * {@value #INTERVAL_SECONDS} s; the service starts and stays up either way. "Down" until ready.
 */
@Service
public class StoreProbe implements ApplicationRunner {

    private static final long INTERVAL_SECONDS = 10;
    private static final Logger log = LoggerFactory.getLogger(StoreProbe.class);

    private final Store store;
    private final SqliteCopy copy;
    private final UniverseStateRepository repository;
    private final UniverseResetWatcher watcher;
    private final boolean resetWatch;
    private ScheduledExecutorService timer;
    private volatile boolean up;
    private boolean failing;

    public StoreProbe(Store store, SqliteCopy copy, UniverseStateRepository repository, UniverseResetWatcher watcher,
                      @Value("${navigation.reset-watch.enabled:true}") boolean resetWatch) {
        this.store = store;
        this.copy = copy;
        this.repository = repository;
        this.watcher = watcher;
        this.resetWatch = resetWatch;
    }

    public boolean up() {
        return up;
    }

    @Override
    public void run(ApplicationArguments args) {
        check();
        timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "store-probe");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(this::check, INTERVAL_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    /** One attempt or probe. Never throws: a failure is one WARN per streak. */
    synchronized void check() {
        try {
            if (store.ready()) {
                repository.resetDate();
            } else {
                copy.prepare();
                store.open();
                if (resetWatch) {
                    watcher.poll();   // the poll at startup found the store not ready
                }
            }
            if (!up) {
                log.info("Store reachable");
            }
            up = true;
            failing = false;
        } catch (RuntimeException e) {
            up = false;
            if (!failing) {
                log.warn("Store unavailable, will retry every {} s: {}", INTERVAL_SECONDS, reasons(e));
                failing = true;
            }
        }
    }

    /**
     * The message and those of its causes: for a failed sign-in the driver puts the server's
     * reason in the cause only. The driver hides passwords in its messages.
     */
    private static String reasons(Throwable failure) {
        StringBuilder reasons = new StringBuilder(String.valueOf(failure.getMessage()));
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            reasons.append("; caused by: ").append(cause.getMessage());
        }
        return reasons.toString();
    }
}
