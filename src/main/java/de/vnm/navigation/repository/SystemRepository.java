package de.vnm.navigation.repository;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.model.WriteModel;
import de.vnm.navigation.model.SystemSummary;
import org.bson.Document;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The {@code systems} collection: which systems this service knows, where they are, and which
 * gate connections each system's own gate listed. One document per system:
 * {@code {_id, type, x, y, recordedAt, walkedAt, connections, gate}}, each field there only once
 * it is known; a system only known as the far end of a connection has a stub ({@code {_id}}).
 *
 * <p>A system is <em>listed</em> when it has a record ({@code type}), a walk ({@code walkedAt}), or
 * is in some system's {@code connections}. A document with only a {@code gate}, or a stub nothing
 * connects to any more, is not. It is <em>charted</em> when it has a walk, and for nothing else.
 */
@Repository
public class SystemRepository {

    static final String RECORDED_AT = "recordedAt";

    private final Store store;

    public SystemRepository(Store store) {
        this.store = store;
    }

    /** Whether the system's own record (type and position) is stored. */
    public boolean hasRecord(String symbol) {
        return store.findOne(Store.SYSTEMS, Filters.and(Filters.eq(symbol), Filters.exists("type"))) != null;
    }

    public void upsertSystem(String symbol, String type, int x, int y) {
        store.upsert(Store.SYSTEMS, symbol, record(type, x, y));
    }

    /** A system's own record, as a game answer names it. */
    public record SystemRecord(String symbol, String type, int x, int y) {}

    /** Stores the records that are not stored yet (the first of a repeated symbol): one read, one bulk write. */
    public void insertMissingRecords(List<SystemRecord> records) {
        store.write(() -> {
            Set<String> known = store.find(Store.SYSTEMS, Filters.and(
                            Filters.in("_id", records.stream().map(SystemRecord::symbol).toList()), Filters.exists("type")))
                    .stream().map(d -> d.getString("_id")).collect(Collectors.toCollection(HashSet::new));
            store.bulk(Store.SYSTEMS, records.stream()
                    .filter(r -> known.add(r.symbol()))
                    .map(r -> upsertModel(r.symbol(), record(r.type(), r.x(), r.y())))
                    .toList());
        });
    }

    private static org.bson.conversions.Bson record(String type, int x, int y) {
        return Updates.combine(Updates.set("type", type), Updates.set("x", x), Updates.set("y", y),
                Updates.set(RECORDED_AT, Instant.now().toString()));
    }

    /** Replaces what {@code systemSymbol}'s own gate listed. */
    public void replaceConnections(String systemSymbol, Collection<String> connected) {
        List<String> sorted = List.copyOf(new TreeSet<>(connected));
        List<WriteModel<Document>> writes = new ArrayList<>();
        writes.add(upsertModel(systemSymbol, Updates.set("connections", sorted)));
        for (String other : sorted) {
            if (!other.equals(systemSymbol)) {
                writes.add(upsertModel(other, Updates.setOnInsert("_id", other)));
            }
        }
        store.bulk(Store.SYSTEMS, writes);
    }

    /** Stores the jump gate waypoint of each system (one per system). */
    public void upsertGateWaypoints(Map<String, String> gateBySystem) {
        store.bulk(Store.SYSTEMS, gateBySystem.entrySet().stream()
                .map(e -> upsertModel(e.getKey(), Updates.set("gate", e.getValue())))
                .toList());
    }

    /** The stored gate of a system: the one a gate answer named, else its smallest stored JUMP_GATE waypoint; null when none. */
    public String findGate(String systemSymbol) {
        return store.snapshot(() -> {
            Document system = store.findOne(Store.SYSTEMS, Filters.eq(systemSymbol));
            String gate = system == null ? null : system.getString("gate");
            return gate != null ? gate : gateWaypoints(Filters.eq("systemSymbol", systemSymbol)).get(systemSymbol);
        });
    }

    /** Every known system, sorted by symbol; connections sorted, never the system itself. */
    public List<SystemSummary> findAllKnown() {
        return store.snapshot(() -> {
            List<Document> systems = store.find(Store.SYSTEMS, new Document(), Sorts.ascending("_id"), null);
            Map<String, String> fallbackGates = gateWaypoints(new Document());
            Set<String> connectedTo = new HashSet<>();
            systems.forEach(s -> connectedTo.addAll(connections(s)));
            return systems.stream()
                    .filter(s -> s.containsKey("type") || s.containsKey(SystemCacheRepository.WALKED_AT)
                            || connectedTo.contains(s.getString("_id")))
                    .map(s -> summary(s, fallbackGates))
                    .toList();
        });
    }

    private static SystemSummary summary(Document system, Map<String, String> fallbackGates) {
        String symbol = system.getString("_id");
        String gate = system.getString("gate");
        return new SystemSummary(symbol, system.getInteger("x"), system.getInteger("y"), system.getString("type"),
                system.containsKey(SystemCacheRepository.WALKED_AT),
                connections(system).stream().filter(other -> !other.equals(symbol)).toList(),
                gate != null ? gate : fallbackGates.get(symbol));
    }

    private static List<String> connections(Document system) {
        return system.getList("connections", String.class, List.of());
    }

    /** System symbol to its smallest stored JUMP_GATE waypoint. */
    private Map<String, String> gateWaypoints(org.bson.conversions.Bson systemFilter) {
        Map<String, String> gates = new HashMap<>();
        store.find(Store.WAYPOINTS, Filters.and(systemFilter, Filters.eq("type", "JUMP_GATE")),
                        Sorts.ascending("_id"), Projections.include("systemSymbol"))
                .forEach(w -> gates.putIfAbsent(w.getString("systemSymbol"), w.getString("_id")));
        return gates;
    }

    private static UpdateOneModel<Document> upsertModel(String symbol, org.bson.conversions.Bson update) {
        return new UpdateOneModel<>(new Document("_id", symbol), update, new UpdateOptions().upsert(true));
    }
}
