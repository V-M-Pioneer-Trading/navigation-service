package de.vnm.navigation.repository;

import com.mongodb.client.model.Filters;
import de.vnm.navigation.model.LocationDataEntity;
import org.bson.Document;

import java.util.Optional;

/**
 * Shared access for symbol-keyed cached resources (shipyard, construction site): one document per
 * waypoint, {@code {_id: symbol, systemSymbol, rawJson, fetchedAt}}. {@code rawJson} stays a
 * string, so an answer is byte for byte what was stored. The collection name is fixed per
 * subclass, never derived from request input.
 */
public abstract class LocationDataRepository {

    private final Store store;
    private final String collection;

    protected LocationDataRepository(Store store, String collection) {
        this.store = store;
        this.collection = collection;
    }

    public Optional<LocationDataEntity> findBySymbol(String symbol) {
        return Optional.ofNullable(store.findOne(collection, Filters.eq(symbol)))
                .map(d -> new LocationDataEntity(d.getString("_id"), d.getString("systemSymbol"),
                        d.getString("rawJson"), d.getString("fetchedAt")));
    }

    /** Insert or replace. */
    public void upsert(LocationDataEntity entity) {
        store.replace(collection, document(entity.getSymbol(), entity.getSystemSymbol(),
                entity.getRawJson(), entity.getFetchedAt()));
    }

    static Document document(String symbol, String systemSymbol, String rawJson, String fetchedAt) {
        return new Document("_id", symbol)
                .append("systemSymbol", systemSymbol)
                .append("rawJson", rawJson)
                .append("fetchedAt", fetchedAt);
    }
}
