package de.vnm.navigation.repository;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import org.bson.Document;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;

/**
 * The one document of {@code universe_state} (which reset the stored universe data belongs to) and
 * the emptying of every collection holding it (meta#309).
 *
 * <p>The caller runs {@link #dropUniverse()} and {@link #save} in one {@link Store#write}, so the
 * drop and the state write commit together.
 */
@Repository
public class UniverseStateRepository {

    static final String ID = "universe";

    /** Every collection of universe data. */
    private static final List<String> COLLECTIONS =
            List.of(Store.WAYPOINTS, Store.SHIPYARDS, Store.SYSTEMS, Store.CONSTRUCTION_SITES);
    /** The fields that say when something was read. */
    private static final List<String> TIMESTAMPS =
            List.of("fetchedAt", SystemRepository.RECORDED_AT, SystemCacheRepository.WALKED_AT);

    private final Store store;

    public UniverseStateRepository(Store store) {
        this.store = store;
    }

    /** The reset date the store was last emptied for, or empty when no reset was seen yet. */
    public Optional<Instant> resetDate() {
        return state().map(d -> Instant.parse(d.getString("resetDate")));
    }

    /** How many drops this database has had; 0 before the first. */
    public long generation() {
        return state().map(d -> d.getLong("generation")).orElse(0L);
    }

    public void save(Instant resetDate, long generation) {
        store.replace(Store.UNIVERSE_STATE, document(resetDate.toString(), generation));
    }

    /** Whether anything stored was read before {@code instant}; an unreadable time counts as older. */
    public boolean hasRowOlderThan(Instant instant) {
        return COLLECTIONS.stream().anyMatch(collection ->
                store.find(collection, new Document(), null, Projections.include(TIMESTAMPS)).stream()
                        .anyMatch(d -> TIMESTAMPS.stream().filter(d::containsKey)
                                .anyMatch(field -> readsBefore(d.getString(field), instant))));
    }

    /** Empties every collection of universe data. */
    public void dropUniverse() {
        COLLECTIONS.forEach(collection -> store.delete(collection, new Document()));
    }

    static Document document(String resetDate, long generation) {
        return new Document("_id", ID).append("resetDate", resetDate).append("generation", generation);
    }

    private Optional<Document> state() {
        return Optional.ofNullable(store.findOne(Store.UNIVERSE_STATE, Filters.eq(ID)));
    }

    private static boolean readsBefore(String time, Instant instant) {
        try {
            return Instant.parse(time).isBefore(instant);
        } catch (DateTimeParseException | NullPointerException unreadable) {
            return true;
        }
    }
}
