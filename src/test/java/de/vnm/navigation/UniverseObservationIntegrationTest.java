package de.vnm.navigation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.repository.UniverseStateRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * What a scan or chart answer does to the stored universe data (meta#344), against a real
 * SQLite file. The game client is a mock no test may touch: the route stores what the
 * caller's own game call already answered and costs the game nothing.
 */
@SpringBootTest
@AutoConfigureMockMvc
class UniverseObservationIntegrationTest {

    private static final Path DATABASE = temporaryDatabase();
    private static final String ROUTE = "/api/navigation/v1/universe/observations";
    private static final String NOW = "2026-12-20T10:00:00Z";

    @DynamicPropertySource
    static void sqliteFile(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + DATABASE);
        TestCenter.register(registry);
    }

    @MockitoBean SpaceTradersClient spaceTradersClient;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired UniverseStateRepository state;

    @BeforeEach
    void emptyTheStore() {
        for (String table : List.of("waypoints", "system_fetches", "systems", "system_connections",
                "gate_waypoints", "universe_state")) {
            jdbc.execute("DELETE FROM " + table);
        }
    }

    // ── scan-systems ────────────────────────────────────────────────────────────────

    @Test
    void scanSystems_storesNewSystemsAndKeepsExistingOnes() throws Exception {
        jdbc.update("INSERT INTO systems (symbol, type, x, y, fetched_at) VALUES ('X1-AA11','RED_STAR',1,2,'2026-01-01T00:00:00Z')");

        send("scan-systems", """
                {"cooldown":{},"systems":[
                  {"symbol":"X1-AA11","sectorSymbol":"X1","type":"BLUE_STAR","x":99,"y":99,"distance":3},
                  {"symbol":"X1-BB22","sectorSymbol":"X1","type":"NEBULA","x":-4,"y":7,"distance":5}]}""", NOW)
                .andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("SELECT type || x || y FROM systems WHERE symbol='X1-AA11'", String.class))
                .isEqualTo("RED_STAR12");
        assertThat(jdbc.queryForObject("SELECT type || ',' || x || ',' || y FROM systems WHERE symbol='X1-BB22'", String.class))
                .isEqualTo("NEBULA,-4,7");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM system_fetches", Integer.class)).isZero();
        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void scanSystems_showsUpInTheKnownSystemsList() throws Exception {
        send("scan-systems", """
                {"systems":[{"symbol":"X1-BB22","type":"NEBULA","x":-4,"y":7}]}""", NOW).andExpect(status().isNoContent());

        mvc.perform(get("/api/navigation/v1/systems"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"data\":[{\"symbol\":\"X1-BB22\",\"type\":\"NEBULA\",\"charted\":false}]}"));
        verifyNoInteractions(spaceTradersClient);
    }

    // ── scan-waypoints ──────────────────────────────────────────────────────────────

    @Test
    void scanWaypoints_overlaysAnExistingRowAndKeepsWhatTheScanDoesNotCarry() throws Exception {
        store("X1-AA11-A1", """
                {"symbol":"X1-AA11-A1","type":"PLANET","systemSymbol":"X1-AA11","x":1,"y":2,
                 "orbitals":[],"traits":[{"symbol":"MARKETPLACE"}],"modifiers":[{"symbol":"STRIPPED"}],
                 "orbits":"X1-AA11-A0","isUnderConstruction":false,"chart":{"submittedBy":"ME"},"faction":{"symbol":"COSMIC"}}""");

        send("scan-waypoints", """
                {"waypoints":[{"symbol":"X1-AA11-A1","type":"PLANET","systemSymbol":"X1-AA11","x":1,"y":2,
                  "orbitals":[{"symbol":"X1-AA11-A2"}],"traits":[{"symbol":"MARKETPLACE"},{"symbol":"SHIPYARD"}]}]}""", NOW)
                .andExpect(status().isNoContent());

        JsonNode row = stored("X1-AA11-A1");
        assertThat(row.path("traits").toString()).isEqualTo("[{\"symbol\":\"MARKETPLACE\"},{\"symbol\":\"SHIPYARD\"}]");
        assertThat(row.path("orbitals").toString()).isEqualTo("[{\"symbol\":\"X1-AA11-A2\"}]");
        assertThat(row.path("modifiers").toString()).isEqualTo("[{\"symbol\":\"STRIPPED\"}]");
        assertThat(row.path("orbits").asText()).isEqualTo("X1-AA11-A0");
        assertThat(row.path("isUnderConstruction").asBoolean(true)).isFalse();
        assertThat(row.path("chart").path("submittedBy").asText()).isEqualTo("ME");
        assertThat(row.path("faction").path("symbol").asText()).isEqualTo("COSMIC");
        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void scanWaypoints_takesChartAndFactionWhenTheScanCarriesThem() throws Exception {
        store("X1-AA11-A1", """
                {"symbol":"X1-AA11-A1","type":"PLANET","systemSymbol":"X1-AA11","x":1,"y":2,"traits":[{"symbol":"UNCHARTED"}]}""");

        send("scan-waypoints", """
                {"waypoints":[{"symbol":"X1-AA11-A1","type":"PLANET","systemSymbol":"X1-AA11","x":1,"y":2,
                  "traits":[{"symbol":"MARKETPLACE"}],"chart":{"submittedBy":"YOU"},"faction":{"symbol":"VOID"}}]}""", NOW)
                .andExpect(status().isNoContent());

        JsonNode row = stored("X1-AA11-A1");
        assertThat(row.path("traits").toString()).isEqualTo("[{\"symbol\":\"MARKETPLACE\"}]");
        assertThat(row.path("chart").path("submittedBy").asText()).isEqualTo("YOU");
        assertThat(row.path("faction").path("symbol").asText()).isEqualTo("VOID");
    }

    /** Before: a scan replaced the traits and dropped UNCHARTED, which would disable Chart for good. */
    @Test
    void scanWaypoints_keepsUnchartedWhenTheScanCarriesNoChart() throws Exception {
        store("X1-AA11-A1", """
                {"symbol":"X1-AA11-A1","type":"PLANET","systemSymbol":"X1-AA11","x":1,"y":2,
                 "traits":[{"symbol":"UNCHARTED","name":"Uncharted"}]}""");

        send("scan-waypoints", """
                {"waypoints":[{"symbol":"X1-AA11-A1","type":"PLANET","systemSymbol":"X1-AA11","x":1,"y":2,"traits":[]}]}""", NOW)
                .andExpect(status().isNoContent());

        JsonNode row = stored("X1-AA11-A1");
        assertThat(row.path("traits").toString()).contains("UNCHARTED");
        assertThat(row.has("chart")).isFalse();
    }

    @Test
    void scanWaypoints_neverInsertsAnAbsentWaypoint() throws Exception {
        send("scan-waypoints", """
                {"waypoints":[{"symbol":"X1-AA11-A1","type":"PLANET","systemSymbol":"X1-AA11","x":1,"y":2,"traits":[]}]}""", NOW)
                .andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM waypoints", Integer.class)).isZero();
    }

    @Test
    void scanWaypoints_neverTouchesSystemFetches() throws Exception {
        store("X1-AA11-A1", "{\"symbol\":\"X1-AA11-A1\",\"type\":\"PLANET\",\"systemSymbol\":\"X1-AA11\",\"x\":1,\"y\":2,\"traits\":[]}");

        send("scan-waypoints", """
                {"waypoints":[{"symbol":"X1-AA11-A1","type":"MOON","systemSymbol":"X1-AA11","x":5,"y":6,"traits":[]}]}""", NOW)
                .andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM system_fetches", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT type || x || y FROM waypoints", String.class)).isEqualTo("MOON56");
    }

    // ── chart ───────────────────────────────────────────────────────────────────────

    @Test
    void chart_upsertsTheFullWaypointOverAStoredOne() throws Exception {
        store("X1-AA11-A1", "{\"symbol\":\"X1-AA11-A1\",\"type\":\"PLANET\",\"systemSymbol\":\"X1-AA11\",\"x\":1,\"y\":2,\"traits\":[{\"symbol\":\"UNCHARTED\"}]}");

        send("chart", chartData("X1-AA11-A1", "X1-AA11-A1"), NOW).andExpect(status().isNoContent());

        JsonNode row = stored("X1-AA11-A1");
        assertThat(row.path("traits").toString()).isEqualTo("[{\"symbol\":\"MARKETPLACE\"}]");
        assertThat(row.path("chart").path("submittedBy").asText()).isEqualTo("ME");
        assertThat(jdbc.queryForObject("SELECT system_symbol FROM waypoints WHERE symbol='X1-AA11-A1'", String.class))
                .isEqualTo("X1-AA11");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM system_fetches", Integer.class)).isZero();
        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void chart_insertsAnAbsentWaypoint() throws Exception {
        send("chart", chartData("X1-AA11-A1", "X1-AA11-A1"), NOW).andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM waypoints", Integer.class)).isEqualTo(1);
        mvc.perform(get("/api/navigation/v1/waypoints/X1-AA11-A1"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"symbol\":\"X1-AA11-A1\",\"type\":\"PLANET\"}"));
        verifyNoInteractions(spaceTradersClient);
    }

    // ── reset guard ─────────────────────────────────────────────────────────────────

    @Test
    void anAnswerReceivedBeforeTheResetIsDropped() throws Exception {
        state.save(Instant.parse("2026-12-20T09:00:00Z"), 1);

        send("chart", chartData("X1-AA11-A1", "X1-AA11-A1"), "2026-12-20T08:59:59Z").andExpect(status().isNoContent());
        send("scan-systems", "{\"systems\":[{\"symbol\":\"X1-BB22\",\"type\":\"NEBULA\",\"x\":1,\"y\":2}]}",
                "2026-12-20T08:00:00Z").andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM waypoints", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM systems", Integer.class)).isZero();
    }

    @Test
    void anAnswerReceivedAfterTheResetIsStored() throws Exception {
        state.save(Instant.parse("2026-12-20T09:00:00Z"), 1);

        send("chart", chartData("X1-AA11-A1", "X1-AA11-A1"), NOW).andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM waypoints", Integer.class)).isEqualTo(1);
    }

    // ── 400s: all or nothing ────────────────────────────────────────────────────────

    @Test
    void anUnknownKindIs400() throws Exception {
        send("jump", "{}", NOW).andExpect(status().isBadRequest());
    }

    @Test
    void aBadReceivedAtIs400() throws Exception {
        send("chart", chartData("X1-AA11-A1", "X1-AA11-A1"), "yesterday").andExpect(status().isBadRequest());

        mvc.perform(post(ROUTE).header("Authorization", TestCenter.FLEET_CONTROL_BEARER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kind\":\"chart\",\"data\":" + chartData("X1-AA11-A1", "X1-AA11-A1") + "}"))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM waypoints", Integer.class)).isZero();
    }

    @Test
    void aBodyThatIsNotJsonIs400() throws Exception {
        mvc.perform(post(ROUTE).header("Authorization", TestCenter.FLEET_CONTROL_BEARER)
                        .contentType(MediaType.APPLICATION_JSON).content("{nope"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void oneBadElementRejectsTheWholeScan() throws Exception {
        store("X1-AA11-A1", "{\"symbol\":\"X1-AA11-A1\",\"type\":\"PLANET\",\"systemSymbol\":\"X1-AA11\",\"x\":1,\"y\":2,\"traits\":[]}");

        send("scan-waypoints", """
                {"waypoints":[
                  {"symbol":"X1-AA11-A1","type":"MOON","systemSymbol":"X1-AA11","x":5,"y":6,"traits":[]},
                  {"symbol":"X1-AA11-A2","type":"MOON","systemSymbol":"X1-ZZ99","x":5,"y":6,"traits":[]}]}""", NOW)
                .andExpect(status().isBadRequest());

        assertThat(jdbc.queryForObject("SELECT type FROM waypoints", String.class)).isEqualTo("PLANET");
    }

    @Test
    void symbolsWithDelimitersAreRejected() throws Exception {
        send("scan-systems", "{\"systems\":[{\"symbol\":\"X1/../AA\",\"type\":\"NEBULA\",\"x\":1,\"y\":2}]}", NOW)
                .andExpect(status().isBadRequest());
        send("scan-systems", "{\"systems\":[{\"symbol\":\"\",\"type\":\"NEBULA\",\"x\":1,\"y\":2}]}", NOW)
                .andExpect(status().isBadRequest());
    }

    @Test
    void nonIntegerPositionsAreRejected() throws Exception {
        send("scan-systems", "{\"systems\":[{\"symbol\":\"X1-AA11\",\"type\":\"NEBULA\",\"x\":1.5,\"y\":2}]}", NOW)
                .andExpect(status().isBadRequest());
        send("scan-systems", "{\"systems\":[{\"symbol\":\"X1-AA11\",\"type\":\"NEBULA\",\"x\":\"1\",\"y\":2}]}", NOW)
                .andExpect(status().isBadRequest());
        send("scan-systems", "{\"systems\":[{\"symbol\":\"X1-AA11\",\"type\":\"NEBULA\",\"y\":2}]}", NOW)
                .andExpect(status().isBadRequest());
    }

    @Test
    void aWaypointWhoseSystemDoesNotMatchItsSymbolIsRejected() throws Exception {
        send("chart", chartData("X1-AA11-A1", "X1-AA11-A1").replace("\"systemSymbol\":\"X1-AA11\"", "\"systemSymbol\":\"X1-BB22\""), NOW)
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM waypoints", Integer.class)).isZero();
    }

    @Test
    void aChartWhoseTransactionNamesAnotherWaypointIsRejected() throws Exception {
        send("chart", chartData("X1-AA11-A1", "X1-AA11-A9"), NOW).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM waypoints", Integer.class)).isZero();
    }

    @Test
    void aMissingListOrWaypointIs400() throws Exception {
        send("scan-systems", "{}", NOW).andExpect(status().isBadRequest());
        send("scan-waypoints", "{\"waypoints\":{}}", NOW).andExpect(status().isBadRequest());
        send("chart", "{\"transaction\":{\"waypointSymbol\":\"X1-AA11-A1\"}}", NOW).andExpect(status().isBadRequest());
    }

    @Test
    void moreThanAThousandElementsIs400() throws Exception {
        String systems = IntStream.range(0, 1001)
                .mapToObj(i -> "{\"symbol\":\"X1-S" + i + "\",\"type\":\"NEBULA\",\"x\":1,\"y\":2}")
                .collect(Collectors.joining(","));

        send("scan-systems", "{\"systems\":[" + systems + "]}", NOW).andExpect(status().isBadRequest());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM systems", Integer.class)).isZero();
    }

    @Test
    void aBodyOverTheSizeCapIs413() throws Exception {
        String padding = "x".repeat(1_100_000);

        send("scan-systems", "{\"systems\":[],\"padding\":\"" + padding + "\"}", NOW)
                .andExpect(status().isPayloadTooLarge());
    }

    // ── who may call ────────────────────────────────────────────────────────────────

    @Test
    void withoutTheFleetControlScopeNothingIsStored() throws Exception {
        String body = body("chart", chartData("X1-AA11-A1", "X1-AA11-A1"), NOW);

        mvc.perform(post(ROUTE).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());
        mvc.perform(post(ROUTE).header("Authorization", TestCenter.OPERATOR_BEARER)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM waypoints", Integer.class)).isZero();
        verifyNoInteractions(spaceTradersClient);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────

    private static String chartData(String waypoint, String transactionWaypoint) {
        return """
                {"chart":{"waypointSymbol":"%s","submittedBy":"ME"},
                 "waypoint":{"symbol":"%s","type":"PLANET","systemSymbol":"X1-AA11","x":1,"y":2,
                   "orbitals":[],"traits":[{"symbol":"MARKETPLACE"}],"chart":{"submittedBy":"ME"}},
                 "transaction":{"waypointSymbol":"%s","shipSymbol":"S-1","totalPrice":10},
                 "agent":{"symbol":"ME"}}""".formatted(waypoint, waypoint, transactionWaypoint);
    }

    private static String body(String kind, String data, String receivedAt) {
        return "{\"kind\":\"" + kind + "\",\"data\":" + data + ",\"receivedAt\":\"" + receivedAt + "\"}";
    }

    private ResultActions send(String kind, String data, String receivedAt) throws Exception {
        return mvc.perform(post(ROUTE).header("Authorization", TestCenter.FLEET_CONTROL_BEARER)
                .contentType(MediaType.APPLICATION_JSON).content(body(kind, data, receivedAt)));
    }

    private void store(String symbol, String rawJson) {
        jdbc.update("INSERT INTO waypoints (symbol, system_symbol, type, x, y, raw_json, fetched_at) VALUES (?,?,?,?,?,?,?)",
                symbol, symbol.substring(0, symbol.lastIndexOf('-')), "PLANET", 1, 2, rawJson, "2026-01-01T00:00:00Z");
    }

    private JsonNode stored(String symbol) throws Exception {
        return mapper.readTree(jdbc.queryForObject("SELECT raw_json FROM waypoints WHERE symbol = ?", String.class, symbol));
    }

    private static Path temporaryDatabase() {
        try {
            Path directory = Files.createTempDirectory("navigation-service-observations");
            directory.toFile().deleteOnExit();
            Path database = directory.resolve("nav.db");
            database.toFile().deleteOnExit();
            return database;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
