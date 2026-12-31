package de.vnm.navigation.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.ReplaceOneModel;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import de.vnm.navigation.model.WaypointEntity;
import org.bson.Document;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** {@code waypoints}: {@code {_id: symbol, systemSymbol, type, x, y, rawJson, fetchedAt}}. */
@Repository
public class WaypointRepository {

    private static final String UNDER_CONSTRUCTION = "isUnderConstruction";

    private final Store store;
    private final ObjectMapper mapper;

    public WaypointRepository(Store store, ObjectMapper mapper) {
        this.store = store;
        this.mapper = mapper;
    }

    public Optional<WaypointEntity> findBySymbol(String symbol) {
        return Optional.ofNullable(store.findOne(Store.WAYPOINTS, Filters.eq(symbol))).map(WaypointRepository::entity);
    }

    /** Ordered by symbol, so a listing is the same bytes across calls; of one moment, whatever its size. */
    public List<WaypointEntity> findBySystemSymbol(String systemSymbol) {
        return store.snapshot(() -> store.find(Store.WAYPOINTS, Filters.eq("systemSymbol", systemSymbol),
                        Sorts.ascending("_id"), null)
                .stream().map(WaypointRepository::entity).toList());
    }

    /**
     * Insert or replace. A waypoint whose stored site is complete is never stored as under
     * construction, also when a walk that read it before the last delivery commits afterwards.
     */
    public void upsert(WaypointEntity entity) {
        store.write(() -> {
            String rawJson = entity.getRawJson();
            ObjectNode building = underConstruction(rawJson);
            if (building != null && siteIsComplete(entity.getSymbol())) {
                rawJson = finished(building);
            }
            store.replace(Store.WAYPOINTS, document(entity.getSymbol(), entity.getSystemSymbol(), entity.getType(),
                    entity.getX(), entity.getY(), rawJson, entity.getFetchedAt()));
        });
    }

    /** {@link #upsert} for a whole refresh or scan: one read of the finished sites, one bulk write. */
    public void upsertAll(List<WaypointEntity> entities) {
        store.write(() -> {
            Map<String, ObjectNode> building = new HashMap<>();
            entities.forEach(entity -> {
                ObjectNode node = underConstruction(entity.getRawJson());
                if (node != null) {
                    building.put(entity.getSymbol(), node);
                }
            });
            Set<String> complete = building.isEmpty() ? Set.of()
                    : store.find(Store.CONSTRUCTION_SITES, Filters.in("_id", building.keySet())).stream()
                            .filter(this::isComplete).map(site -> site.getString("_id")).collect(Collectors.toSet());
            store.bulk(Store.WAYPOINTS, entities.stream().map(entity -> {
                String symbol = entity.getSymbol();
                String rawJson = complete.contains(symbol) ? finished(building.get(symbol)) : entity.getRawJson();
                return new ReplaceOneModel<>(new Document("_id", symbol), document(symbol, entity.getSystemSymbol(),
                        entity.getType(), entity.getX(), entity.getY(), rawJson, entity.getFetchedAt()),
                        new ReplaceOptions().upsert(true));
            }).toList());
        });
    }

    /** The stored rows among {@code symbols}, by symbol, in one read. */
    public Map<String, WaypointEntity> findBySymbols(Collection<String> symbols) {
        return store.find(Store.WAYPOINTS, Filters.in("_id", symbols)).stream().map(WaypointRepository::entity)
                .collect(Collectors.toMap(WaypointEntity::getSymbol, Function.identity()));
    }

    /** Marks a stored waypoint as no longer under construction; nothing else changes, nothing is inserted. */
    public void endConstruction(String symbol) {
        store.write(() -> findBySymbol(symbol).ifPresent(stored -> {
            ObjectNode building = underConstruction(stored.getRawJson());
            if (building != null) {
                store.upsert(Store.WAYPOINTS, symbol, Updates.set("rawJson", finished(building)));
            }
        }));
    }

    /** Delete all waypoints for a system (used before a full system refresh). */
    public int deleteBySystemSymbol(String systemSymbol) {
        return (int) store.delete(Store.WAYPOINTS, Filters.eq("systemSymbol", systemSymbol));
    }

    /** Delete a single waypoint (used before a single-waypoint refresh). */
    public int deleteBySymbol(String symbol) {
        return (int) store.delete(Store.WAYPOINTS, Filters.eq(symbol));
    }

    static Document document(String symbol, String systemSymbol, String type, int x, int y,
                             String rawJson, String fetchedAt) {
        return new Document("_id", symbol)
                .append("systemSymbol", systemSymbol)
                .append("type", type)
                .append("x", x)
                .append("y", y)
                .append("rawJson", rawJson)
                .append("fetchedAt", fetchedAt);
    }

    private static WaypointEntity entity(Document d) {
        return new WaypointEntity(d.getString("_id"), d.getString("systemSymbol"), d.getString("type"),
                d.getInteger("x"), d.getInteger("y"), d.getString("rawJson"), d.getString("fetchedAt"));
    }

    private boolean siteIsComplete(String symbol) {
        Document site = store.findOne(Store.CONSTRUCTION_SITES, Filters.eq(symbol));
        return site != null && isComplete(site);
    }

    private boolean isComplete(Document site) {
        return isTrue(tree(site.getString("rawJson")).path("isComplete"));
    }

    /** The parsed waypoint when it says it is under construction, else null. */
    private ObjectNode underConstruction(String rawJson) {
        return tree(rawJson) instanceof ObjectNode node && isTrue(node.path(UNDER_CONSTRUCTION)) ? node : null;
    }

    private static boolean isTrue(JsonNode flag) {
        return flag.isBoolean() ? flag.asBoolean() : flag.isNumber() && flag.asDouble() == 1;
    }

    private String finished(ObjectNode node) {
        node.put(UNDER_CONSTRUCTION, false);
        try {
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize a stored waypoint", e);
        }
    }

    private JsonNode tree(String rawJson) {
        try {
            return mapper.readTree(rawJson);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unreadable stored JSON", e);
        }
    }
}
