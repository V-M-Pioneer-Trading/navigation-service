package de.vnm.navigation.repository;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.springframework.stereotype.Repository;

import java.time.Instant;

/**
 * Records which systems have had a <em>complete</em> waypoint walk cached: {@code walkedAt} on the
 * system's document.
 *
 * <p>The {@code waypoints} collection cannot answer this on its own: a document exists there for
 * any waypoint ever fetched individually, so "the system has waypoints" and "the system is fully
 * cached" are different questions. Only the second one may satisfy a listing request.
 */
@Repository
public class SystemCacheRepository {

    static final String WALKED_AT = "walkedAt";

    private final Store store;

    public SystemCacheRepository(Store store) {
        this.store = store;
    }

    /** Whether a full listing for this system has been fetched and cached. */
    public boolean isComplete(String systemSymbol) {
        return store.findOne(Store.SYSTEMS,
                Filters.and(Filters.eq(systemSymbol), Filters.exists(WALKED_AT))) != null;
    }

    /** Mark a system as fully cached as of now. */
    public void markComplete(String systemSymbol) {
        store.upsert(Store.SYSTEMS, systemSymbol, Updates.set(WALKED_AT, Instant.now().toString()));
    }
}
