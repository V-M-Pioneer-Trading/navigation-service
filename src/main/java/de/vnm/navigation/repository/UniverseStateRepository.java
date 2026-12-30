package de.vnm.navigation.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;

/**
 * The {@code universe_state} row (which reset the stored universe data belongs to) and the one
 * statement set that empties every table holding it (meta#309).
 *
 * <p>{@link #dropUniverse()} and {@link #save} never open a transaction: the caller owns it, so
 * the drop and the state write commit together.
 */
@Repository
public class UniverseStateRepository {

    /** Every table of universe data, each with the column that says when its rows were read. */
    private static final List<String> TABLES = List.of(
            "waypoints", "markets", "shipyards", "system_fetches", "systems", "system_connections", "gate_waypoints",
            "construction_sites");
    private static final List<String> TIMESTAMPED = List.of(
            "waypoints", "markets", "shipyards", "system_fetches", "systems", "construction_sites");

    private final JdbcTemplate jdbc;

    public UniverseStateRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The reset date the store was last emptied for, or empty when no reset was seen yet. */
    public Optional<Instant> resetDate() {
        return jdbc.query("SELECT reset_date FROM universe_state WHERE id = 1",
                rs -> rs.next() ? Optional.of(Instant.parse(rs.getString(1))) : Optional.empty());
    }

    /** How many drops this database has had; 0 before the first. */
    public long generation() {
        Long generation = jdbc.query("SELECT generation FROM universe_state WHERE id = 1",
                rs -> rs.next() ? rs.getLong(1) : null);
        return generation == null ? 0 : generation;
    }

    public void save(Instant resetDate, long generation) {
        jdbc.update("""
                INSERT INTO universe_state (id, reset_date, generation) VALUES (1, ?, ?)
                ON CONFLICT(id) DO UPDATE SET reset_date = excluded.reset_date,
                    generation = excluded.generation
                """, resetDate.toString(), generation);
    }

    /** Whether any stored row was read before {@code instant}; an unreadable {@code fetched_at} counts as older. */
    public boolean hasRowOlderThan(Instant instant) {
        for (String table : TIMESTAMPED) {
            boolean older = Boolean.TRUE.equals(jdbc.query("SELECT fetched_at FROM " + table, rs -> {
                while (rs.next()) {
                    if (readsBefore(rs.getString(1), instant)) {
                        return true;
                    }
                }
                return false;
            }));
            if (older) {
                return true;
            }
        }
        return false;
    }

    private static boolean readsBefore(String fetchedAt, Instant instant) {
        try {
            return Instant.parse(fetchedAt).isBefore(instant);
        } catch (DateTimeParseException | NullPointerException unreadable) {
            return true;
        }
    }

    /** Empties every table of universe data. */
    public void dropUniverse() {
        for (String table : TABLES) {
            jdbc.update("DELETE FROM " + table);
        }
    }
}
