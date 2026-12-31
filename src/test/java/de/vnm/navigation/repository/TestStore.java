package de.vnm.navigation.repository;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import org.bson.Document;

import java.util.List;

/** What the tests need of the store beyond the repositories' own methods; reads in the repository layer. */
public final class TestStore {

    private TestStore() {
    }

    /** Every universe collection and the reset state, emptied. */
    public static void empty(Store store) {
        store.write(() -> {
            for (String collection : List.of(Store.WAYPOINTS, Store.SHIPYARDS, Store.CONSTRUCTION_SITES,
                    Store.SYSTEMS, Store.UNIVERSE_STATE)) {
                store.delete(collection, new Document());
            }
        });
    }

    /** A walk marker with a time of the test's choosing. */
    public static void walkedAt(Store store, String system, String time) {
        store.upsert(Store.SYSTEMS, system, Updates.set(SystemCacheRepository.WALKED_AT, time));
    }

    /** The system's own record gone, its walk and connections kept. */
    public static void forgetRecord(Store store, String system) {
        store.upsert(Store.SYSTEMS, system, Updates.combine(Updates.unset("type"), Updates.unset("x"),
                Updates.unset("y"), Updates.unset(SystemRepository.RECORDED_AT)));
    }

    /** As if no reset had been seen yet. */
    public static void forgetReset(Store store) {
        store.delete(Store.UNIVERSE_STATE, new Document());
    }

    public static List<String> waypointSymbols(Store store) {
        return ids(store, Store.WAYPOINTS, new Document());
    }

    public static int waypoints(Store store) {
        return waypointSymbols(store).size();
    }

    public static int shipyards(Store store) {
        return ids(store, Store.SHIPYARDS, new Document()).size();
    }

    public static int sites(Store store) {
        return ids(store, Store.CONSTRUCTION_SITES, new Document()).size();
    }

    /** Systems with their own record stored. */
    public static int records(Store store) {
        return ids(store, Store.SYSTEMS, Filters.exists("type")).size();
    }

    /** Systems with a completed walk. */
    public static List<String> walked(Store store) {
        return ids(store, Store.SYSTEMS, Filters.exists(SystemCacheRepository.WALKED_AT));
    }

    /** Every stored connection as {@code from>to}, sorted. */
    public static List<String> connectionRows(Store store) {
        return store.find(Store.SYSTEMS, Filters.exists("connections"), Sorts.ascending("_id"), null).stream()
                .flatMap(d -> d.getList("connections", String.class).stream()
                        .map(other -> d.getString("_id") + ">" + other))
                .toList();
    }

    public static List<String> connections(Store store, String system) {
        Document found = store.findOne(Store.SYSTEMS, Filters.eq(system));
        return found == null ? List.of() : found.getList("connections", String.class, List.of());
    }

    public static int gateRows(Store store) {
        return ids(store, Store.SYSTEMS, Filters.exists("gate")).size();
    }

    public static String gateRow(Store store, String system) {
        Document found = store.findOne(Store.SYSTEMS, Filters.eq(system));
        return found == null ? null : found.getString("gate");
    }

    /** Everything stored, minus the write times, to say "nothing changed". */
    public static String dump(Store store) {
        StringBuilder all = new StringBuilder();
        for (String collection : List.of(Store.WAYPOINTS, Store.SHIPYARDS, Store.CONSTRUCTION_SITES, Store.SYSTEMS)) {
            all.append(collection).append(store.find(collection, new Document(), Sorts.ascending("_id"), null));
        }
        return all.toString();
    }

    private static List<String> ids(Store store, String collection, org.bson.conversions.Bson filter) {
        return store.find(collection, filter, Sorts.ascending("_id"), null).stream()
                .map(d -> d.getString("_id")).toList();
    }
}
