package de.vnm.navigation.repository;

import de.vnm.navigation.model.SystemSummary;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The {@code systems} and {@code system_connections} tables (and the gate waypoint of each system, {@code gate_waypoints}): which systems this service
 * knows, where they are, and which gate connections each system's own gate listed.
 *
 * <p>A system is <em>listed</em> when its symbol is in {@code system_fetches}, in
 * {@code systems}, or is a {@code connected_symbol}. It is <em>charted</em> when
 * {@code system_fetches} has it, and for nothing else.
 */
@Repository
public class SystemRepository {

    /** One definition of "the stored gate of system %s", shared by the list and the gate re-read so they cannot drift. */
    private static final String GATE_OF = """
            COALESCE((SELECT g.waypoint_symbol FROM gate_waypoints g WHERE g.system_symbol = %1$s),
                     (SELECT MIN(w.symbol) FROM waypoints w
                      WHERE w.system_symbol = %1$s AND w.type = 'JUMP_GATE'))""";

    private final NamedParameterJdbcTemplate jdbc;

    public SystemRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Whether the system's own record (type and position) is stored. */
    public boolean hasRecord(String symbol) {
        Integer found = jdbc.query("SELECT 1 FROM systems WHERE symbol = :symbol",
                new MapSqlParameterSource("symbol", symbol),
                rs -> rs.next() ? 1 : null);
        return found != null;
    }

    public void upsertSystem(String symbol, String type, int x, int y) {
        jdbc.update("""
                INSERT INTO systems (symbol, type, x, y, fetched_at)
                VALUES (:symbol, :type, :x, :y, :fetchedAt)
                ON CONFLICT(symbol) DO UPDATE SET type = excluded.type, x = excluded.x,
                    y = excluded.y, fetched_at = excluded.fetched_at
                """,
                new MapSqlParameterSource()
                        .addValue("symbol", symbol)
                        .addValue("type", type)
                        .addValue("x", x)
                        .addValue("y", y)
                        .addValue("fetchedAt", Instant.now().toString()));
    }

    /** Replaces what {@code systemSymbol}'s own gate listed. The caller owns the transaction. */
    public void replaceConnections(String systemSymbol, Collection<String> connected) {
        jdbc.update("DELETE FROM system_connections WHERE system_symbol = :systemSymbol",
                new MapSqlParameterSource("systemSymbol", systemSymbol));
        for (String other : new TreeSet<>(connected)) {
            jdbc.update("""
                    INSERT INTO system_connections (system_symbol, connected_symbol)
                    VALUES (:systemSymbol, :connected)
                    """,
                    new MapSqlParameterSource()
                            .addValue("systemSymbol", systemSymbol)
                            .addValue("connected", other));
        }
    }

    /** Stores the jump gate waypoint of each system (one per system). The caller owns the transaction. */
    public void upsertGateWaypoints(Map<String, String> gateBySystem) {
        gateBySystem.forEach((system, gate) -> jdbc.update("""
                INSERT INTO gate_waypoints (system_symbol, waypoint_symbol) VALUES (:system, :gate)
                ON CONFLICT(system_symbol) DO UPDATE SET waypoint_symbol = excluded.waypoint_symbol
                """,
                new MapSqlParameterSource().addValue("system", system).addValue("gate", gate)));
    }

    /** The stored gate of a system: its `gate_waypoints` row, else its smallest stored JUMP_GATE waypoint; null when none. */
    public String findGate(String systemSymbol) {
        return jdbc.query("SELECT " + GATE_OF.formatted(":symbol") + " AS gate",
                new MapSqlParameterSource("symbol", systemSymbol),
                rs -> rs.next() ? rs.getString("gate") : null);
    }

    /** Every known system, sorted by symbol; connections sorted, never the system itself. */
    public List<SystemSummary> findAllKnown() {
        Map<String, List<String>> connections = new LinkedHashMap<>();
        jdbc.getJdbcOperations().query("""
                SELECT system_symbol, connected_symbol FROM system_connections
                WHERE system_symbol <> connected_symbol
                ORDER BY system_symbol, connected_symbol
                """,
                rs -> {
                    connections.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
                });
        return jdbc.getJdbcOperations().query("""
                SELECT k.symbol, s.x, s.y, s.type,
                       EXISTS (SELECT 1 FROM system_fetches f WHERE f.system_symbol = k.symbol) AS charted,
                       %s AS gate
                FROM (SELECT system_symbol AS symbol FROM system_fetches
                      UNION SELECT symbol FROM systems
                      UNION SELECT connected_symbol FROM system_connections) k
                LEFT JOIN systems s ON s.symbol = k.symbol
                ORDER BY k.symbol
                """.formatted(GATE_OF.formatted("k.symbol")),
                (rs, row) -> {
                    String symbol = rs.getString("symbol");
                    int x = rs.getInt("x");
                    Integer px = rs.wasNull() ? null : x;
                    int y = rs.getInt("y");
                    Integer py = rs.wasNull() ? null : y;
                    return new SystemSummary(symbol, px, py, rs.getString("type"),
                            rs.getInt("charted") == 1, connections.getOrDefault(symbol, List.of()), rs.getString("gate"));
                });
    }
}
