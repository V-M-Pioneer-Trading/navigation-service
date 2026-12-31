package de.vnm.navigation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import de.vnm.navigation.auth.Session;
import de.vnm.navigation.client.AuthStatusClient;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.repository.SystemRepository;
import de.vnm.navigation.repository.UniverseStateRepository;
import de.vnm.navigation.service.UniverseResetWatcher;
import de.vnm.navigation.service.WaypointService;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterAll;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Dropping the stored universe when the game was reset (meta#309), against a real SQLite file
 * and a stand-in for auth-service's public status. The game client is a mock; the reset check
 * itself must never touch it.
 */
@SpringBootTest
class UniverseResetIntegrationTest {

    private static final Path DATABASE = temporaryDatabase();
    private static final String SYSTEM = "X1-FQ86";
    private static final String HEADER = "Bearer eyJhbGciOiJSUzI1NiJ9.e30.c2ln";
    private static final Session OPERATOR = new Session("user_test", "operator", List.of("universe:refresh"));
    private static final String OLD_RESET = "2026-12-01T00:00:00Z";
    private static final String NEW_RESET = "2026-12-15T00:00:00Z";
    private static final String LONG_AGO = "2026-11-01T00:00:00Z";

    private static final AtomicInteger statusCalls = new AtomicInteger();
    private static volatile int statusCode = 200;
    private static volatile String statusBody = "{\"state\":\"ready\",\"resetDate\":\"" + OLD_RESET + "\"}";
    /** While set: headers, then silence, until the latch opens. */
    private static volatile CountDownLatch stall;
    private static final ExecutorService STATUS_THREADS = Executors.newCachedThreadPool();
    private static final HttpServer STATUS = startStatusServer();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + DATABASE);
        registry.add("AUTH_INTROSPECTION_URL",
                () -> "http://127.0.0.1:" + STATUS.getAddress().getPort() + "/auth/v1/introspect");
        registry.add("AUTH_INTROSPECTION_SECRET", () -> "test-introspection-secret");
    }

    @MockitoBean SpaceTradersClient spaceTradersClient;

    @Autowired UniverseResetWatcher watcher;
    @Autowired WaypointService waypoints;
    @Autowired SystemRepository systems;
    @Autowired UniverseStateRepository state;
    @Autowired AuthStatusClient statusClient;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

    @AfterAll
    static void stopStatusServer() {
        STATUS.stop(0);
        STATUS_THREADS.shutdownNow();
    }

    @BeforeEach
    void emptyEverything() {
        for (String table : List.of("waypoints", "markets", "shipyards", "system_fetches", "systems",
                "system_connections", "construction_sites", "universe_state")) {
            jdbc.execute("DELETE FROM " + table);
        }
        statusCode = 200;
        statusBody = status(OLD_RESET);
        statusCalls.set(0);
        reset(spaceTradersClient);
        when(spaceTradersClient.fetchSystem(any(), any())).thenAnswer(inv -> mapper.readTree(
                "{\"symbol\":\"" + inv.getArgument(0) + "\",\"type\":\"ORANGE_STAR\",\"x\":1,\"y\":2}"));
        when(spaceTradersClient.fetchWaypointsBySystem(SYSTEM, HEADER)).thenReturn(List.of(waypoint()));
    }

    /** Before meta#309 nothing invalidated the store after a reset: stored systems, waypoints, markets, shipyards and gate links are gone, the known list is empty. */
    @Test
    void aSeenResetEmptiesEveryStoredTableAndTheKnownSystemsList() {
        watcher.poll();                       // records the old reset
        walkAndStoreOtherRows();
        assertThat(systems.findAllKnown()).isNotEmpty();

        statusBody = status(NEW_RESET);
        watcher.poll();

        assertThat(systems.findAllKnown()).isEmpty();
        for (String table : List.of("waypoints", "markets", "shipyards", "system_fetches", "systems", "system_connections", "gate_waypoints",
                "construction_sites")) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)).as(table).isZero();
        }
    }

    /** Before: the old universe stayed; now, after the drop the next first walk is the normal path and reads the game again. */
    @Test
    void afterAResetTheFirstWalkOfASystemReadsItFromTheGameAgain() {
        watcher.poll();
        waypoints.getWaypointsBySystem(SYSTEM, OPERATOR, false, HEADER);
        waypoints.getWaypointsBySystem(SYSTEM, OPERATOR, false, HEADER);
        verify(spaceTradersClient, times(1)).fetchWaypointsBySystem(SYSTEM, HEADER);

        statusBody = status(NEW_RESET);
        watcher.poll();
        waypoints.getWaypointsBySystem(SYSTEM, OPERATOR, false, HEADER);

        verify(spaceTradersClient, times(2)).fetchWaypointsBySystem(SYSTEM, HEADER);
        assertThat(systems.findAllKnown()).extracting("symbol").contains(SYSTEM);
    }

    /** Guard against over-dropping: no reset, nothing dropped, and the check never calls the game. */
    @Test
    void withoutAResetNothingIsDroppedAndTheGameIsNeverCalled() {
        watcher.poll();
        walkAndStoreOtherRows();
        clearInvocations(spaceTradersClient);

        watcher.poll();
        watcher.poll();

        assertThat(statusCalls.get()).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM waypoints", Integer.class)).isEqualTo(1);
        assertThat(state.generation()).isZero();
        verifyNoInteractions(spaceTradersClient);
    }

    /** Before: nothing remembered a reset across a restart; now one drop per reset, also across a restart; a reset seen while down is not missed. */
    @Test
    void aRestartNeitherRepeatsADropNorMissesAResetThatHappenedWhileDown() {
        watcher.poll();
        statusBody = status(NEW_RESET);
        watcher.poll();
        assertThat(state.generation()).isEqualTo(1);
        walkAndStoreOtherRows();

        UniverseResetWatcher restarted = new UniverseResetWatcher(statusClient, state, transactions);
        restarted.poll();                     // same reset again: keep the refilled rows
        assertThat(state.generation()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM waypoints", Integer.class)).isEqualTo(1);

        statusBody = status("2026-12-16T00:00:00Z");   // reset while down
        new UniverseResetWatcher(statusClient, state, transactions).poll();
        assertThat(state.generation()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM waypoints", Integer.class)).isZero();
    }

    /** Dates move forward only: an older date than the stored one keeps the store. */
    @Test
    void anOlderResetDateThanTheStoredOneKeepsTheStore() {
        statusBody = status(NEW_RESET);
        watcher.poll();
        walkAndStoreOtherRows();

        Logger log = (Logger) LoggerFactory.getLogger(UniverseResetWatcher.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        log.addAppender(logged);
        try {
            statusBody = status(OLD_RESET);
            watcher.poll();
            watcher.poll();                                   // the same stale answer again: no second line
        } finally {
            log.detachAppender(logged);
        }

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM waypoints", Integer.class)).isEqualTo(1);
        assertThat(state.generation()).isZero();
        // Before: the older date kept the store without a word, hiding a clock or auth-service fault.
        assertThat(logged.list).filteredOn(e -> e.getLevel().toString().equals("WARN")).hasSize(1);
        assertThat(logged.list.get(0).getFormattedMessage()).contains(OLD_RESET).contains(NEW_RESET);
    }

    /** First deploy: rows stored before this feature, read before the reset, are dropped; newer ones are kept. */
    @Test
    void onFirstRunRowsOlderThanTheResetAreDroppedAndNewerOnesKept() {
        jdbc.update("INSERT INTO system_fetches (system_symbol, fetched_at) VALUES ('X1-OLD1', ?)", LONG_AGO);
        watcher.poll();                                   // reset OLD_RESET, row read before it
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM system_fetches", Integer.class)).isZero();

        jdbc.execute("DELETE FROM universe_state");
        jdbc.update("INSERT INTO system_fetches (system_symbol, fetched_at) VALUES ('X1-NEW1', ?)",
                Instant.now().toString());
        watcher.poll();                                   // row read after the reset
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM system_fetches", Integer.class)).isEqualTo(1);
        assertThat(state.resetDate()).contains(Instant.parse(OLD_RESET));
    }

    /** auth-service down, a non-200, or a status with no resetDate (mid re-registration): keep the store, never throw. */
    @Test
    void anUnreadableOrDatelessStatusKeepsTheStoreAndNeverThrows() {
        watcher.poll();
        walkAndStoreOtherRows();

        statusCode = 503;
        watcher.poll();
        statusCode = 200;
        statusBody = "{\"state\":\"resetting\"}";          // A -> absent
        watcher.poll();
        statusBody = "not json";
        watcher.poll();
        statusBody = status(OLD_RESET);                    // absent -> A again: same reset
        watcher.poll();

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM waypoints", Integer.class)).isEqualTo(1);
        assertThat(state.generation()).isZero();
    }

    /** A -> absent -> B drops once. */
    @Test
    void aResetDateReappearingAsANewOneAfterAGapDropsOnce() {
        watcher.poll();
        walkAndStoreOtherRows();
        statusBody = "{\"state\":\"resetting\"}";
        watcher.poll();
        statusBody = status(NEW_RESET);
        watcher.poll();

        assertThat(state.generation()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM waypoints", Integer.class)).isZero();
    }

    /**
     * A walk that read the game before a reset and commits after it holds old-universe rows;
     * its write is skipped, so the next walk reads again.
     */
    @Test
    void aWalkThatStraddlesAResetStoresNothing() {
        watcher.poll();
        when(spaceTradersClient.fetchWaypointsBySystem(SYSTEM, HEADER)).thenAnswer(inv -> {
            statusBody = status(NEW_RESET);
            watcher.poll();                               // the reset lands while the walk reads
            return List.of(waypoint());
        });

        waypoints.getWaypointsBySystem(SYSTEM, OPERATOR, false, HEADER);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM waypoints", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM system_fetches", Integer.class)).isZero();
        assertThat(systems.findAllKnown()).isEmpty();
    }

    /**
     * meta#510: the request's own timeout ended with the headers, so a body that never came kept
     * the poll, and with it every later poll, waiting for good.
     */
    @Test
    void aStatusBodyThatStallsFailsThatPollAndTheNextOneSeesTheReset() {
        watcher.poll();
        walkAndStoreOtherRows();
        UniverseResetWatcher polling = new UniverseResetWatcher(statusClient, state, transactions);

        Logger log = (Logger) LoggerFactory.getLogger(UniverseResetWatcher.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        log.addAppender(logged);
        CountDownLatch release = new CountDownLatch(1);
        stall = release;
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10), polling::poll);
        } finally {
            stall = null;
            release.countDown();
            log.detachAppender(logged);
        }

        assertThat(logged.list).filteredOn(e -> e.getLevel().toString().equals("WARN"))
                .singleElement().extracting(ILoggingEvent::getFormattedMessage).asString()
                .contains("not answered within 2 s");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM waypoints", Integer.class)).isEqualTo(1);

        statusBody = status(NEW_RESET);
        polling.poll();

        assertThat(state.generation()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM waypoints", Integer.class)).isZero();
    }

    /** The 64 KiB cap: an answer over it is not read as a status. */
    @Test
    void anOversizedStatusAnswerKeepsTheStore() {
        watcher.poll();
        walkAndStoreOtherRows();
        statusBody = "{\"resetDate\":\"" + NEW_RESET + "\",\"padding\":\"" + "x".repeat(70_000) + "\"}";

        assertThatThrownBy(statusClient::resetDate)
                .isInstanceOf(AuthStatusClient.UnavailableException.class)
                .hasMessage("auth-service status answer too large");
        watcher.poll();

        assertThat(state.generation()).isZero();
    }

    private void walkAndStoreOtherRows() {
        waypoints.getWaypointsBySystem(SYSTEM, OPERATOR, false, HEADER);
        jdbc.update("INSERT INTO markets (symbol, system_symbol, raw_json, fetched_at) VALUES ('X1-FQ86-A1', ?, '{}', ?)",
                SYSTEM, Instant.now().toString());
        jdbc.update("INSERT INTO shipyards (symbol, system_symbol, raw_json, fetched_at) VALUES ('X1-FQ86-A1', ?, '{}', ?)",
                SYSTEM, Instant.now().toString());
        jdbc.update("INSERT INTO construction_sites (symbol, system_symbol, raw_json, fetched_at) VALUES ('X1-FQ86-I1', ?, '{}', ?)",
                SYSTEM, Instant.now().toString());
        jdbc.update("INSERT INTO system_connections (system_symbol, connected_symbol) VALUES (?, 'X1-ZZ99')", SYSTEM);
        jdbc.update("INSERT OR REPLACE INTO gate_waypoints (system_symbol, waypoint_symbol) VALUES ('X1-ZZ99', 'X1-ZZ99-G1')");
    }

    private JsonNode waypoint() {
        try {
            return mapper.readTree("{\"symbol\":\"X1-FQ86-A1\",\"systemSymbol\":\"X1-FQ86\",\"type\":\"ASTEROID\",\"x\":1,\"y\":2}");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String status(String resetDate) {
        return "{\"state\":\"ready\",\"resetDate\":\"" + resetDate + "\"}";
    }

    private static HttpServer startStatusServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/auth/v1/status", exchange -> {
                statusCalls.incrementAndGet();
                CountDownLatch release = stall;
                if (release != null) {
                    // The headers promise a body that never comes.
                    exchange.sendResponseHeaders(200, 100);
                    exchange.getResponseBody().flush();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    exchange.close();
                    return;
                }
                byte[] body = statusBody.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(statusCode, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            // A stalled answer must not block the next request.
            server.setExecutor(STATUS_THREADS);
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path temporaryDatabase() {
        try {
            Path directory = Files.createTempDirectory("navigation-service-reset-it");
            directory.toFile().deleteOnExit();
            Path database = directory.resolve("nav.db");
            database.toFile().deleteOnExit();
            return database;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
