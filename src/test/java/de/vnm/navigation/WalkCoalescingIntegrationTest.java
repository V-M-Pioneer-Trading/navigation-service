package de.vnm.navigation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.exception.ApiException;
import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.repository.SystemCacheRepository;
import de.vnm.navigation.repository.SystemRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Concurrent walks of one system share their upstream reads (meta#274), with every request to the
 * game counted and real threads parked on real latches: no sleep decides an outcome.
 *
 * <p>Words: a <em>walk</em> is one run from "needs the pages" to the commit; a <em>flight</em> is
 * the {@code SingleFlight} entry of a walk (outcome) or of its page reads; a <em>claim</em> is a
 * system symbol a live walk has taken the record read of.
 */
@SpringBootTest
@AutoConfigureMockMvc
class WalkCoalescingIntegrationTest {

    private static final Path DATABASE = temporaryDatabase();
    private static final String AUTH = TestCenter.OPERATOR_BEARER;
    private static final String BASE = "/api/navigation/v1";

    @DynamicPropertySource
    static void sqliteFile(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + DATABASE);
        TestCenter.register(registry);
    }

    @MockitoBean SpaceTradersClient client;
    @MockitoSpyBean SystemRepository systemRepository;
    @MockitoSpyBean SystemCacheRepository systemCache;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;

    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r);
        t.setDaemon(true);
        return t;
    });
    private final List<Hold> holds = new ArrayList<>();

    @BeforeEach
    void emptyTheStore() {
        for (String table : List.of("waypoints", "system_fetches", "systems", "system_connections")) {
            jdbc.execute("DELETE FROM " + table);
        }
    }

    @AfterEach
    void releaseEverything() {
        holds.forEach(Hold::release);
        pool.shutdownNow();
    }

    // ── a: AC1 ─────────────────────────────────────────────────────────────────────────────

    @Test
    void twoSessionReadsOfAnUnwalkedSystemShareOneWalk() throws Exception {
        Hold pages = hold();
        walkHeld("X1-AA11", pages, wp("X1-AA11-A1", "PLANET"), gate("X1-AA11-I1", false));
        record("X1-AA11", "RED_STAR", 1, 1);
        record("X1-F100", "NEBULA", 5, 5);
        gateAnswers("X1-AA11", "X1-AA11-I1", "X1-F100-G1");

        Future<MockHttpServletResponse> first = async(sessionGet("X1-AA11"), null);
        pages.awaitStarted(1);
        List<Thread> followers = new CopyOnWriteArrayList<>();
        Future<MockHttpServletResponse> second = async(sessionGet("X1-AA11"), followers);
        ConcurrencyGates.awaitParkedInRun(1, followers);
        pages.release();

        MockHttpServletResponse one = first.get(10, TimeUnit.SECONDS);
        MockHttpServletResponse two = second.get(10, TimeUnit.SECONDS);
        assertThat(one.getStatus()).isEqualTo(200);
        assertThat(two.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(one.getContentAsString(StandardCharsets.UTF_8));
        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
        verify(client, times(1)).fetchSystem("X1-AA11", AUTH);
        verify(client, times(1)).fetchJumpGate("X1-AA11", "X1-AA11-I1", AUTH);
        verify(client, times(1)).fetchSystem("X1-F100", AUTH);
        verifyNoMoreInteractions(client);

        // f, AC6: a request after the walk finished costs the game nothing.
        reset(client);
        assertThat(perform(sessionGet("X1-AA11")).getStatus()).isEqualTo(200);
        verifyNoMoreInteractions(client);
    }

    // ── b: AC2 ─────────────────────────────────────────────────────────────────────────────

    @Test
    void twoForceRefreshReadsOfAWalkedSystemFetchThePagesOnceAndChartNothing() throws Exception {
        seedWalkedSystem("X1-AA11");
        Hold pages = hold();
        walkHeld("X1-AA11", pages, wp("X1-AA11-NEW", "MOON"));

        Future<MockHttpServletResponse> first = async(forcedGet("X1-AA11"), null);
        pages.awaitStarted(1);
        List<Thread> followers = new CopyOnWriteArrayList<>();
        Future<MockHttpServletResponse> second = async(forcedGet("X1-AA11"), followers);
        ConcurrencyGates.awaitParkedInRun(1, followers);
        pages.release();

        assertThat(first.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        assertThat(second.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
        verifyNoMoreInteractions(client);   // a plain walk of a walked system: no charting
    }

    @Test
    void aForceRefreshReadThenARefreshFetchThePagesOnce_theRefreshCharts_andItsFailingGateFailsItAlone() throws Exception {
        for (boolean gateFails : List.of(false, true)) {
            emptyTheStore();
            reset(client);
            holds.clear();
            seedWalkedSystem("X1-AA11");
            String before = snapshot();
            Hold pages = hold();
            walkHeld("X1-AA11", pages, gate("X1-AA11-I1", false), wp("X1-AA11-NEW", "MOON"));
            record("X1-AA11", "BLUE_STAR", 9, 9);
            if (gateFails) {
                when(client.fetchJumpGate(any(), any(), any())).thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "no"));
            } else {
                gateAnswers("X1-AA11", "X1-AA11-I1", "X1-F100-G1");
                record("X1-F100", "NEBULA", 5, 5);
            }

            Future<MockHttpServletResponse> get = async(forcedGet("X1-AA11"), null);
            pages.awaitStarted(1);
            List<Thread> followers = new CopyOnWriteArrayList<>();
            Future<MockHttpServletResponse> refresh = async(refreshPost("X1-AA11", AUTH), followers);
            ConcurrencyGates.awaitParkedInRun(1, followers);
            pages.release();

            assertThat(get.get(10, TimeUnit.SECONDS).getStatus()).as("GET").isEqualTo(200);
            assertThat(refresh.get(10, TimeUnit.SECONDS).getStatus()).as("POST").isEqualTo(gateFails ? 503 : 200);
            verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
            verify(client, times(1)).fetchSystem("X1-AA11", AUTH);
            verify(client, times(1)).fetchJumpGate("X1-AA11", "X1-AA11-I1", AUTH);
            if (gateFails) {
                // the POST wrote nothing: the GET's plain walk replaced the listing, the record and connections stay
                assertThat(jdbc.queryForObject("SELECT x FROM systems WHERE symbol = 'X1-AA11'", Integer.class)).isEqualTo(1);
                assertThat(jdbc.queryForList("SELECT connected_symbol FROM system_connections ORDER BY connected_symbol", String.class))
                        .containsExactly("X1-F100", "X1-F200");
                assertThat(before).isNotEqualTo(snapshot());
            } else {
                assertThat(jdbc.queryForObject("SELECT x FROM systems WHERE symbol = 'X1-AA11'", Integer.class)).isEqualTo(9);
                verify(client, times(1)).fetchSystem("X1-F100", AUTH);
            }
            verifyNoMoreInteractions(client);   // P1: no more game requests than one POST's budget
        }
    }

    @Test
    void aRefreshThenAForceRefreshReadFetchThePagesOnce_andTheRefreshCharts() throws Exception {
        seedWalkedSystem("X1-AA11");
        Hold pages = hold();
        walkHeld("X1-AA11", pages, gate("X1-AA11-I1", false), wp("X1-AA11-NEW", "MOON"));
        record("X1-AA11", "BLUE_STAR", 9, 9);
        gateAnswers("X1-AA11", "X1-AA11-I1", "X1-F100-G1");
        record("X1-F100", "NEBULA", 5, 5);

        Future<MockHttpServletResponse> refresh = async(refreshPost("X1-AA11", AUTH), null);
        pages.awaitStarted(1);
        List<Thread> followers = new CopyOnWriteArrayList<>();
        Future<MockHttpServletResponse> get = async(forcedGet("X1-AA11"), followers);
        ConcurrencyGates.awaitParkedInRun(1, followers);
        pages.release();

        assertThat(refresh.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        assertThat(get.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
        verify(client, times(1)).fetchSystem("X1-AA11", AUTH);
        verify(client, times(1)).fetchJumpGate("X1-AA11", "X1-AA11-I1", AUTH);
        assertThat(jdbc.queryForObject("SELECT x FROM systems WHERE symbol = 'X1-AA11'", Integer.class)).isEqualTo(9);
        verify(client, times(1)).fetchSystem("X1-F100", AUTH);
        verifyNoMoreInteractions(client);   // P1: one POST's budget in total
    }

    @Test
    void severalConcurrentRefreshesCostOneWalkAndOneSetOfChartingReads() throws Exception {
        seedWalkedSystem("X1-AA11");
        Hold pages = hold();
        walkHeld("X1-AA11", pages, gate("X1-AA11-I1", false));
        record("X1-AA11", "BLUE_STAR", 9, 9);
        gateAnswers("X1-AA11", "X1-AA11-I1", "X1-F100-G1");
        record("X1-F100", "NEBULA", 5, 5);

        List<Future<MockHttpServletResponse>> all = new ArrayList<>();
        all.add(async(refreshPost("X1-AA11", AUTH), null));
        pages.awaitStarted(1);
        List<Thread> followers = new CopyOnWriteArrayList<>();
        for (int i = 0; i < 3; i++) {
            all.add(async(refreshPost("X1-AA11", AUTH), followers));
        }
        ConcurrencyGates.awaitParkedInRun(3, followers);
        pages.release();

        for (Future<MockHttpServletResponse> f : all) {
            assertThat(f.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        }
        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
        verify(client, times(1)).fetchSystem("X1-AA11", AUTH);
        verify(client, times(1)).fetchJumpGate("X1-AA11", "X1-AA11-I1", AUTH);
        verify(client, times(1)).fetchSystem("X1-F100", AUTH);
        verifyNoMoreInteractions(client);
    }

    // ── c: AC3 + AC7 ───────────────────────────────────────────────────────────────────────

    @Test
    void walksOfTwoSystemsRunAtOnce_andNothingElseWaitsForThem() throws Exception {
        seedWalkedSystem("X1-CC11");
        Hold pages = hold();
        walkHeld("X1-AA11", pages, wp("X1-AA11-A1", "PLANET"));
        walkHeld("X1-BB11", pages, wp("X1-BB11-A1", "PLANET"));
        record("X1-AA11", "RED_STAR", 1, 1);
        record("X1-BB11", "NEBULA", 2, 2);

        Future<MockHttpServletResponse> a = async(sessionGet("X1-AA11"), null);
        Future<MockHttpServletResponse> b = async(sessionGet("X1-BB11"), null);
        pages.awaitStarted(2);   // both entered before either is released: two walks, two flights

        // the latch is still held: a cache hit and the known-systems list answer anyway
        assertThat(inPool(sessionGet("X1-CC11")).getStatus()).isEqualTo(200);
        assertThat(inPool(get(BASE + "/systems")).getStatus()).isEqualTo(200);
        pages.release();

        assertThat(a.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        assertThat(b.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), any());
        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-BB11"), any());
        // both walks committed: both listed with their positions, both listings stored
        JsonNode known = mapper.readTree(perform(get(BASE + "/systems")).getContentAsString(StandardCharsets.UTF_8));
        assertThat(known.path("data").findParents("symbol").stream()
                .filter(e -> e.path("symbol").asText().matches("X1-(AA|BB)11")).count()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT x FROM systems WHERE symbol = 'X1-AA11'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT x FROM systems WHERE symbol = 'X1-BB11'", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM waypoints WHERE system_symbol IN ('X1-AA11','X1-BB11')",
                Integer.class)).isEqualTo(2);
    }

    // ── d: AC4 ─────────────────────────────────────────────────────────────────────────────

    @Test
    void anAnonymousCallerIsNeverServedAWalkInFlight_andARefreshNeedsItsScopeBeforeAnyFlight() throws Exception {
        Hold pages = hold();
        walkHeld("X1-AA11", pages, wp("X1-AA11-A1", "PLANET"));
        record("X1-AA11", "RED_STAR", 1, 1);
        Future<MockHttpServletResponse> walker = async(sessionGet("X1-AA11"), null);
        pages.awaitStarted(1);

        assertThat(inPool(get(BASE + "/systems/X1-AA11/waypoints")).getStatus()).isEqualTo(401);
        assertThat(inPool(get(BASE + "/systems/X1-AA11/waypoints").param("forceRefresh", "true")).getStatus()).isEqualTo(401);
        assertThat(inPool(refreshPost("X1-AA11", TestCenter.SCOPELESS_BEARER)).getStatus()).isEqualTo(403);
        pages.release();

        assertThat(walker.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), any());
    }

    // ── j: P2, a first-walk GET and a POST of one UNWALKED system ─────────────────────────

    /**
     * Worst case pinned (README, "What a first walk costs"): the pages once; the own record twice
     * when the GET reads it first (the POST always reads its own) and once when the POST claimed it
     * first (the GET skips); the gate once per walk; each far end once. One POST alone costs
     * pages + record + gate + far end = 4; together the total is 6 or 5: at most 2 over.
     */
    @Test
    void aFirstWalkReadAndARefreshOfOneUnwalkedSystem_pagesOnce_andAtMostTwoRequestsOverOnePost() throws Exception {
        for (boolean getFirst : List.of(true, false)) {
            emptyTheStore();
            reset(client);
            holds.clear();
            Hold pages = hold();
            walkHeld("X1-AA11", pages, gate("X1-AA11-I1", false), wp("X1-AA11-A1", "PLANET"));
            record("X1-AA11", "RED_STAR", 1, 1);
            gateAnswers("X1-AA11", "X1-AA11-I1", "X1-F100-G1");
            record("X1-F100", "NEBULA", 5, 5);

            Future<MockHttpServletResponse> first = async(getFirst ? sessionGet("X1-AA11") : refreshPost("X1-AA11", AUTH), null);
            pages.awaitStarted(1);
            List<Thread> followers = new CopyOnWriteArrayList<>();
            Future<MockHttpServletResponse> second = async(getFirst ? refreshPost("X1-AA11", AUTH) : sessionGet("X1-AA11"), followers);
            ConcurrencyGates.awaitParkedInRun(1, followers);
            pages.release();

            assertThat(first.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
            assertThat(second.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
            verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
            verify(client, times(getFirst ? 2 : 1)).fetchSystem("X1-AA11", AUTH);
            verify(client, times(2)).fetchJumpGate("X1-AA11", "X1-AA11-I1", AUTH);
            verify(client, times(1)).fetchSystem("X1-F100", AUTH);
            verifyNoMoreInteractions(client);
        }
    }

    @Test
    void aFirstWalkReadSurvivesTheGateFailureThatFailsTheRefreshOfTheSameUnwalkedSystem() throws Exception {
        for (boolean getFirst : List.of(true, false)) {
            emptyTheStore();
            reset(client);
            holds.clear();
            Hold pages = hold();
            walkHeld("X1-AA11", pages, gate("X1-AA11-I1", false), wp("X1-AA11-A1", "PLANET"));
            record("X1-AA11", "RED_STAR", 1, 1);
            when(client.fetchJumpGate(any(), any(), any())).thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "no"));

            Future<MockHttpServletResponse> first = async(getFirst ? sessionGet("X1-AA11") : refreshPost("X1-AA11", AUTH), null);
            pages.awaitStarted(1);
            List<Thread> followers = new CopyOnWriteArrayList<>();
            Future<MockHttpServletResponse> second = async(getFirst ? refreshPost("X1-AA11", AUTH) : sessionGet("X1-AA11"), followers);
            ConcurrencyGates.awaitParkedInRun(1, followers);
            pages.release();

            Future<MockHttpServletResponse> get = getFirst ? first : second;
            Future<MockHttpServletResponse> post = getFirst ? second : first;
            assertThat(get.get(10, TimeUnit.SECONDS).getStatus()).as("GET getFirst=" + getFirst).isEqualTo(200);
            assertThat(post.get(10, TimeUnit.SECONDS).getStatus()).as("POST getFirst=" + getFirst).isEqualTo(503);
            verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), eq(AUTH));
            verify(client, times(2)).fetchJumpGate("X1-AA11", "X1-AA11-I1", AUTH);
            verify(client, never()).fetchSystem(eq("X1-F100"), any());   // no far end hangs off a failed gate
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM system_fetches WHERE system_symbol = 'X1-AA11'", Integer.class))
                    .isEqualTo(1);   // the GET's walk committed; the POST wrote nothing
        }
    }

    // ── e: AC5, shared fate ────────────────────────────────────────────────────────────────

    @Test
    void everyJoinedRefreshSharesAFailure_nothingIsWritten_andTheNextRequestWalksAnew() throws Exception {
        List<String> kinds = List.of("page 503", "page 429", "unusable waypoint", "gate 503", "write fails");
        for (String kind : kinds) {
            emptyTheStore();
            reset(client, systemCache, systemRepository);
            holds.clear();
            seedWalkedSystem("X1-AA11");
            String before = snapshot();
            Hold pages = hold();
            JsonNode[] good = {gate("X1-AA11-I1", false), wp("X1-AA11-NEW", "MOON")};
            record("X1-AA11", "BLUE_STAR", 9, 9);
            gateAnswers("X1-AA11", "X1-AA11-I1", "X1-F100-G1");
            record("X1-F100", "NEBULA", 5, 5);
            String expected;
            switch (kind) {
                case "page 503" -> {
                    when(client.fetchWaypointsBySystem(eq("X1-AA11"), any())).thenAnswer(inv -> pages.hold(() -> {
                        throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "down");
                    }));
                    expected = "503";
                }
                case "page 429" -> {
                    when(client.fetchWaypointsBySystem(eq("X1-AA11"), any())).thenAnswer(inv -> pages.hold(() -> {
                        throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "slow down", Map.of("Retry-After", "7"));
                    }));
                    expected = "429 retry-after=7";
                }
                case "unusable waypoint" -> {
                    when(client.fetchWaypointsBySystem(eq("X1-AA11"), any()))
                            .thenAnswer(inv -> pages.hold(() -> List.of(good[0], json("{\"type\":\"MOON\"}"))));
                    expected = "502";
                }
                case "gate 503" -> {
                    walkHeld("X1-AA11", pages, good);
                    when(client.fetchJumpGate(any(), any(), any())).thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "no"));
                    expected = "503";
                }
                default -> {
                    walkHeld("X1-AA11", pages, good);
                    doThrow(new DataIntegrityViolationException("simulated write failure"))
                            .when(systemCache).markComplete(any());
                    expected = "DataIntegrityViolationException";
                }
            }

            List<Future<MockHttpServletResponse>> calls = new ArrayList<>();
            calls.add(async(refreshPost("X1-AA11", AUTH), null));
            pages.awaitStarted(1);
            List<Thread> followers = new CopyOnWriteArrayList<>();
            calls.add(async(refreshPost("X1-AA11", AUTH), followers));
            ConcurrencyGates.awaitParkedInRun(1, followers);
            pages.release();

            for (Future<MockHttpServletResponse> call : calls) {
                assertThat(outcome(call)).as(kind).isEqualTo(expected);
            }
            verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), any());
            assertThat(snapshot()).as(kind).isEqualTo(before);

            // the next request walks anew, claims released
            reset(client, systemCache);
            walk("X1-AA11", good);
            record("X1-AA11", "BLUE_STAR", 9, 9);
            gateAnswers("X1-AA11", "X1-AA11-I1", "X1-F100-G1");
            record("X1-F100", "NEBULA", 5, 5);
            assertThat(perform(refreshPost("X1-AA11", AUTH)).getStatus()).as(kind).isEqualTo(200);
            verify(client, times(1)).fetchWaypointsBySystem(eq("X1-AA11"), any());
            verify(client, times(1)).fetchSystem("X1-F100", AUTH);   // not skipped as claimed by the dead walk
        }
    }

    @Test
    void aRefreshWhoseOwnRecordReadFailsGivesBackItsClaim() throws Exception {
        seedWalkedSystem("X1-AA11");
        jdbc.update("DELETE FROM systems WHERE symbol = 'X1-AA11'");
        when(client.fetchSystem(eq("X1-AA11"), any())).thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "down"));
        assertThat(perform(refreshPost("X1-AA11", AUTH)).getStatus()).isEqualTo(503);

        // another system's gate now lists X1-AA11: a claim leaked by the failed walk would skip it
        reset(client);
        walk("X1-BB11", gate("X1-BB11-I1", false));
        record("X1-BB11", "NEBULA", 2, 2);
        record("X1-AA11", "RED_STAR", 1, 1);
        gateAnswers("X1-BB11", "X1-BB11-I1", "X1-AA11-G1");

        assertThat(perform(sessionGet("X1-BB11")).getStatus()).isEqualTo(200);

        verify(client, times(1)).fetchSystem("X1-AA11", AUTH);
    }

    // ── g: the claim set ───────────────────────────────────────────────────────────────────

    @Test
    void twoWalksWhoseGatesListTheSameUnseenSystemReadItOnce_andAGateListingAWalkingSystemDoesNotReadIt() throws Exception {
        Hold farEnd = hold();
        walk("X1-AA11", gate("X1-AA11-I1", false));
        walk("X1-BB11", gate("X1-BB11-I1", false));
        record("X1-AA11", "RED_STAR", 1, 1);
        record("X1-BB11", "NEBULA", 2, 2);
        gateAnswers("X1-AA11", "X1-AA11-I1", "X1-YY11-G1");
        gateAnswers("X1-BB11", "X1-BB11-I1", "X1-YY11-G1");
        when(client.fetchSystem(eq("X1-YY11"), any())).thenAnswer(inv -> farEnd.hold(
                () -> json("{\"symbol\":\"X1-YY11\",\"type\":\"NEBULA\",\"x\":3,\"y\":3}")));

        Future<MockHttpServletResponse> a = async(sessionGet("X1-AA11"), null);
        farEnd.awaitStarted(1);   // A holds the claim on Y
        assertThat(inPool(sessionGet("X1-BB11")).getStatus()).isEqualTo(200);   // B skips Y, finishes at once
        farEnd.release();
        assertThat(a.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);

        verify(client, times(1)).fetchSystem("X1-YY11", AUTH);

        // A's gate lists B while B walks: B's own record is claimed by B
        emptyTheStore();
        reset(client);
        holds.clear();
        Hold pages = hold();
        walkHeld("X1-BB11", pages, gate("X1-BB11-I1", true));
        walk("X1-AA11", gate("X1-AA11-I1", false));
        record("X1-AA11", "RED_STAR", 1, 1);
        record("X1-BB11", "NEBULA", 2, 2);
        gateAnswers("X1-AA11", "X1-AA11-I1", "X1-BB11-G1");

        Future<MockHttpServletResponse> b = async(sessionGet("X1-BB11"), null);
        pages.awaitStarted(1);
        assertThat(inPool(sessionGet("X1-AA11")).getStatus()).isEqualTo(200);
        pages.release();
        assertThat(b.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);

        verify(client, times(1)).fetchSystem("X1-BB11", AUTH);
    }

    /**
     * A far end beyond the 10-read cap is never claimed. X is the 11th unseen far end of Y's gate.
     * Before the fix Y claimed X and parked in hasRecord(X) before noticing the cap, so X's own
     * first walk lost the claim, skipped its record, and Y then gave the claim back: nobody read X.
     */
    @Test
    void aFarEndBeyondTheCapIsNeverClaimed_soItsOwnFirstWalkStillReadsItsRecord() throws Exception {
        List<String> ends = new ArrayList<>();
        for (int i = 10; i < 20; i++) {
            ends.add("X1-Z" + i + "-G1");
            record("X1-Z" + i, "NEBULA", i, i);
        }
        ends.add("X1-ZZ99-G1");   // sorts last: the 11th
        walk("X1-YY11", gate("X1-YY11-I1", false));
        record("X1-YY11", "RED_STAR", 1, 1);
        gateAnswers("X1-YY11", "X1-YY11-I1", ends.toArray(String[]::new));
        walk("X1-ZZ99", wp("X1-ZZ99-A1", "PLANET"));
        record("X1-ZZ99", "NEBULA", 9, 9);
        Hold probe = hold();
        org.mockito.Mockito.doAnswer(inv -> probe.hold(() -> {
            try {
                return inv.callRealMethod();
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        })).when(systemRepository).hasRecord("X1-ZZ99");

        Future<MockHttpServletResponse> y = async(sessionGet("X1-YY11"), null);
        // red: Y is parked in hasRecord(X); green: Y finished without ever asking about X
        ConcurrencyGates.poll(() -> probe.started() == 1 || y.isDone(), "Y got past its ten far ends");
        Future<MockHttpServletResponse> x = async(sessionGet("X1-ZZ99"), null);
        ConcurrencyGates.poll(() -> x.isDone() || y.isDone(), "X's walk skipped its record (red) or Y finished (green)");
        probe.release();

        assertThat(y.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        assertThat(x.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        verify(client, times(1)).fetchSystem("X1-ZZ99", AUTH);
        verify(client, times(10)).fetchSystem(startsWith("X1-Z1"), any());
    }

    // ── h: a single waypoint waits for the walk of its system ─────────────────────────────

    @Test
    void anUncachedWaypointOfAWalkingSystemWaitsForTheWalkAndThenCostsNothing() throws Exception {
        Hold pages = hold();
        walkHeld("X1-AA11", pages, wp("X1-AA11-A1", "PLANET"));
        record("X1-AA11", "RED_STAR", 1, 1);

        Future<MockHttpServletResponse> walker = async(sessionGet("X1-AA11"), null);
        pages.awaitStarted(1);
        List<Thread> waiters = new CopyOnWriteArrayList<>();
        Future<MockHttpServletResponse> waypoint = async(
                get(BASE + "/waypoints/X1-AA11-A1").header("Authorization", AUTH), waiters);
        ConcurrencyGates.awaitParkedInRun(1, waiters);
        pages.release();

        assertThat(walker.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        assertThat(waypoint.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        verify(client, never()).fetchWaypoint(any(), any(), any());
    }

    @Test
    void aForcedWaypointReadWaitsForTheWalkAndThenFetchesOnce() throws Exception {
        Hold pages = hold();
        walkHeld("X1-AA11", pages, wp("X1-AA11-A1", "PLANET"));
        record("X1-AA11", "RED_STAR", 1, 1);
        when(client.fetchWaypoint(eq("X1-AA11"), eq("X1-AA11-A1"), any())).thenReturn(wp("X1-AA11-A1", "MOON"));

        Future<MockHttpServletResponse> walker = async(sessionGet("X1-AA11"), null);
        pages.awaitStarted(1);
        List<Thread> waiters = new CopyOnWriteArrayList<>();
        Future<MockHttpServletResponse> waypoint = async(
                get(BASE + "/waypoints/X1-AA11-A1").param("forceRefresh", "true").header("Authorization", AUTH), waiters);
        ConcurrencyGates.awaitParkedInRun(1, waiters);
        verify(client, never()).fetchWaypoint(any(), any(), any());   // still waiting, nothing sent
        pages.release();

        assertThat(walker.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        assertThat(waypoint.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
        verify(client, times(1)).fetchWaypoint("X1-AA11", "X1-AA11-A1", AUTH);
        assertThat(jdbc.queryForObject("SELECT type FROM waypoints WHERE symbol = 'X1-AA11-A1'", String.class))
                .isEqualTo("MOON");   // the refresh landed after the walk's commit
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────

    /** A blockable upstream call: parked until {@link #release}, counted by {@link #awaitStarted}. */
    private static final class Hold {
        private final AtomicInteger started = new AtomicInteger();
        private final CountDownLatch release = new CountDownLatch(1);

        <T> T hold(Supplier<T> result) {
            started.incrementAndGet();
            try {
                if (!release.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("never released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return result.get();
        }

        int started() {
            return started.get();
        }

        void awaitStarted(int calls) throws TimeoutException {
            ConcurrencyGates.awaitCalls(started, calls);
        }

        void release() {
            release.countDown();
        }
    }

    private Hold hold() {
        Hold hold = new Hold();
        holds.add(hold);
        return hold;
    }

    private Future<MockHttpServletResponse> async(MockHttpServletRequestBuilder request, List<Thread> threads) {
        return pool.submit(() -> {
            if (threads != null) {
                threads.add(Thread.currentThread());
            }
            return perform(request);
        });
    }

    /** Runs the request on its own thread with a bounded wait: it must answer while a latch is still held. */
    private MockHttpServletResponse inPool(MockHttpServletRequestBuilder request) throws Exception {
        return pool.submit(() -> perform(request)).get(5, TimeUnit.SECONDS);
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse();
    }

    /** The status (with Retry-After when set) of a response, or the simple name of what the request threw. */
    private String outcome(Future<MockHttpServletResponse> call) throws Exception {
        try {
            MockHttpServletResponse r = call.get(10, TimeUnit.SECONDS);
            String retry = r.getHeader("Retry-After");
            return r.getStatus() + (retry == null ? "" : " retry-after=" + retry);
        } catch (ExecutionException e) {
            Throwable root = e.getCause();
            while (root.getCause() != null) {
                root = root.getCause();
            }
            return root.getClass().getSimpleName();
        }
    }

    private static MockHttpServletRequestBuilder sessionGet(String system) {
        return get(BASE + "/systems/" + system + "/waypoints").header("Authorization", AUTH);
    }

    private static MockHttpServletRequestBuilder forcedGet(String system) {
        return sessionGet(system).param("forceRefresh", "true");
    }

    private static MockHttpServletRequestBuilder refreshPost(String system, String bearer) {
        return post(BASE + "/systems/" + system + "/waypoints/refresh").header("Authorization", bearer);
    }

    /** A walked system: marker, one old waypoint, its own record and two stored connections. */
    private void seedWalkedSystem(String system) {
        systemRepository.upsertSystem(system, "RED_STAR", 1, 1);
        jdbc.update("INSERT INTO system_fetches (system_symbol, fetched_at) VALUES (?, '2026-01-01T00:00:00Z')", system);
        jdbc.update("INSERT INTO waypoints (symbol, system_symbol, type, x, y, raw_json, fetched_at) "
                + "VALUES (?, ?, 'PLANET', 1, 2, ?, '2026-01-01T00:00:00Z')",
                system + "-OLD", system, "{\"symbol\":\"" + system + "-OLD\"}");
        systemRepository.replaceConnections(system, List.of("X1-F100", "X1-F200"));
    }

    private String snapshot() {
        return jdbc.queryForList("SELECT symbol, type FROM waypoints ORDER BY symbol").toString()
                + jdbc.queryForList("SELECT * FROM systems ORDER BY symbol")
                + jdbc.queryForList("SELECT * FROM system_connections ORDER BY 1, 2")
                + jdbc.queryForList("SELECT system_symbol FROM system_fetches ORDER BY 1");
    }

    private void walk(String system, JsonNode... waypoints) {
        when(client.fetchWaypointsBySystem(eq(system), any())).thenReturn(List.of(waypoints));
    }

    private void walkHeld(String system, Hold hold, JsonNode... waypoints) {
        when(client.fetchWaypointsBySystem(eq(system), any())).thenAnswer(inv -> hold.hold(() -> List.of(waypoints)));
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

    private JsonNode json(String text) {
        try {
            return mapper.readTree(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path temporaryDatabase() {
        try {
            Path directory = Files.createTempDirectory("navigation-service-coalescing");
            directory.toFile().deleteOnExit();
            Path database = directory.resolve("nav.db");
            database.toFile().deleteOnExit();
            return database;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
