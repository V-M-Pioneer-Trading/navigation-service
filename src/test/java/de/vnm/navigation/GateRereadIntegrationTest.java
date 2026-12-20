package de.vnm.navigation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.exception.ApiException;
import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.repository.SystemRepository;
import de.vnm.navigation.repository.UniverseStateRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The operator's gate re-read (meta#351), with every request to the game counted. Max's bound:
 * at most 2 calls per click: 2 when the gate is charted and finished (waypoint, then gate),
 * 1 when it is uncharted or under construction, 0 when no gate is stored. Never the page walk,
 * never a system record, never a far-end record.
 */
@SpringBootTest
@AutoConfigureMockMvc
class GateRereadIntegrationTest {

    private static final Path DATABASE = temporaryDatabase();
    private static final String AUTH = TestCenter.OPERATOR_BEARER;
    private static final String SYSTEM = "X1-AA11";
    private static final String GATE = "X1-AA11-I1";
    private static final String URL = "/api/navigation/v1/systems/" + SYSTEM + "/gate/refresh";

    @DynamicPropertySource
    static void sqliteFile(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + DATABASE);
        TestCenter.register(registry);
    }

    @MockitoBean SpaceTradersClient client;
    @MockitoSpyBean SystemRepository systemRepository;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired UniverseStateRepository universe;

    private GatedFetch gated;

    @BeforeEach
    void emptyTheStore() {
        for (String table : List.of("waypoints", "system_fetches", "systems", "system_connections", "gate_waypoints")) {
            jdbc.execute("DELETE FROM " + table);
        }
        reset(client);
    }

    @AfterEach
    void closeGates() {
        if (gated != null) {
            gated.close();
        }
    }

    // ── 1: charted and finished: exactly 2 calls ───────────────────────────────────────────

    @Test
    void aChartedGateCostsExactlyTwoCalls_andReplacesConnectionsAndGateRows() throws Exception {
        systemRepository.replaceConnections(SYSTEM, List.of("X1-OLD1"));
        storeGate(SYSTEM, GATE);
        when(client.fetchWaypoint(SYSTEM, GATE, AUTH)).thenReturn(gateWaypoint(GATE, false, false));
        gateAnswers(GATE, "X1-F100-G1", "X1-F200-G1", "X1-AA11-I9");

        MockHttpServletResponse response = click();

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(body(response).toString()).isEqualTo("{\"outcome\":\"READ\",\"gate\":\"" + GATE + "\"}");
        verify(client, times(1)).fetchWaypoint(SYSTEM, GATE, AUTH);
        verify(client, times(1)).fetchJumpGate(SYSTEM, GATE, AUTH);
        verifyNoMoreInteractions(client);   // no fetchSystem, no fetchWaypointsBySystem
        assertThat(connections(SYSTEM)).containsExactly("X1-F100", "X1-F200");
        assertThat(gateRow("X1-F100")).isEqualTo("X1-F100-G1");
        assertThat(gateRow("X1-F200")).isEqualTo("X1-F200-G1");
        assertThat(count("waypoints WHERE symbol = '" + GATE + "'")).isEqualTo(1);
        assertThat(count("system_fetches")).isZero();
        assertThat(count("systems")).isZero();   // no own record, no far-end record
    }

    // ── 2: uncharted, under construction: 1 call ───────────────────────────────────────────

    @Test
    void anUnchartedGateCostsOneCall_andLeavesTheConnections() throws Exception {
        systemRepository.replaceConnections(SYSTEM, List.of("X1-OLD1"));
        storeGate(SYSTEM, GATE);
        when(client.fetchWaypoint(SYSTEM, GATE, AUTH)).thenReturn(gateWaypoint(GATE, true, false));

        MockHttpServletResponse response = click();

        assertThat(body(response).toString()).isEqualTo("{\"outcome\":\"UNCHARTED\",\"gate\":\"" + GATE + "\"}");
        verify(client, times(1)).fetchWaypoint(SYSTEM, GATE, AUTH);
        verifyNoMoreInteractions(client);
        assertThat(connections(SYSTEM)).containsExactly("X1-OLD1");
        assertThat(count("waypoints WHERE symbol = '" + GATE + "'")).isEqualTo(1);   // what the game said is stored
    }

    @Test
    void aGateUnderConstructionCostsOneCall_andLeavesTheConnections() throws Exception {
        systemRepository.replaceConnections(SYSTEM, List.of("X1-OLD1"));
        storeGate(SYSTEM, GATE);
        when(client.fetchWaypoint(SYSTEM, GATE, AUTH)).thenReturn(gateWaypoint(GATE, false, true));

        MockHttpServletResponse response = click();

        assertThat(body(response).path("outcome").asText()).isEqualTo("UNDER_CONSTRUCTION");
        verify(client, times(1)).fetchWaypoint(SYSTEM, GATE, AUTH);
        verifyNoMoreInteractions(client);
        assertThat(connections(SYSTEM)).containsExactly("X1-OLD1");
    }

    // ── 3: no stored gate: 0 calls; where the gate comes from ──────────────────────────────

    @Test
    void aSystemWithNoStoredGateCostsNoCall() throws Exception {
        MockHttpServletResponse response = click();

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(body(response).toString()).isEqualTo("{\"outcome\":\"NO_GATE\",\"gate\":null}");
        verifyNoInteractions(client);
        assertThat(count("waypoints")).isZero();
    }

    @Test
    void aGateKnownOnlyAsAFarEndRowIsReadInTwoCalls_withNoWalkMarker() throws Exception {
        storeGate(SYSTEM, GATE);   // as a first walk of a neighbour stored it: no waypoints row, no system_fetches row
        when(client.fetchWaypoint(SYSTEM, GATE, AUTH)).thenReturn(gateWaypoint(GATE, false, false));
        gateAnswers(GATE, "X1-F100-G1");

        click();

        verify(client, times(1)).fetchWaypoint(SYSTEM, GATE, AUTH);
        verify(client, times(1)).fetchJumpGate(SYSTEM, GATE, AUTH);
        verifyNoMoreInteractions(client);
        assertThat(count("waypoints WHERE symbol = '" + GATE + "'")).isEqualTo(1);
        assertThat(count("system_fetches")).isZero();
    }

    @Test
    void aGateThatIsOnlyAStoredJumpGateWaypointIsFoundToo() throws Exception {
        jdbc.update("INSERT INTO waypoints (symbol, system_symbol, type, x, y, raw_json, fetched_at) "
                + "VALUES ('X1-AA11-I2', 'X1-AA11', 'JUMP_GATE', 0, 0, '{}', '2026-01-01T00:00:00Z')");
        jdbc.update("INSERT INTO waypoints (symbol, system_symbol, type, x, y, raw_json, fetched_at) "
                + "VALUES ('X1-AA11-I3', 'X1-AA11', 'JUMP_GATE', 0, 0, '{}', '2026-01-01T00:00:00Z')");
        when(client.fetchWaypoint(SYSTEM, "X1-AA11-I2", AUTH)).thenReturn(gateWaypoint("X1-AA11-I2", false, false));
        gateAnswers("X1-AA11-I2", "X1-F100-G1");

        assertThat(body(click()).path("gate").asText()).isEqualTo("X1-AA11-I2");   // the smallest, as the list shows it

        verify(client).fetchWaypoint(SYSTEM, "X1-AA11-I2", AUTH);
        verify(client).fetchJumpGate(SYSTEM, "X1-AA11-I2", AUTH);
        verifyNoMoreInteractions(client);
    }

    @Test
    void aStoredGateTheGameNowCallsSomethingElseIsNoGate_oneCall_nothingStored() throws Exception {
        storeGate(SYSTEM, GATE);
        when(client.fetchWaypoint(SYSTEM, GATE, AUTH)).thenReturn(json(
                "{\"symbol\":\"%s\",\"type\":\"PLANET\",\"x\":0,\"y\":0,\"traits\":[],\"isUnderConstruction\":false}".formatted(GATE)));

        assertThat(body(click()).path("outcome").asText()).isEqualTo("NO_GATE");

        verify(client, times(1)).fetchWaypoint(SYSTEM, GATE, AUTH);
        verifyNoMoreInteractions(client);
        assertThat(count("waypoints")).isZero();
    }

    // ── 4: failures: nothing stored, nothing retried ───────────────────────────────────────

    @Test
    void aGateAnswering400Or404IsUnreadable_nothingStored() throws Exception {
        for (HttpStatus status : List.of(HttpStatus.BAD_REQUEST, HttpStatus.NOT_FOUND)) {
            emptyTheStore();
            systemRepository.replaceConnections(SYSTEM, List.of("X1-OLD1"));
            storeGate(SYSTEM, GATE);
            when(client.fetchWaypoint(SYSTEM, GATE, AUTH)).thenReturn(gateWaypoint(GATE, false, false));
            when(client.fetchJumpGate(SYSTEM, GATE, AUTH)).thenThrow(new ApiException(status, "no"));

            MockHttpServletResponse response = click();

            assertThat(response.getStatus()).as(status.toString()).isEqualTo(200);
            assertThat(body(response).path("outcome").asText()).isEqualTo("UNREADABLE");
            verify(client, times(1)).fetchWaypoint(SYSTEM, GATE, AUTH);
            verify(client, times(1)).fetchJumpGate(SYSTEM, GATE, AUTH);
            verifyNoMoreInteractions(client);
            assertThat(connections(SYSTEM)).containsExactly("X1-OLD1");
            assertThat(count("waypoints")).isZero();
        }
    }

    @Test
    void aFailingWaypointRead_isRelayed_oneCall_nothingStored() throws Exception {
        for (HttpStatus failure : List.of(HttpStatus.TOO_MANY_REQUESTS, HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.GATEWAY_TIMEOUT)) {
            emptyTheStore();
            systemRepository.replaceConnections(SYSTEM, List.of("X1-OLD1"));
            storeGate(SYSTEM, GATE);
            when(client.fetchWaypoint(SYSTEM, GATE, AUTH)).thenThrow(new ApiException(failure, "no"));

            assertThat(click().getStatus()).as(failure.toString()).isEqualTo(failure.value());

            verify(client, times(1)).fetchWaypoint(SYSTEM, GATE, AUTH);   // no second attempt
            verifyNoMoreInteractions(client);
            assertThat(connections(SYSTEM)).containsExactly("X1-OLD1");
            assertThat(count("waypoints")).isZero();
        }
    }

    @Test
    void aFailingGateRead_isRelayed_twoCalls_andTheWaypointAnswerIsNotStored() throws Exception {
        for (HttpStatus failure : List.of(HttpStatus.TOO_MANY_REQUESTS, HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.GATEWAY_TIMEOUT)) {
            emptyTheStore();
            systemRepository.replaceConnections(SYSTEM, List.of("X1-OLD1"));
            storeGate(SYSTEM, GATE);
            when(client.fetchWaypoint(SYSTEM, GATE, AUTH)).thenReturn(gateWaypoint(GATE, false, false));
            when(client.fetchJumpGate(SYSTEM, GATE, AUTH)).thenThrow(new ApiException(failure, "no"));

            assertThat(click().getStatus()).as(failure.toString()).isEqualTo(failure.value());

            verify(client, times(1)).fetchWaypoint(SYSTEM, GATE, AUTH);
            verify(client, times(1)).fetchJumpGate(SYSTEM, GATE, AUTH);
            verifyNoMoreInteractions(client);
            assertThat(connections(SYSTEM)).containsExactly("X1-OLD1");
            assertThat(count("waypoints")).isZero();   // all or nothing
        }
    }

    @Test
    void aMalformedSystemSymbolIs400_andCostsNothing() throws Exception {
        assertThat(mvc.perform(withAuth(post("/api/navigation/v1/systems/bad%20symbol/gate/refresh")))
                .andReturn().getResponse().getStatus()).isEqualTo(400);
        verifyNoInteractions(client);
    }

    // ── 5: concurrency ─────────────────────────────────────────────────────────────────────

    @Test
    void twoConcurrentClicksCostTwoCallsInTotal_notFour() throws Exception {
        gated = new GatedFetch();
        storeGate(SYSTEM, GATE);
        JsonNode answer = gateWaypoint(GATE, false, false);
        when(client.fetchWaypoint(SYSTEM, GATE, AUTH)).thenAnswer(inv -> gated.hold(() -> answer));
        gateAnswers(GATE, "X1-F100-G1");

        Future<MockHttpServletResponse> leader = gated.leader(this::click);
        Future<MockHttpServletResponse> follower = gated.follower(this::click);
        gated.awaitFollowers(1);
        gated.release();

        assertThat(leader.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        assertThat(body(follower.get(10, TimeUnit.SECONDS)).path("outcome").asText()).isEqualTo("READ");
        verify(client, times(1)).fetchWaypoint(SYSTEM, GATE, AUTH);
        verify(client, times(1)).fetchJumpGate(SYSTEM, GATE, AUTH);
        verifyNoMoreInteractions(client);
    }

    @Test
    void aClickWhileAFirstWalkRunsWaitsForIt_thenFindsTheGateTheWalkStored() throws Exception {
        gated = new GatedFetch();
        JsonNode theGate = gateWaypoint(GATE, false, false);
        when(client.fetchWaypointsBySystem(eq(SYSTEM), any())).thenAnswer(inv -> gated.hold(() -> List.of(theGate)));
        when(client.fetchSystem(eq(SYSTEM), any())).thenReturn(json(
                "{\"symbol\":\"X1-AA11\",\"type\":\"RED_STAR\",\"x\":1,\"y\":2}"));
        when(client.fetchWaypoint(SYSTEM, GATE, AUTH)).thenReturn(theGate);
        gateAnswers(GATE, "X1-F100-G1");
        // the system record read of the far end: the walk's own business, not the click's
        when(client.fetchSystem(eq("X1-F100"), any())).thenReturn(json(
                "{\"symbol\":\"X1-F100\",\"type\":\"NEBULA\",\"x\":5,\"y\":5}"));

        Future<MockHttpServletResponse> walker = gated.leader(
                () -> mvc.perform(withAuth(get("/api/navigation/v1/systems/" + SYSTEM + "/waypoints"))).andReturn().getResponse());
        Future<MockHttpServletResponse> reread = gated.follower(this::click);
        gated.awaitFollowers(1);
        verify(client, never()).fetchWaypoint(any(), any(), any());   // waiting, nothing sent
        gated.release();

        assertThat(walker.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        assertThat(body(reread.get(10, TimeUnit.SECONDS)).path("outcome").asText()).isEqualTo("READ");   // not NO_GATE
        verify(client, times(1)).fetchWaypoint(SYSTEM, GATE, AUTH);
        verify(client, times(2)).fetchJumpGate(SYSTEM, GATE, AUTH);   // one for the walk, one for the click
    }

    // ── 6: a reset between the reads and the write ─────────────────────────────────────────

    @Test
    void aUniverseResetBetweenTheReadsAndTheWriteIs409_andStoresNothing() throws Exception {
        systemRepository.replaceConnections(SYSTEM, List.of("X1-OLD1"));
        storeGate(SYSTEM, GATE);
        when(client.fetchWaypoint(SYSTEM, GATE, AUTH)).thenReturn(gateWaypoint(GATE, false, false));
        JsonNode listed = json("{\"symbol\":\"%s\",\"connections\":[\"X1-F100-G1\"]}".formatted(GATE));
        when(client.fetchJumpGate(SYSTEM, GATE, AUTH)).thenAnswer(inv -> {
            universe.save(Instant.now(), universe.generation() + 1);   // the watcher's drop landed meanwhile
            return listed;
        });

        MockHttpServletResponse response = click();

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains("reset");
        assertThat(connections(SYSTEM)).containsExactly("X1-OLD1");
        assertThat(count("waypoints")).isZero();
        assertThat(gateRow("X1-F100")).isNull();
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────

    private MockHttpServletResponse click() throws Exception {
        return mvc.perform(withAuth(post(URL))).andReturn().getResponse();
    }

    private static MockHttpServletRequestBuilder withAuth(MockHttpServletRequestBuilder request) {
        return request.header("Authorization", AUTH);
    }

    private JsonNode body(MockHttpServletResponse response) throws Exception {
        return mapper.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private void storeGate(String system, String gate) {
        systemRepository.upsertGateWaypoints(Map.of(system, gate));
    }

    private List<String> connections(String system) {
        return jdbc.queryForList("SELECT connected_symbol FROM system_connections WHERE system_symbol = ? ORDER BY 1",
                String.class, system);
    }

    private String gateRow(String system) {
        return jdbc.query("SELECT waypoint_symbol FROM gate_waypoints WHERE system_symbol = ?",
                rs -> rs.next() ? rs.getString(1) : null, system);
    }

    private int count(String fromAndWhere) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fromAndWhere, Integer.class);
    }

    private void gateAnswers(String gate, String... connections) throws Exception {
        String quoted = String.join(",", java.util.Arrays.stream(connections).map(c -> "\"" + c + "\"").toList());
        when(client.fetchJumpGate(eq(SYSTEM), eq(gate), any())).thenReturn(
                json("{\"symbol\":\"%s\",\"connections\":[%s]}".formatted(gate, quoted)));
    }

    private JsonNode gateWaypoint(String symbol, boolean uncharted, boolean underConstruction) {
        return json("{\"symbol\":\"%s\",\"type\":\"JUMP_GATE\",\"x\":0,\"y\":0,\"traits\":%s,\"isUnderConstruction\":%s}"
                .formatted(symbol, uncharted ? "[{\"symbol\":\"UNCHARTED\"}]" : "[]", underConstruction));
    }

    private JsonNode json(String text) {
        try {
            return mapper.readTree(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path temporaryDatabase() {
        try {
            Path directory = Files.createTempDirectory("navigation-service-gate-reread");
            directory.toFile().deleteOnExit();
            Path database = directory.resolve("nav.db");
            database.toFile().deleteOnExit();
            return database;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
