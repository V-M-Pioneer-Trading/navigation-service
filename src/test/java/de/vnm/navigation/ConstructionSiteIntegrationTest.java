package de.vnm.navigation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.exception.ApiException;
import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.repository.UniverseStateRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Construction sites (meta#520) against a real SQLite file, every game request counted: the
 * stored read never calls the game, a supply's hand-over and the operator's refresh write the
 * site, and a finished site is no longer under construction.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ConstructionSiteIntegrationTest {

    private static final Path DATABASE = temporaryDatabase();
    private static final String SYSTEM = "X1-AA11";
    private static final String GATE = "X1-AA11-I1";
    private static final String READ = "/api/navigation/v1/waypoints/" + GATE + "/construction";
    private static final String REFRESH = READ + "/refresh";
    private static final String OBSERVE = "/api/navigation/v1/universe/observations";
    private static final String NOW = "2026-12-20T10:00:00Z";

    @DynamicPropertySource
    static void sqliteFile(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + DATABASE);
        TestCenter.register(registry);
    }

    @MockitoBean SpaceTradersClient client;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired UniverseStateRepository universe;

    private GatedFetch gated;

    @BeforeEach
    void emptyTheStore() {
        for (String table : List.of("waypoints", "system_fetches", "systems", "system_connections",
                "gate_waypoints", "construction_sites", "universe_state")) {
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

    // ── the stored read ─────────────────────────────────────────────────────────────

    @Test
    void aSiteNobodyReadIsNotStoredForAVisitorAndForASignedInCallerAndCallsNothing() throws Exception {
        storeWaypoint(true);

        for (String bearer : new String[] {null, TestCenter.OPERATOR_BEARER}) {
            MockHttpServletResponse response = read(bearer);
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getContentAsString()).isEqualTo("{\"symbol\":\"" + GATE + "\",\"site\":null}");
        }
        verifyNoInteractions(client);
    }

    @Test
    void aMalformedSymbolIs400() throws Exception {
        mvc.perform(get("/api/navigation/v1/waypoints/NOPE/construction"))
                .andExpect(r -> assertThat(r.getResponse().getStatus()).isEqualTo(400));
        verifyNoInteractions(client);
    }

    // ── the hand-over ───────────────────────────────────────────────────────────────

    @Test
    void aSupplyAnswerStoresEveryMaterialAndWhenItWasReadAndAVisitorSeesIt() throws Exception {
        handOver(site(false, 1600, 40), NOW).andExpect(r -> assertThat(r.getResponse().getStatus()).isEqualTo(204));

        JsonNode body = json(read(null));
        assertThat(body.path("symbol").asText()).isEqualTo(GATE);
        assertThat(body.path("site").path("isComplete").asBoolean(true)).isFalse();
        assertThat(body.path("site").path("readAt").asText()).isEqualTo(NOW);
        assertThat(body.path("site").path("materials").toString()).isEqualTo(
                "[{\"tradeSymbol\":\"FAB_MATS\",\"required\":1600,\"fulfilled\":40},"
                        + "{\"tradeSymbol\":\"ADVANCED_CIRCUITRY\",\"required\":400,\"fulfilled\":0}]");
        verifyNoInteractions(client);
    }

    @Test
    void aReceivedAtAheadOfOurClockIsTakenAsNow() throws Exception {
        handOver(site(false, 1600, 40), "2999-01-01T00:00:00Z");

        Instant readAt = Instant.parse(json(read(null)).path("site").path("readAt").asText());
        assertThat(readAt).isBeforeOrEqualTo(Instant.now());
    }

    @Test
    void aBadElementIs400AndStoresNothing() throws Exception {
        String good = site(false, 1600, 40);
        for (String bad : List.of(
                good.replace("\"fulfilled\":40", "\"fulfilled\":\"40\""),
                good.replace("\"fulfilled\":40", "\"fulfilled\":-1"),
                good.replace("\"required\":400", "\"required\":1.5"),
                good.replace("\"tradeSymbol\":\"FAB_MATS\"", "\"tradeSymbol\":\"FAB/MATS\""),
                good.replace("\"tradeSymbol\":\"FAB_MATS\"", "\"tradeSymbol\":7"),
                good.replace("\"isComplete\":false", "\"other\":false"),
                good.replace("\"isComplete\":false", "\"isComplete\":\"false\""),
                good.replace("\"symbol\":\"" + GATE + "\"", "\"symbol\":\"a/b\""),
                good.replace("\"materials\":[", "\"materials\":[7,"),
                good.replace("\"materials\"", "\"goods\""),
                "{\"cargo\":{}}")) {
            handOver(bad, NOW).andExpect(r -> assertThat(r.getResponse().getStatus()).as(bad).isEqualTo(400));
        }
        assertThat(sites()).isZero();
    }

    @Test
    void crossedAnswersLeaveTheHigherStateInBothOrders() throws Exception {
        String lower = site(false, 1600, 40);
        String higher = site(false, 1600, 80);

        handOver(higher, NOW);
        handOver(lower, "2026-12-20T10:00:05Z");
        assertThat(fulfilled()).isEqualTo(80);
        assertThat(json(read(null)).path("site").path("readAt").asText()).isEqualTo(NOW);

        jdbc.execute("DELETE FROM construction_sites");
        handOver(lower, "2026-12-20T10:00:05Z");
        handOver(higher, NOW);
        assertThat(fulfilled()).isEqualTo(80);

        handOver(site(true, 1600, 1600), NOW);
        handOver(site(false, 1600, 1600), NOW);
        assertThat(json(read(null)).path("site").path("isComplete").asBoolean()).isTrue();
    }

    @Test
    void anAnswerFromBeforeTheResetIsDropped() throws Exception {
        universe.save(Instant.parse("2026-12-20T09:00:00Z"), 1);

        handOver(site(false, 1600, 40), "2026-12-20T08:59:59Z")
                .andExpect(r -> assertThat(r.getResponse().getStatus()).isEqualTo(204));

        assertThat(sites()).isZero();
    }

    // ── a finished site ─────────────────────────────────────────────────────────────

    @Test
    void theLastDeliveryEndsTheConstructionInBothReadsAndChangesNothingElse() throws Exception {
        storeWaypoint(true);
        jdbc.update("INSERT INTO system_fetches (system_symbol, fetched_at) VALUES (?, ?)", SYSTEM, NOW);
        String before = row();

        handOver(site(true, 1600, 1600), NOW);

        assertThat(row()).isEqualTo(before.replace("\"isUnderConstruction\":true", "\"isUnderConstruction\":false"));
        mvc.perform(get("/api/navigation/v1/waypoints/" + GATE)).andExpect(r -> assertThat(
                json(r.getResponse()).path("isUnderConstruction").asBoolean(true)).isFalse());
        mvc.perform(get("/api/navigation/v1/systems/" + SYSTEM + "/waypoints")).andExpect(r -> assertThat(
                json(r.getResponse()).path("data").get(0).path("isUnderConstruction").asBoolean(true)).isFalse());
        verifyNoInteractions(client);
    }

    @Test
    void anAbsentWaypointIsNotInsertedByAFinishedSite() throws Exception {
        handOver(site(true, 1600, 1600), NOW);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM waypoints", Integer.class)).isZero();
    }

    @Test
    void aWalkThatReadBeforeTheLastDeliveryDoesNotFlipItBack() throws Exception {
        storeWaypoint(true);
        gated = new GatedFetch();
        List<JsonNode> pages = List.of(waypoint(true));
        when(client.fetchWaypointsBySystem(any(), any())).thenAnswer(inv -> gated.hold(() -> pages));
        when(client.fetchSystem(any(), any())).thenThrow(new ApiException(HttpStatus.NOT_FOUND, "no record"));
        Future<?> walk = gated.leader(() -> mvc.perform(get("/api/navigation/v1/systems/" + SYSTEM + "/waypoints?forceRefresh=true")
                .header("Authorization", TestCenter.OPERATOR_BEARER)).andReturn());

        handOver(site(true, 1600, 1600), NOW);
        gated.release();
        walk.get(30, TimeUnit.SECONDS);

        assertThat(row()).contains("\"isUnderConstruction\":false");
    }

    @Test
    void aStoredWaypointThatIsFinishedMakesTheStoredSiteReadComplete() throws Exception {
        storeWaypoint(true);
        handOver(site(false, 1600, 40), NOW);
        when(client.fetchWaypoint(any(), any(), any())).thenReturn(waypoint(false));

        mvc.perform(post("/api/navigation/v1/waypoints/" + GATE + "/refresh")
                .header("Authorization", TestCenter.OPERATOR_BEARER));

        assertThat(json(read(null)).path("site").path("isComplete").asBoolean()).isTrue();
        assertThat(fulfilled()).isEqualTo(40);
    }

    // ── the operator's refresh ──────────────────────────────────────────────────────

    @Test
    void refreshMakesOneCallStoresTheSiteAndAnswersIt() throws Exception {
        storeWaypoint(true);
        when(client.fetchConstruction(SYSTEM, GATE, TestCenter.OPERATOR_BEARER)).thenReturn(data(false, 40));

        MockHttpServletResponse response = refresh(TestCenter.OPERATOR_BEARER);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response)).isEqualTo(json(read(null)));
        assertThat(fulfilled()).isEqualTo(40);
        verify(client).fetchConstruction(SYSTEM, GATE, TestCenter.OPERATOR_BEARER);
        verifyNoMoreInteractions(client);
    }

    @Test
    void refreshMayLowerAStoredNumber() throws Exception {
        handOver(site(true, 1600, 1600), NOW);
        when(client.fetchConstruction(any(), any(), any())).thenReturn(data(false, 40));

        refresh(TestCenter.OPERATOR_BEARER);

        assertThat(fulfilled()).isEqualTo(40);
        assertThat(json(read(null)).path("site").path("isComplete").asBoolean(true)).isFalse();
    }

    @Test
    void aRefreshThatFindsTheSiteCompleteEndsTheConstruction() throws Exception {
        storeWaypoint(true);
        when(client.fetchConstruction(any(), any(), any())).thenReturn(data(true, 1600));

        refresh(TestCenter.OPERATOR_BEARER);

        assertThat(row()).contains("\"isUnderConstruction\":false");
    }

    @Test
    void aHandOverStoredWhileTheRefreshReadIsNotLowered() throws Exception {
        storeWaypoint(true);
        handOver(site(false, 1600, 40), NOW);
        gated = new GatedFetch();
        JsonNode answer = data(false, 40);
        when(client.fetchConstruction(any(), any(), any())).thenAnswer(inv -> gated.hold(() -> answer));
        Future<MockHttpServletResponse> click = gated.leader(() -> refresh(TestCenter.OPERATOR_BEARER));

        handOver(site(false, 1600, 80), NOW);
        gated.release();

        assertThat(json(click.get(30, TimeUnit.SECONDS)).path("site").path("materials").get(0).path("fulfilled").asInt())
                .isEqualTo(80);
        assertThat(fulfilled()).isEqualTo(80);
    }

    @Test
    void refreshOfAFinishedWaypointMakesNoCall() throws Exception {
        storeWaypoint(false);

        assertThat(refresh(TestCenter.OPERATOR_BEARER).getStatus()).isEqualTo(409);
        verifyNoInteractions(client);
    }

    @Test
    void twoRefreshesAtOnceShareOneCall() throws Exception {
        storeWaypoint(true);
        gated = new GatedFetch();
        JsonNode answer = data(false, 40);
        when(client.fetchConstruction(any(), any(), any())).thenAnswer(inv -> gated.hold(() -> answer));
        Future<MockHttpServletResponse> first = gated.leader(() -> refresh(TestCenter.OPERATOR_BEARER));
        Future<MockHttpServletResponse> second = gated.follower(() -> refresh(TestCenter.OPERATOR_BEARER));
        gated.awaitFollowers(1);
        gated.release();

        assertThat(first.get(30, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        assertThat(second.get(30, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        verify(client, times(1)).fetchConstruction(any(), any(), any());
    }

    @Test
    void theGamesRefusalIsRelayedAndStoresNothing() throws Exception {
        when(client.fetchConstruction(any(), any(), any()))
                .thenThrow(new ApiException(HttpStatus.BAD_REQUEST, "Waypoint is not under construction."));

        MockHttpServletResponse response = refresh(TestCenter.OPERATOR_BEARER);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("Waypoint is not under construction.");
        assertThat(sites()).isZero();
    }

    @Test
    void anUnusableGameAnswerIs502AndStoresNothing() throws Exception {
        when(client.fetchConstruction(any(), any(), any())).thenReturn(mapper.readTree("{\"symbol\":\"" + GATE + "\"}"));

        assertThat(refresh(TestCenter.OPERATOR_BEARER).getStatus()).isEqualTo(502);
        assertThat(sites()).isZero();
    }

    @Test
    void refreshNeedsTheScope() throws Exception {
        assertThat(refresh(TestCenter.FLEET_CONTROL_BEARER).getStatus()).isEqualTo(403);
        verifyNoInteractions(client);
    }

    @Test
    void aResetDuringARefreshIs409AndStoresNothing() throws Exception {
        when(client.fetchConstruction(any(), any(), any())).thenAnswer(inv -> {
            universe.save(Instant.now(), universe.generation() + 1);
            return data(false, 40);
        });

        assertThat(refresh(TestCenter.OPERATOR_BEARER).getStatus()).isEqualTo(409);
        assertThat(sites()).isZero();
    }

    // ── an old database ─────────────────────────────────────────────────────────────

    @Test
    void aDatabaseWithoutTheTableGetsItAtStartAndKeepsItsRows() {
        storeWaypoint(true);
        jdbc.execute("DROP TABLE construction_sites");

        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);

        assertThat(sites()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM waypoints", Integer.class)).isEqualTo(1);
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────

    private static String site(boolean complete, int required, int fulfilled) {
        return """
                {"construction":{"symbol":"%s","isComplete":%s,"materials":[
                  {"tradeSymbol":"FAB_MATS","required":%d,"fulfilled":%d},
                  {"tradeSymbol":"ADVANCED_CIRCUITRY","required":400,"fulfilled":0}]},
                 "cargo":{"capacity":40,"units":0,"inventory":[]}}""".formatted(GATE, complete, required, fulfilled)
                .replaceAll("\\n\\s*", "");
    }

    private JsonNode data(boolean complete, int fulfilled) throws Exception {
        return mapper.readTree(site(complete, 1600, fulfilled)).path("construction");
    }

    private ResultActions handOver(String data, String receivedAt) throws Exception {
        return mvc.perform(post(OBSERVE).header("Authorization", TestCenter.FLEET_CONTROL_BEARER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"kind\":\"construction-supply\",\"data\":" + data + ",\"receivedAt\":\"" + receivedAt + "\"}"));
    }

    private MockHttpServletResponse read(String bearer) throws Exception {
        var request = get(READ);
        if (bearer != null) {
            request.header("Authorization", bearer);
        }
        return mvc.perform(request).andReturn().getResponse();
    }

    private MockHttpServletResponse refresh(String bearer) throws Exception {
        return mvc.perform(post(REFRESH).header("Authorization", bearer)).andReturn().getResponse();
    }

    private JsonNode json(MockHttpServletResponse response) {
        try {
            return mapper.readTree(response.getContentAsString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private int sites() {
        return jdbc.queryForObject("SELECT count(*) FROM construction_sites", Integer.class);
    }

    private int fulfilled() throws Exception {
        return json(read(null)).path("site").path("materials").get(0).path("fulfilled").asInt();
    }

    private JsonNode waypoint(boolean underConstruction) throws Exception {
        return mapper.readTree("""
                {"symbol":"%s","type":"JUMP_GATE","systemSymbol":"%s","x":1,"y":2,"traits":[],"isUnderConstruction":%s}"""
                .formatted(GATE, SYSTEM, underConstruction));
    }

    private void storeWaypoint(boolean underConstruction) {
        try {
            jdbc.update("INSERT INTO waypoints (symbol, system_symbol, type, x, y, raw_json, fetched_at) VALUES (?,?,?,?,?,?,?)",
                    GATE, SYSTEM, "JUMP_GATE", 1, 2, mapper.writeValueAsString(waypoint(underConstruction)),
                    "2026-01-01T00:00:00Z");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String row() {
        return jdbc.queryForObject(
                "SELECT symbol || system_symbol || type || x || y || raw_json || fetched_at FROM waypoints", String.class);
    }

    private static Path temporaryDatabase() {
        try {
            Path directory = Files.createTempDirectory("navigation-service-construction");
            directory.toFile().deleteOnExit();
            Path database = directory.resolve("nav.db");
            database.toFile().deleteOnExit();
            return database;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
