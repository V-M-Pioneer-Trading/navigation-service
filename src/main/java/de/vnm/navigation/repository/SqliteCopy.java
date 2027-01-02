package de.vnm.navigation.repository;

import com.mongodb.MongoCommandException;
import com.mongodb.ReadConcern;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Indexes;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Prepares the database, and copies the old SQLite file into it once (meta#576; removed with
 * meta#577). No game request.
 *
 * <p>The whole copy, its marker included, is <em>one transaction</em>: a copy that breaks off half
 * way leaves the store as empty as before, and the next attempt starts over. It copies only while
 * no marker exists and the store holds nothing, so neither a second start nor a start after a
 * universe reset brings the file's rows back. The file is never opened: it is copied aside
 * (with a journal it may have left) and the copy is read, so the original stays byte for byte.
 */
@Component
public class SqliteCopy {

    static final String MARKERS = "migrations";
    static final String MARKER = "from-sqlite";
    private static final int BATCH = 500;
    private static final Logger log = LoggerFactory.getLogger(SqliteCopy.class);

    private final MongoClient client;
    private final MongoDatabase database;
    private final String sqlitePath;

    public SqliteCopy(MongoClient client, MongoDatabase database,
                      @Value("${navigation.sqlite-path:}") String sqlitePath) {
        this.client = client;
        this.database = database;
        this.sqlitePath = sqlitePath;
    }

    /** Creates collections and indexes, then copies if there is something to copy. Throws when it could not. */
    public void prepare() {
        for (String collection : List.of(Store.WAYPOINTS, Store.SHIPYARDS, Store.CONSTRUCTION_SITES, Store.SYSTEMS,
                Store.UNIVERSE_STATE, MARKERS)) {
            try {
                database.createCollection(collection);
            } catch (MongoCommandException e) {
                if (e.getErrorCode() != 48) {   // NamespaceExists
                    throw e;
                }
            }
        }
        for (String collection : List.of(Store.WAYPOINTS, Store.SHIPYARDS, Store.CONSTRUCTION_SITES)) {
            database.getCollection(collection).createIndex(Indexes.ascending("systemSymbol"));
        }
        copyOnce();
    }

    private void copyOnce() {
        Document marker = database.getCollection(MARKERS).find(Filters.eq(MARKER)).first();
        if (marker != null) {
            log.info("Universe data already copied from SQLite at {} ({}): nothing to copy",
                    marker.getString("copiedAt"), marker.getString("counts"));
            return;
        }
        if (sqlitePath.isBlank() || !Files.exists(Path.of(sqlitePath))) {
            log.info("No SQLite file to copy from");
            return;
        }
        for (String collection : List.of(Store.WAYPOINTS, Store.SHIPYARDS, Store.CONSTRUCTION_SITES, Store.SYSTEMS,
                Store.UNIVERSE_STATE)) {
            if (database.getCollection(collection).find().first() != null) {
                log.warn("The store is not empty ({} holds data): the SQLite file is not copied", collection);
                return;
            }
        }
        Path aside = copyAside(Path.of(sqlitePath));
        try (Connection sqlite = DriverManager.getConnection("jdbc:sqlite:" + aside)) {
            write(sqlite);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read the SQLite file: " + e.getMessage(), e);
        } finally {
            for (String suffix : List.of("", "-journal", "-wal", "-shm")) {
                aside.resolveSibling(aside.getFileName() + suffix).toFile().delete();
            }
            aside.getParent().toFile().delete();
        }
    }

    private static Path copyAside(Path file) {
        try {
            Path target = Files.createTempDirectory("sqlite-copy").resolve("nav.db");
            for (String suffix : List.of("", "-journal", "-wal")) {
                Path source = file.resolveSibling(file.getFileName() + suffix);
                if (Files.exists(source)) {
                    Files.copy(source, target.resolveSibling(target.getFileName() + suffix));
                }
            }
            return target;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void write(Connection sqlite) throws SQLException {
        long started = System.nanoTime();
        // A file from an older version may lack a table (and may still have `markets`, which is not ours any more).
        List<String> tables = rows(sqlite, "SELECT name FROM sqlite_master WHERE type = 'table'",
                r -> r.getString(1));

        List<Document> waypoints = read(sqlite, tables, "waypoints",
                "symbol, system_symbol, type, x, y, raw_json, fetched_at",
                r -> WaypointRepository.document(r.getString(1), r.getString(2), r.getString(3), r.getInt(4),
                        r.getInt(5), r.getString(6), r.getString(7)));
        List<Document> shipyards = locations(sqlite, tables, "shipyards");
        List<Document> sites = locations(sqlite, tables, "construction_sites");
        List<Document> state = read(sqlite, tables, "universe_state", "reset_date, generation",
                r -> UniverseStateRepository.document(r.getString(1), r.getLong(2)));

        Map<String, Document> systems = new TreeMap<>();
        Map<String, Long> before = new LinkedHashMap<>();
        before.put("waypoints", (long) waypoints.size());
        before.put("shipyards", (long) shipyards.size());
        before.put("constructionSites", (long) sites.size());

        List<Document> records = read(sqlite, tables, "systems", "symbol, type, x, y, fetched_at",
                r -> new Document("_id", r.getString(1)).append("type", r.getString(2)).append("x", r.getInt(3))
                        .append("y", r.getInt(4)).append(SystemRepository.RECORDED_AT, r.getString(5)));
        records.forEach(r -> systems.put(r.getString("_id"), r));
        before.put("systems", (long) records.size());

        List<String[]> walks = read(sqlite, tables, "system_fetches", "system_symbol, fetched_at", SqliteCopy::pair);
        walks.forEach(w -> system(systems, w[0]).append(SystemCacheRepository.WALKED_AT, w[1]));
        before.put("walkedSystems", (long) walks.size());

        List<String[]> links = read(sqlite, tables, "system_connections", "system_symbol, connected_symbol",
                SqliteCopy::pair);
        Map<String, TreeSet<String>> connections = new TreeMap<>();
        links.forEach(l -> connections.computeIfAbsent(l[0], k -> new TreeSet<>()).add(l[1]));
        connections.forEach((symbol, connected) -> {
            system(systems, symbol).append("connections", List.copyOf(connected));
            connected.forEach(other -> system(systems, other));
        });
        before.put("connections", (long) links.size());

        List<String[]> gates = read(sqlite, tables, "gate_waypoints", "system_symbol, waypoint_symbol",
                SqliteCopy::pair);
        gates.forEach(g -> system(systems, g[0]).append("gate", g[1]));
        before.put("gateWaypoints", (long) gates.size());

        // shortcut: one transaction, so MongoDB's 60 s transaction lifetime bounds the file (today under 10 MB).
        try (ClientSession session = client.startSession()) {
            session.startTransaction(TransactionOptions.builder()
                    .readConcern(ReadConcern.SNAPSHOT).writeConcern(WriteConcern.MAJORITY).build());
            insert(session, Store.WAYPOINTS, waypoints);
            insert(session, Store.SHIPYARDS, shipyards);
            insert(session, Store.CONSTRUCTION_SITES, sites);
            insert(session, Store.SYSTEMS, List.copyOf(systems.values()));
            insert(session, Store.UNIVERSE_STATE, state);

            Map<String, Long> after = counted(session);
            String counts = counts(before, after);
            if (!after.equals(before)) {
                throw new IllegalStateException("The counts differ, nothing is copied: " + counts);
            }
            database.getCollection(MARKERS).insertOne(session, new Document("_id", MARKER)
                    .append("copiedAt", Instant.now().toString()).append("counts", counts));
            session.commitTransaction();
            log.info("Universe data copied from SQLite in {} ms: {}",
                    (System.nanoTime() - started) / 1_000_000, counts);
        }   // closing the session aborts a transaction that did not commit
    }

    /** The same numbers as read from SQLite, counted in MongoDB. */
    private Map<String, Long> counted(ClientSession session) {
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("waypoints", count(session, Store.WAYPOINTS, new Document()));
        counts.put("shipyards", count(session, Store.SHIPYARDS, new Document()));
        counts.put("constructionSites", count(session, Store.CONSTRUCTION_SITES, new Document()));
        counts.put("systems", count(session, Store.SYSTEMS, Filters.exists("type")));
        counts.put("walkedSystems", count(session, Store.SYSTEMS, Filters.exists(SystemCacheRepository.WALKED_AT)));
        long links = 0;
        for (Document system : database.getCollection(Store.SYSTEMS).find(session, Filters.exists("connections"))) {
            links += system.getList("connections", String.class).size();
        }
        counts.put("connections", links);
        counts.put("gateWaypoints", count(session, Store.SYSTEMS, Filters.exists("gate")));
        return counts;
    }

    private long count(ClientSession session, String collection, org.bson.conversions.Bson filter) {
        return database.getCollection(collection).countDocuments(session, filter);
    }

    private static String counts(Map<String, Long> sqlite, Map<String, Long> mongodb) {
        List<String> parts = new ArrayList<>();
        sqlite.forEach((name, count) -> parts.add(name + " sqlite=" + count + " mongodb=" + mongodb.get(name)));
        return String.join(", ", parts);
    }

    private void insert(ClientSession session, String collection, List<Document> documents) {
        for (int from = 0; from < documents.size(); from += BATCH) {
            database.getCollection(collection).insertMany(session,
                    documents.subList(from, Math.min(from + BATCH, documents.size())));
        }
    }

    private static Document system(Map<String, Document> systems, String symbol) {
        return systems.computeIfAbsent(symbol, s -> new Document("_id", s));
    }

    private static List<Document> locations(Connection sqlite, List<String> tables, String table) throws SQLException {
        return read(sqlite, tables, table, "symbol, system_symbol, raw_json, fetched_at",
                r -> LocationDataRepository.document(r.getString(1), r.getString(2), r.getString(3), r.getString(4)));
    }

    private static String[] pair(ResultSet row) throws SQLException {
        return new String[] {row.getString(1), row.getString(2)};
    }

    private interface Row<T> {
        T read(ResultSet row) throws SQLException;
    }

    private static <T> List<T> read(Connection sqlite, List<String> tables, String table, String columns, Row<T> row)
            throws SQLException {
        return tables.contains(table) ? rows(sqlite, "SELECT " + columns + " FROM " + table, row) : List.of();
    }

    private static <T> List<T> rows(Connection sqlite, String sql, Row<T> row) throws SQLException {
        List<T> result = new ArrayList<>();
        try (Statement statement = sqlite.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                result.add(row.read(rows));
            }
        }
        return result;
    }
}
