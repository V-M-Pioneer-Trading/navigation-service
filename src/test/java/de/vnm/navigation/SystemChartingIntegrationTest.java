package de.vnm.navigation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.exception.ApiException;
import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.repository.SystemRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * What a first walk adds to the known-systems list (meta#201), with every request to the game
 * counted. The call budget is the contract: the game is asked on a first walk and on an explicit
 * refresh, and on nothing else.
 */
@SpringBootTest
@AutoConfigureMockMvc
class SystemChartingIntegrationTest {

    private static final Path DATABASE = temporaryDatabase();
    private static final String AUTH = TestCenter.OPERATOR_BEARER;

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

    @BeforeEach
    void emptyTheStore() {
        for (String table : List.of("waypoints", "system_fetches", "systems", "system_connections")) {
            jdbc.execute("DELETE FROM " + table);
        }
    }

    // ── a, b: the typical first arrival, then nothing ─────────────────────────────────────

    @Test
    void aTypicalFirstWalkCostsTheWalkPlusOneSystemRead_andEverythingAfterCostsNothing() throws Exception {
        walk("X1-AA11", wp("X1-AA11-A1", "PLANET"), gate("X1-AA11-I1", true));
        record("X1-AA11", "RED_STAR", 4, -9);

        getWaypoints("X1-AA11").andExpect(status200());

        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
        verify(client, times(1)).fetchSystem("X1-AA11", AUTH);
        verifyNoMoreInteractions(client);
        assertThat(entry(list(), "X1-AA11").toString()).isEqualTo(
                "{\"symbol\":\"X1-AA11\",\"x\":4,\"y\":-9,\"type\":\"RED_STAR\",\"charted\":true,\"connections\":[]}");

        // b: a second read, a second ship, a visitor, and k list reads cost the game nothing.
        reset(client);
        getWaypoints("X1-AA11");
        getWaypoints("X1-AA11");
        mvc.perform(get("/api/navigation/v1/systems/X1-AA11/waypoints"));
        for (int i = 0; i < 5; i++) {
            list();
        }
        verifyNoInteractions(client);
    }

    // ── c, d: far ends ─────────────────────────────────────────────────────────────────────

    @Test
    void aChartedGateReadsOnlyTheFarEndsThatHaveNoRecordYet() throws Exception {
        for (int i = 1; i <= 3; i++) {
            systemRepository.upsertSystem("X1-F" + i + "00", "BLUE_STAR", i, i);   // already known
        }
        walk("X1-HQ11", gate("X1-HQ11-I1", false));
        record("X1-HQ11", "ORANGE_STAR", 0, 0);
        List<String> ends = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            ends.add("X1-F" + i + "00");
            record("X1-F" + i + "00", "NEBULA", 10 * i, -i);
        }
        gateAnswers("X1-HQ11", "X1-HQ11-I1", ends.stream().map(s -> s + "-G1").toArray(String[]::new));

        getWaypoints("X1-HQ11");

        verify(client).fetchWaypointsBySystem(eq("X1-HQ11"), eq(AUTH));
        verify(client).fetchSystem("X1-HQ11", AUTH);
        verify(client).fetchJumpGate("X1-HQ11", "X1-HQ11-I1", AUTH);
        for (int i = 4; i <= 8; i++) {
            verify(client).fetchSystem("X1-F" + i + "00", AUTH);
        }
        verifyNoMoreInteractions(client);   // pages + 1 + 1 + 5 reads; the 3 known ends cost nothing
        JsonNode hq = entry(list(), "X1-HQ11");
        assertThat(hq.path("connections")).hasSize(8);
        assertThat(entry(list(), "X1-F500").toString()).isEqualTo(
                "{\"symbol\":\"X1-F500\",\"x\":50,\"y\":-5,\"type\":\"NEBULA\",\"charted\":false,\"connections\":[]}");
        assertThat(entry(list(), "X1-F100").path("x").asInt()).isEqualTo(1);   // not re-read, still there
    }

    @Test
    void aGateWithFifteenUnseenEndsReadsTenAndAnExplicitRefreshReadsTheNextFive() throws Exception {
        walk("X1-HQ11", gate("X1-HQ11-I1", false));
        record("X1-HQ11", "ORANGE_STAR", 0, 0);
        List<String> gateEnds = new ArrayList<>();
        for (int i = 10; i < 25; i++) {
            String far = "X1-Z" + i;
            gateEnds.add(far + "-G1");
            record(far, "NEBULA", i, i);
        }
        gateAnswers("X1-HQ11", "X1-HQ11-I1", gateEnds.toArray(String[]::new));

        getWaypoints("X1-HQ11");

        verify(client, times(1)).fetchJumpGate(any(), any(), any());
        verify(client, times(11)).fetchSystem(any(), any());   // own record + exactly 10 far ends
        JsonNode body = list();
        assertThat(entry(body, "X1-HQ11").path("connections")).hasSize(15);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM system_connections", Integer.class)).isEqualTo(15);
        long unread = streamOf(body.path("data")).filter(e -> e.path("x").isNull()).count();
        assertThat(unread).isEqualTo(5);

        reset(client);
        walk("X1-HQ11", gate("X1-HQ11-I1", false));
        record("X1-HQ11", "ORANGE_STAR", 0, 0);
        gateAnswers("X1-HQ11", "X1-HQ11-I1", gateEnds.toArray(String[]::new));
        for (int i = 10; i < 25; i++) {
            record("X1-Z" + i, "NEBULA", i, i);
        }
        refresh("X1-HQ11");

        verify(client, times(1)).fetchWaypointsBySystem(any(), any());
        verify(client, times(1)).fetchJumpGate(any(), any(), any());
        verify(client, times(6)).fetchSystem(any(), any());   // own record again + the 5 never read
        for (int i = 20; i < 25; i++) {
            verify(client).fetchSystem("X1-Z" + i, AUTH);
        }
        assertThat(streamOf(list().path("data")).filter(e -> e.path("x").isNull()).count()).isZero();
    }

    // ── first walk: only the walk is all or nothing; refresh: everything is ────────────────

    /** n1, n2: a record that cannot be read costs one request, once; the list still works. */
    @Test
    void aFirstWalkWhoseOwnRecordCannotBeReadStillCharts_andNothingReadsItAgain() throws Exception {
        for (String failure : List.of("503", "unusable")) {
            emptyTheStore();
            reset(client);
            walk("X1-AA11", gate("X1-AA11-I1", true));
            if (failure.equals("503")) {
                when(client.fetchSystem(any(), any())).thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "down"));
            } else {
                when(client.fetchSystem(any(), any())).thenReturn(mapper.readTree("{\"symbol\":\"X1-AA11\",\"type\":\"RED_STAR\"}"));
            }

            getWaypoints("X1-AA11").andExpect(status200());
            for (int i = 0; i < 4; i++) {
                getWaypoints("X1-AA11").andExpect(status200());   // N-1 more reads, all cache hits
                list();
            }

            assertThat(entry(list(), "X1-AA11").toString()).as(failure).isEqualTo(
                    "{\"symbol\":\"X1-AA11\",\"x\":null,\"y\":null,\"type\":null,\"charted\":true,\"connections\":[]}");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM systems", Integer.class)).as(failure).isZero();
            verify(client, times(1)).fetchSystem("X1-AA11", AUTH);
            verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
            verifyNoMoreInteractions(client);
        }
    }

    /** n3: a gate failing for any non-permanent reason costs one request, once; no far end is read. */
    @Test
    void aFirstWalkWhoseGateFailsStillChartsWithNoConnectionsAndReadsNoFarEnd() throws Exception {
        for (HttpStatus failure : List.of(HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.TOO_MANY_REQUESTS, HttpStatus.UNAUTHORIZED)) {
            emptyTheStore();
            reset(client);
            walk("X1-AA11", gate("X1-AA11-I1", false));
            record("X1-AA11", "RED_STAR", 1, 1);
            when(client.fetchJumpGate(any(), any(), any())).thenThrow(new ApiException(failure, "no"));

            getWaypoints("X1-AA11").andExpect(status200());
            for (int i = 0; i < 4; i++) {
                getWaypoints("X1-AA11").andExpect(status200());
                list();
            }

            JsonNode e = entry(list(), "X1-AA11");
            assertThat(e.path("charted").asBoolean()).as(failure.toString()).isTrue();
            assertThat(e.path("x").asInt()).isEqualTo(1);   // the record WAS read and is stored
            assertThat(e.path("connections")).isEmpty();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM system_connections", Integer.class)).isZero();
            verify(client, times(1)).fetchSystem("X1-AA11", AUTH);   // only its own record, no far end
            verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
            verify(client, times(1)).fetchJumpGate("X1-AA11", "X1-AA11-I1", AUTH);
            verifyNoMoreInteractions(client);
        }
    }

    /** The far ends hang off the gate, not off the own record: a failed record does not stop them. */
    @Test
    void aFirstWalkWithAFailedOwnRecordStillReadsTheFarEndsOfAReadableGate() throws Exception {
        walk("X1-AA11", gate("X1-AA11-I1", false));
        when(client.fetchSystem(eq("X1-AA11"), any())).thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "down"));
        for (int i = 1; i <= 3; i++) {
            record("X1-F" + i + "00", "NEBULA", i, -i);
        }
        gateAnswers("X1-AA11", "X1-AA11-I1", "X1-F100-G1", "X1-F200-G1", "X1-F300-G1");

        getWaypoints("X1-AA11").andExpect(status200());
        getWaypoints("X1-AA11").andExpect(status200());
        list();

        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
        verify(client, times(1)).fetchSystem("X1-AA11", AUTH);   // the failed own record, not read again
        for (int i = 1; i <= 3; i++) {
            verify(client, times(1)).fetchSystem("X1-F" + i + "00", AUTH);
        }
        verify(client, times(1)).fetchJumpGate("X1-AA11", "X1-AA11-I1", AUTH);
        verifyNoMoreInteractions(client);
        JsonNode body = list();
        assertThat(entry(body, "X1-AA11").toString()).isEqualTo(
                "{\"symbol\":\"X1-AA11\",\"x\":null,\"y\":null,\"type\":null,\"charted\":true,"
                        + "\"connections\":[\"X1-F100\",\"X1-F200\",\"X1-F300\"]}");
        assertThat(entry(body, "X1-F200").toString()).isEqualTo(
                "{\"symbol\":\"X1-F200\",\"x\":2,\"y\":-2,\"type\":\"NEBULA\",\"charted\":false,\"connections\":[]}");
    }

    /** n7: the walk itself stays all or nothing, the record read before it is not kept. */
    @Test
    void aFirstWalkWhoseWalkFailsStoresNothing_notEvenTheRecord() throws Exception {
        record("X1-AA11", "RED_STAR", 1, 1);
        when(client.fetchWaypointsBySystem(eq("X1-AA11"), any()))
                .thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "down"));

        getWaypoints("X1-AA11").andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(503));

        verify(client, times(1)).fetchSystem("X1-AA11", AUTH);
        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
        verifyNoMoreInteractions(client);
        assertNothingStored();
    }

    /** n5: an explicit refresh with a failing own record changes nothing at all. */
    @Test
    void anExplicitRefreshWhoseOwnRecordFailsChangesNothing() throws Exception {
        String before = seedChartedSystem();
        walk("X1-AA11", wp("X1-AA11-NEW", "MOON"));
        when(client.fetchSystem(any(), any())).thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "down"));

        mvc.perform(withAuth(post("/api/navigation/v1/systems/X1-AA11/waypoints/refresh")))
                .andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(503));

        verify(client, times(1)).fetchSystem("X1-AA11", AUTH);
        verifyNoMoreInteractions(client);   // the walk is never requested
        assertThat(snapshot()).isEqualTo(before);
    }

    /** n6: an explicit refresh whose gate fails after record and walk succeeded changes nothing either. */
    @Test
    void anExplicitRefreshWhoseGateFailsChangesNothing_theOldWalkIncluded() throws Exception {
        for (HttpStatus failure : List.of(HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.TOO_MANY_REQUESTS)) {
            emptyTheStore();
            reset(client);
            String before = seedChartedSystem();
            walk("X1-AA11", gate("X1-AA11-I1", false), wp("X1-AA11-NEW", "MOON"));
            record("X1-AA11", "BLUE_STAR", 9, 9);
            when(client.fetchJumpGate(any(), any(), any())).thenThrow(new ApiException(failure, "no"));

            mvc.perform(withAuth(post("/api/navigation/v1/systems/X1-AA11/waypoints/refresh")))
                    .andExpect(result -> assertThat(result.getResponse().getStatus()).isEqualTo(failure.value()));

            assertThat(snapshot()).as(failure.toString()).isEqualTo(before);
            verify(client, times(1)).fetchSystem("X1-AA11", AUTH);
            verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
            verify(client, times(1)).fetchJumpGate("X1-AA11", "X1-AA11-I1", AUTH);
            verifyNoMoreInteractions(client);
        }
    }

    /** A charted system with a record, a stored walk and connections; returns its snapshot. */
    private String seedChartedSystem() throws Exception {
        systemRepository.upsertSystem("X1-AA11", "RED_STAR", 1, 1);
        systemRepository.upsertSystem("X1-F100", "NEBULA", 5, 5);
        jdbc.update("INSERT INTO system_fetches (system_symbol, fetched_at) VALUES ('X1-AA11', '2026-01-01T00:00:00Z')");
        jdbc.update("INSERT INTO waypoints (symbol, system_symbol, type, x, y, raw_json, fetched_at) "
                + "VALUES ('X1-AA11-OLD', 'X1-AA11', 'PLANET', 1, 2, '{\"symbol\":\"X1-AA11-OLD\"}', '2026-01-01T00:00:00Z')");
        systemRepository.replaceConnections("X1-AA11", List.of("X1-F100", "X1-F200"));
        return snapshot();
    }

    private String snapshot() throws Exception {
        return list() + jdbc.queryForList("SELECT symbol FROM waypoints ORDER BY symbol").toString()
                + jdbc.queryForList("SELECT * FROM systems ORDER BY symbol").toString();
    }

    /** A write failing inside the transaction must undo the walk, the marker and the records. */
    @Test
    void aWriteFailingInsideTheTransactionLeavesEverythingAsItWas() throws Exception {
        walk("X1-AA11", gate("X1-AA11-I1", false));
        record("X1-AA11", "RED_STAR", 1, 1);
        record("X1-BB11", "NEBULA", 2, 2);
        gateAnswers("X1-AA11", "X1-AA11-I1", "X1-BB11-G1");
        doThrow(new DataIntegrityViolationException("simulated write failure"))
                .when(systemRepository).replaceConnections(any(), any());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> getWaypoints("X1-AA11"))
                .hasRootCauseInstanceOf(DataIntegrityViolationException.class);

        assertNothingStored();
    }

    // ── g, h: best effort and permanent answers ────────────────────────────────────────────

    @Test
    void aFarEndFailingEndsTheFarEndReadsButNotTheBundle() throws Exception {
        for (HttpStatus failure : List.of(HttpStatus.INTERNAL_SERVER_ERROR, HttpStatus.TOO_MANY_REQUESTS, HttpStatus.NOT_FOUND)) {
            emptyTheStore();
            reset(client);
            walk("X1-AA11", gate("X1-AA11-I1", false));
            record("X1-AA11", "RED_STAR", 1, 1);
            record("X1-B100", "NEBULA", 2, 2);
            when(client.fetchSystem(eq("X1-C100"), any())).thenThrow(new ApiException(failure, "no"));
            gateAnswers("X1-AA11", "X1-AA11-I1", "X1-B100-G1", "X1-C100-G1", "X1-D100-G1");

            getWaypoints("X1-AA11").andExpect(status200());

            verify(client).fetchSystem("X1-B100", AUTH);
            verify(client).fetchSystem("X1-C100", AUTH);
            verify(client, never()).fetchSystem(eq("X1-D100"), any());   // stopped at the first failure
            JsonNode body = list();
            assertThat(entry(body, "X1-AA11").path("charted").asBoolean()).isTrue();
            assertThat(entry(body, "X1-AA11").path("connections")).hasSize(3);
            assertThat(entry(body, "X1-B100").path("x").asInt()).isEqualTo(2);
            assertThat(entry(body, "X1-C100").path("x").isNull()).isTrue();
            assertThat(entry(body, "X1-D100").path("charted").asBoolean()).isFalse();
        }
    }

    @Test
    void aGateAnswering400IsUnreadableForGood_andNobodyRetries() throws Exception {
        walk("X1-AA11", gate("X1-AA11-I1", false));
        record("X1-AA11", "RED_STAR", 1, 1);
        when(client.fetchJumpGate(any(), any(), any())).thenThrow(new ApiException(HttpStatus.BAD_REQUEST, "uncharted"));

        getWaypoints("X1-AA11").andExpect(status200());
        getWaypoints("X1-AA11");
        list();

        verify(client, times(1)).fetchJumpGate(any(), any(), any());
        JsonNode e = entry(list(), "X1-AA11");
        assertThat(e.path("charted").asBoolean()).isTrue();
        assertThat(e.path("connections")).isEmpty();
    }

    @Test
    void malformedGateElementsAreSkippedAndTheBundleSucceeds() throws Exception {
        walk("X1-AA11", gate("X1-AA11-I1", false));
        record("X1-AA11", "RED_STAR", 1, 1);
        record("X1-BB11", "NEBULA", 2, 2);
        when(client.fetchJumpGate(any(), any(), any())).thenReturn(mapper.readTree(
                "{\"symbol\":\"X1-AA11-I1\",\"connections\":[42,{\"a\":1},\"garbage\",\"X1-AA11-Z9\",\"X1-BB11-I1\"]}"));

        getWaypoints("X1-AA11").andExpect(status200());

        assertThat(entry(list(), "X1-AA11").path("connections").toString()).isEqualTo("[\"X1-BB11\"]");
        verify(client, times(2)).fetchSystem(any(), any());
    }

    @Test
    void aGateThatIsUnderConstructionOrAbsentIsNeverRead() throws Exception {
        walk("X1-AA11", underConstruction("X1-AA11-I1"));
        record("X1-AA11", "RED_STAR", 1, 1);

        getWaypoints("X1-AA11").andExpect(status200());

        verify(client, never()).fetchJumpGate(any(), any(), any());
    }


    @Test
    void aGateThatIsAbsentIsNeverRead() throws Exception {
        walk("X1-AA11", wp("X1-AA11-A1", "PLANET"));
        record("X1-AA11", "RED_STAR", 1, 1);

        getWaypoints("X1-AA11").andExpect(status200());

        verify(client, never()).fetchJumpGate(any(), any(), any());
        assertThat(entry(list(), "X1-AA11").path("charted").asBoolean()).isTrue();
    }

    /** A first walk has no stored connections: a gate that cannot be read leaves none, system charted. */
    @Test
    void aFirstWalkWhoseGateAnswers400Or404StoresNoConnectionRows() throws Exception {
        for (HttpStatus permanent : List.of(HttpStatus.BAD_REQUEST, HttpStatus.NOT_FOUND)) {
            emptyTheStore();
            reset(client);
            walk("X1-AA11", gate("X1-AA11-I1", false));
            record("X1-AA11", "RED_STAR", 1, 1);
            when(client.fetchJumpGate(any(), any(), any())).thenThrow(new ApiException(permanent, "unreadable"));

            getWaypoints("X1-AA11").andExpect(status200());

            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM system_connections", Integer.class)).isZero();
            JsonNode e = entry(list(), "X1-AA11");
            assertThat(e.path("charted").asBoolean()).as(permanent.toString()).isTrue();
            assertThat(e.path("connections")).isEmpty();
        }
    }

    /**
     * Regression guard for the refresh wipe: a refresh replaces connections only when its gate
     * was read. A gate that answers 400 or 404, is uncharted, under construction or gone must
     * leave the stored rows, and the systems listed only through them, exactly as they were,
     * while the walk and the own record are still refreshed.
     */
    @Test
    void aRefreshThatCannotReadTheGateKeepsTheStoredConnectionsAndRefreshesTheRest() throws Exception {
        List<String> scenarios = List.of("gate 400", "gate 404", "uncharted", "under construction", "no gate");
        for (String scenario : scenarios) {
            emptyTheStore();
            reset(client);
            systemRepository.upsertSystem("X1-AA11", "RED_STAR", 1, 1);
            jdbc.update("INSERT INTO system_fetches (system_symbol, fetched_at) VALUES ('X1-AA11', '2026-01-01T00:00:00Z')");
            List<String> farEnds = new ArrayList<>();
            for (int i = 1; i <= 8; i++) {
                farEnds.add("X1-F" + i + "00");
                if (i <= 3) {
                    systemRepository.upsertSystem("X1-F" + i + "00", "NEBULA", i, i);
                }
            }
            systemRepository.replaceConnections("X1-AA11", farEnds);
            String before = list().toString();
            record("X1-AA11", "BLUE_STAR", 1, 1);
            switch (scenario) {
                case "gate 400", "gate 404" -> {
                    walk("X1-AA11", gate("X1-AA11-I1", false));
                    when(client.fetchJumpGate(any(), any(), any())).thenThrow(new ApiException(
                            scenario.endsWith("400") ? HttpStatus.BAD_REQUEST : HttpStatus.NOT_FOUND, "unreadable"));
                }
                case "uncharted" -> walk("X1-AA11", gate("X1-AA11-I1", true));
                case "under construction" -> walk("X1-AA11", underConstruction("X1-AA11-I1"));
                default -> walk("X1-AA11", wp("X1-AA11-A1", "PLANET"));
            }

            refresh("X1-AA11");

            JsonNode after = list();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM system_connections WHERE system_symbol = 'X1-AA11'",
                    Integer.class)).as(scenario).isEqualTo(8);
            assertThat(entry(after, "X1-AA11").path("connections")).as(scenario).hasSize(8);
            assertThat(entry(after, "X1-F800").path("charted").asBoolean()).as(scenario).isFalse();   // still listed through them
            assertThat(entry(after, "X1-AA11").path("type").asText()).as(scenario).isEqualTo("BLUE_STAR");   // own record refreshed
            assertThat(before).as(scenario).isNotEqualTo(after.toString());
            verify(client).fetchWaypointsBySystem(eq("X1-AA11"), any());   // the walk was refreshed
            verify(client).fetchSystem("X1-AA11", AUTH);
            verify(client, never()).fetchSystem(eq("X1-F400"), any());      // no far end read without a gate read
        }
    }

    @Test
    void forceRefreshOfASystemNeverWalkedRunsTheBundle() throws Exception {
        walk("X1-AA11", wp("X1-AA11-A1", "PLANET"));
        record("X1-AA11", "RED_STAR", 1, 1);

        mvc.perform(withAuth(get("/api/navigation/v1/systems/X1-AA11/waypoints?forceRefresh=true"))).andExpect(status200());

        verify(client).fetchSystem("X1-AA11", AUTH);
        verify(client).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
        verifyNoMoreInteractions(client);
    }
    // ── i, j, k: which events run the bundle ───────────────────────────────────────────────

    @Test
    void forceRefreshOfAChartedSystemIsAPlainWalk_andThePostRefreshRunsTheBundle() throws Exception {
        walk("X1-AA11", gate("X1-AA11-I1", false));
        record("X1-AA11", "RED_STAR", 1, 1);
        gateAnswers("X1-AA11", "X1-AA11-I1", "X1-BB11-G1");
        record("X1-BB11", "NEBULA", 2, 2);
        getWaypoints("X1-AA11");
        reset(client);
        walk("X1-AA11", gate("X1-AA11-I1", false));

        mvc.perform(withAuth(get("/api/navigation/v1/systems/X1-AA11/waypoints?forceRefresh=true"))).andExpect(status200());

        verify(client).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
        verifyNoMoreInteractions(client);

        reset(client);
        walk("X1-AA11", gate("X1-AA11-I1", false));
        record("X1-AA11", "RED_STAR", 1, 1);
        gateAnswers("X1-AA11", "X1-AA11-I1", "X1-BB11-G1");

        refresh("X1-AA11");

        verify(client).fetchSystem("X1-AA11", AUTH);
        verify(client).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
        verify(client).fetchJumpGate("X1-AA11", "X1-AA11-I1", AUTH);
        verifyNoMoreInteractions(client);   // X1-BB11 has a record: not re-read
    }

    @Test
    void aFarEndThatIsWalkedLaterFlipsToChartedWithoutReadingItsRecordAgain() throws Exception {
        walk("X1-AA11", gate("X1-AA11-I1", false));
        record("X1-AA11", "RED_STAR", 1, 1);
        record("X1-BB11", "NEBULA", 2, 2);
        gateAnswers("X1-AA11", "X1-AA11-I1", "X1-BB11-G1");
        getWaypoints("X1-AA11");
        assertThat(entry(list(), "X1-BB11").path("charted").asBoolean()).isFalse();
        reset(client);
        walk("X1-BB11", wp("X1-BB11-A1", "PLANET"));

        getWaypoints("X1-BB11");

        verify(client).fetchWaypointsBySystem(eq("X1-BB11"), eq(AUTH));
        verifyNoMoreInteractions(client);   // j: it already had a record
        JsonNode b = entry(list(), "X1-BB11");
        assertThat(b.path("charted").asBoolean()).isTrue();
        assertThat(b.path("x").asInt()).isEqualTo(2);
    }

    @Test
    void aLegacyChartedSystemSeenThroughAGateIsReadOnceAndFilled() throws Exception {
        jdbc.update("INSERT INTO system_fetches (system_symbol, fetched_at) VALUES ('X1-OLD1', '2026-01-01T00:00:00Z')");
        assertThat(entry(list(), "X1-OLD1").path("x").isNull()).isTrue();
        walk("X1-AA11", gate("X1-AA11-I1", false));
        record("X1-AA11", "RED_STAR", 1, 1);
        record("X1-OLD1", "GREEN_STAR", 7, 8);
        gateAnswers("X1-AA11", "X1-AA11-I1", "X1-OLD1-G1");

        getWaypoints("X1-AA11");

        verify(client, times(1)).fetchSystem("X1-OLD1", AUTH);
        JsonNode old = entry(list(), "X1-OLD1");
        assertThat(old.toString()).isEqualTo(
                "{\"symbol\":\"X1-OLD1\",\"x\":7,\"y\":8,\"type\":\"GREEN_STAR\",\"charted\":true,\"connections\":[]}");
    }

    // ── l: concurrency characterization (nothing is fixed here: meta#274, meta#275) ────────

    @Test
    void twoConcurrentFirstReadsOfOneSystemMakeOneBundle() throws Exception {
        AtomicInteger started = new AtomicInteger();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(client.fetchWaypointsBySystem(eq("X1-AA11"), any())).thenAnswer(inv -> {
            started.incrementAndGet();
            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            return List.of(wp("X1-AA11-A1", "PLANET"));
        });
        record("X1-AA11", "RED_STAR", 1, 1);
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            Future<?> first = pool.submit(() -> getWaypoints("X1-AA11"));
            ConcurrencyGates.awaitCalls(started, 1);
            Thread[] second = new Thread[1];
            Future<?> follower = pool.submit(() -> {
                second[0] = Thread.currentThread();
                return getWaypoints("X1-AA11");
            });
            ConcurrencyGates.poll(() -> second[0] != null && second[0].getState() == Thread.State.TIMED_WAITING,
                    "the second read parked waiting for the one pooled connection");
            release.countDown();
            first.get(20, TimeUnit.SECONDS);
            follower.get(20, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        // Observed: the second request waits for the connection, then reads the cache.
        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), any());
        verify(client, times(1)).fetchSystem(eq("X1-AA11"), any());
    }

    @Test
    void twoConcurrentFirstReadsOfTwoSystemsSerializeAndBothSucceed() throws Exception {
        AtomicInteger started = new AtomicInteger();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(client.fetchWaypointsBySystem(eq("X1-AA11"), any())).thenAnswer(inv -> {
            started.incrementAndGet();
            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            return List.of(wp("X1-AA11-A1", "PLANET"));
        });
        walk("X1-BB11", wp("X1-BB11-A1", "PLANET"));
        record("X1-AA11", "RED_STAR", 1, 1);
        record("X1-BB11", "NEBULA", 2, 2);
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            Future<?> first = pool.submit(() -> getWaypoints("X1-AA11"));
            ConcurrencyGates.awaitCalls(started, 1);
            Future<?> second = pool.submit(() -> getWaypoints("X1-BB11"));
            release.countDown();
            first.get(20, TimeUnit.SECONDS);
            second.get(20, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), any());
        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-BB11"), any());
        assertThat(list().path("total").asInt()).isEqualTo(2);
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────

    private void assertNothingStored() throws Exception {
        for (String table : List.of("waypoints", "system_fetches", "systems", "system_connections")) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class))
                    .as(table).isZero();
        }
        assertThat(list().path("total").asInt()).isZero();
    }

    private org.springframework.test.web.servlet.ResultActions getWaypoints(String system) {
        try {
            return mvc.perform(withAuth(get("/api/navigation/v1/systems/" + system + "/waypoints")));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void refresh(String system) throws Exception {
        mvc.perform(withAuth(post("/api/navigation/v1/systems/" + system + "/waypoints/refresh")))
                .andExpect(status200());
    }

    private static MockHttpServletRequestBuilder withAuth(MockHttpServletRequestBuilder request) {
        return request.header("Authorization", AUTH);
    }

    private static org.springframework.test.web.servlet.ResultMatcher status200() {
        return org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk();
    }

    private JsonNode list() throws Exception {
        return mapper.readTree(mvc.perform(get("/api/navigation/v1/systems")).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static JsonNode entry(JsonNode body, String symbol) {
        return streamOf(body.path("data")).filter(e -> symbol.equals(e.path("symbol").asText()))
                .findFirst().orElseThrow(() -> new AssertionError(symbol + " is not listed"));
    }

    private static java.util.stream.Stream<JsonNode> streamOf(JsonNode array) {
        return java.util.stream.StreamSupport.stream(array.spliterator(), false);
    }

    private void walk(String system, JsonNode... waypoints) {
        when(client.fetchWaypointsBySystem(eq(system), any())).thenReturn(List.of(waypoints));
    }

    private void record(String system, String type, int x, int y) throws Exception {
        when(client.fetchSystem(eq(system), any())).thenReturn(mapper.readTree(
                "{\"symbol\":\"%s\",\"type\":\"%s\",\"x\":%d,\"y\":%d}".formatted(system, type, x, y)));
    }

    private void gateAnswers(String system, String gate, String... connections) throws Exception {
        ArrayList<String> quoted = new ArrayList<>();
        for (String c : connections) {
            quoted.add("\"" + c + "\"");
        }
        when(client.fetchJumpGate(eq(system), eq(gate), any())).thenReturn(mapper.readTree(
                "{\"symbol\":\"%s\",\"connections\":[%s]}".formatted(gate, String.join(",", quoted))));
    }

    private JsonNode wp(String symbol, String type) {
        return json("{\"symbol\":\"%s\",\"type\":\"%s\",\"x\":1,\"y\":2,\"traits\":[],\"isUnderConstruction\":false}"
                .formatted(symbol, type));
    }

    private JsonNode gate(String symbol, boolean uncharted) {
        return json("{\"symbol\":\"%s\",\"type\":\"JUMP_GATE\",\"x\":0,\"y\":0,\"traits\":%s,\"isUnderConstruction\":false}"
                .formatted(symbol, uncharted ? "[{\"symbol\":\"UNCHARTED\"}]" : "[]"));
    }

    private JsonNode underConstruction(String symbol) {
        return json("{\"symbol\":\"%s\",\"type\":\"JUMP_GATE\",\"x\":0,\"y\":0,\"traits\":[],\"isUnderConstruction\":true}"
                .formatted(symbol));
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
            Path directory = Files.createTempDirectory("navigation-service-charting");
            directory.toFile().deleteOnExit();
            Path database = directory.resolve("nav.db");
            database.toFile().deleteOnExit();
            return database;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
