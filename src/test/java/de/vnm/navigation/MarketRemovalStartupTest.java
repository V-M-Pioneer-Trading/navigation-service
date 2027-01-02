package de.vnm.navigation;

import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.repository.UniverseStateRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The start of the whole application on a database file from before the market data moved to
 * market-service (meta#480), and on a fresh one: {@code schema.sql} drops the {@code markets} table.
 */
class MarketRemovalStartupTest {

    @TempDir Path directory;

    @Test
    void anOldFileLosesItsMarketsTableAndKeepsEverythingElse_twiceInARow() {
        JdbcTemplate file = oldFile();

        for (int start = 1; start <= 2; start++) {
            try (ConfigurableApplicationContext application = start()) {
                assertThat(tables(file)).as("start %d", start).contains("shipyards").doesNotContain("markets");
                assertThat(file.queryForObject("SELECT COUNT(*) FROM shipyards", Integer.class)).isEqualTo(1);
            }
        }
    }

    @Test
    void aFreshFileStartsTwiceWithoutAMarketsTable() {
        for (int start = 1; start <= 2; start++) {
            try (ConfigurableApplicationContext application = start()) {
                assertThat(tables(file())).as("start %d", start).contains("shipyards").doesNotContain("markets");
            }
        }
    }

    @Test
    void theUniverseResetWorksOnAnOldAndOnAFreshFile() {
        for (boolean old : List.of(true, false)) {
            if (old) {
                oldFile();
            }
            try (ConfigurableApplicationContext application = start()) {
                UniverseStateRepository state = application.getBean(UniverseStateRepository.class);
                state.hasRowOlderThan(Instant.now());
                state.dropUniverse();
                assertThat(file().queryForObject("SELECT COUNT(*) FROM shipyards", Integer.class)).isZero();
            }
            assertThat(directory.resolve("navigation.db").toFile().delete()).isTrue();
        }
    }

    /** The drop is the last statement: a schema script that fails before it has dropped nothing. */
    @Test
    void aStartThatFailsInTheSchemaScriptKeepsTheMarketsTable() {
        JdbcTemplate file = oldFile();
        // The name of a table the script creates, taken by an index: the script fails there.
        file.execute("CREATE INDEX universe_state ON markets(symbol)");

        assertThatThrownBy(this::start).hasStackTraceContaining("universe_state");

        assertThat(file.queryForObject("SELECT COUNT(*) FROM markets", Integer.class)).isEqualTo(1);
    }

    /** The two tables as the previous version created them, with one row each. */
    private JdbcTemplate oldFile() {
        JdbcTemplate file = file();
        for (String table : List.of("markets", "shipyards")) {
            file.execute("CREATE TABLE " + table + " (symbol TEXT NOT NULL PRIMARY KEY, system_symbol TEXT NOT NULL, "
                    + "raw_json TEXT NOT NULL, fetched_at TEXT NOT NULL)");
            file.execute("CREATE INDEX idx_" + table + "_system_symbol ON " + table + "(system_symbol)");
            file.update("INSERT INTO " + table + " VALUES ('X1-FQ86-A1', 'X1-FQ86', '{}', ?)", Instant.now().toString());
        }
        return file;
    }

    private String url() {
        return "jdbc:sqlite:" + directory.resolve("navigation.db");
    }

    private JdbcTemplate file() {
        return new JdbcTemplate(new DriverManagerDataSource(url()));
    }

    private static List<String> tables(JdbcTemplate file) {
        return file.queryForList("SELECT name FROM sqlite_master WHERE type = 'table'", String.class);
    }

    private ConfigurableApplicationContext start() {
        return SpringApplication.run(NavigationServiceApplication.class,
                "--server.port=0",
                "--spring.datasource.url=" + url(),
                "--AUTH_INTROSPECTION_URL=" + TestCenter.center().url(),
                "--AUTH_INTROSPECTION_SECRET=" + TestCenter.SECRET);
    }
}
