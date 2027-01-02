package de.vnm.navigation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.auth.Session;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.exception.ApiException;
import de.vnm.navigation.model.WaypointEntity;
import de.vnm.navigation.repository.SystemCacheRepository;
import de.vnm.navigation.repository.SystemRepository;
import de.vnm.navigation.repository.WaypointRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WaypointServiceTest {

    @Mock WaypointRepository repository;
    @Mock SystemCacheRepository systemCache;
    @Mock SystemRepository systems;
    @Mock de.vnm.navigation.repository.UniverseStateRepository universe;
    @Mock SpaceTradersClient spaceTradersClient;

    WaypointService service;
    ObjectMapper objectMapper = new ObjectMapper();

    private static final Session OPERATOR = new Session("user_test", "operator", java.util.List.of("universe:refresh"));
    private static final String SYMBOL = "X1-FQ86-B29";
    private static final String SYSTEM = "X1-FQ86";
    /** What the controller hands down: the caller's inbound header, forwarded verbatim. */
    private static final String SESSION_HEADER = "Bearer eyJhbGciOiJSUzI1NiJ9.e30.c2ln";

    private final de.vnm.navigation.repository.Store store = mock(de.vnm.navigation.repository.Store.class);

    @BeforeEach
    void setUp() {
        lenient().doAnswer(inv -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        }).when(store).write(any(Runnable.class));
        service = new WaypointService(repository, systemCache, spaceTradersClient, systems, universe, objectMapper,
                store);
        lenient().when(spaceTradersClient.fetchSystem(any(), any())).thenAnswer(inv -> objectMapper.readTree(
                "{\"symbol\":\"" + inv.getArgument(0) + "\",\"type\":\"ORANGE_STAR\",\"x\":1,\"y\":2}"));
    }

    // ── cache-hit path ───────────────────────────────────────────────────────

    @Test
    void getWaypoint_cacheHit_returnsDataWithoutCallingUpstream() {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.of(waypointEntity()));

        JsonNode result = service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER);

        assertThat(result.path("symbol").asText()).isEqualTo(SYMBOL);
        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void getWaypointsBySystem_completeSystemInCache_returnsDataWithoutCallingUpstream() {
        when(systemCache.isComplete(SYSTEM)).thenReturn(true);
        when(repository.findBySystemSymbol(SYSTEM)).thenReturn(List.of(waypointEntity()));

        List<JsonNode> result = service.getWaypointsBySystem(SYSTEM, OPERATOR, false, SESSION_HEADER);

        assertThat(result).hasSize(1);
        verifyNoInteractions(spaceTradersClient);
    }

    /**
     * Regression: the listing served whatever rows the system happened to have. A single
     * {@code GET /waypoints/X1-FQ86-B29} stores one row for X1-FQ86, and every later listing
     * of that system answered "one waypoint" — a permanently truncated, wrong answer, since
     * that same non-empty result also suppressed the upstream walk that would have fixed it.
     */
    @Test
    void getWaypointsBySystem_rowsPresentButSystemNeverFullyWalked_fetchesUpstream() throws Exception {
        when(systemCache.isComplete(SYSTEM)).thenReturn(false);
        when(spaceTradersClient.fetchWaypointsBySystem(SYSTEM, SESSION_HEADER))
                .thenReturn(List.of(upstreamWaypoint()));

        List<JsonNode> result = service.getWaypointsBySystem(SYSTEM, OPERATOR, false, SESSION_HEADER);

        assertThat(result).hasSize(1);
        verify(repository, never()).findBySystemSymbol(any());
        verify(spaceTradersClient).fetchWaypointsBySystem(SYSTEM, SESSION_HEADER);
        verify(systemCache).markComplete(SYSTEM);
    }

    // ── cache-miss path ──────────────────────────────────────────────────────

    @Test
    void getWaypoint_cacheMiss_fetchesFromUpstreamAndStores() throws Exception {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
        when(spaceTradersClient.fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER))
                .thenReturn(upstreamWaypoint());

        JsonNode result = service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER);

        assertThat(result.path("symbol").asText()).isEqualTo(SYMBOL);

        ArgumentCaptor<WaypointEntity> captor = ArgumentCaptor.forClass(WaypointEntity.class);
        verify(repository).upsert(captor.capture());
        assertThat(captor.getValue().getSymbol()).isEqualTo(SYMBOL);
        assertThat(captor.getValue().getSystemSymbol()).isEqualTo(SYSTEM);
    }

    /**
     * Regression: a waypoint node with no {@code symbol} was stored anyway, under the empty
     * string, and only failed afterwards while deriving its system symbol — surfacing as a
     * 400 "invalid waypoint symbol" for a request whose symbol was perfectly valid.
     */
    @Test
    void getWaypoint_upstreamWaypointWithoutSymbol_isRejectedAsBadGateway() throws Exception {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
        when(spaceTradersClient.fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER))
                .thenReturn(objectMapper.readTree("""
                        {"type":"ASTEROID","x":10,"y":20}"""));

        assertThatThrownBy(() -> service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getStatus())
                        .isEqualTo(HttpStatus.BAD_GATEWAY));
        verify(repository, never()).upsert(any());
        verify(repository, never()).upsertAll(any());
    }

    // ── symbol validation ────────────────────────────────────────────────────

    /**
     * Regression: only the waypoint paths validated their symbol. A system symbol was passed
     * through to the upstream URL unchecked, so junk reached st-gateway and came back as a
     * 502 or an empty listing instead of a 400.
     */
    @Test
    void getWaypointsBySystem_malformedSystemSymbol_isRejectedBeforeUpstream() {
        assertThatThrownBy(() ->
                service.getWaypointsBySystem("X1 FQ86", OPERATOR, false, SESSION_HEADER))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(spaceTradersClient, repository, systemCache);
    }

    // ── anonymous callers (auth-design.md decisions 2 and 3) ──────────────────────
    // No credential is a legitimate request, not a rejected one: a cache hit needs nothing
    // at all, and only a miss (nothing to serve without calling upstream) turns into a 401.

    @Test
    void getWaypoint_cacheHit_noTokenAtAll_stillSucceeds() {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.of(waypointEntity()));

        JsonNode result = service.getWaypoint(SYMBOL, null, false, null);

        assertThat(result.path("symbol").asText()).isEqualTo(SYMBOL);
        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void getWaypoint_cacheMiss_noToken_throwsUnauthorizedWithoutCallingUpstream() {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getWaypoint(SYMBOL, null, false, null))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getStatus())
                        .isEqualTo(HttpStatus.UNAUTHORIZED));
        verifyNoInteractions(spaceTradersClient);
    }

    // ── forceRefresh path ────────────────────────────────────────────────────

    @Test
    void getWaypoint_forceRefresh_bypassesCacheAndFetchesUpstream() throws Exception {
        when(spaceTradersClient.fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER))
                .thenReturn(upstreamWaypoint());
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.of(waypointEntity()));

        service.getWaypoint(SYMBOL, OPERATOR, true, SESSION_HEADER);

        verify(repository).findBySymbol(SYMBOL);   // the store is asked before the game
        verify(spaceTradersClient).fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER);
    }

    @Test
    void refreshWaypointsBySystem_deletesExistingAndRefetchesAll() throws Exception {
        when(spaceTradersClient.fetchWaypointsBySystem(SYSTEM, SESSION_HEADER))
                .thenReturn(List.of(upstreamWaypoint()));

        List<JsonNode> result = service.refreshWaypointsBySystem(SYSTEM, OPERATOR, SESSION_HEADER);

        assertThat(result).hasSize(1);
        verify(systemCache, never()).isComplete(any());
        verify(repository).deleteBySystemSymbol(SYSTEM);
        verify(repository).upsertAll(any());
        verify(systemCache).markComplete(SYSTEM);
    }

    /**
     * Regression: rows were mapped and written one at a time, so an unusable waypoint part
     * way through a system response left the cache already emptied and half re-filled.
     * Mapping now happens before the first write.
     */
    @Test
    void refreshWaypointsBySystem_unusableWaypointInResponse_leavesTheCacheUntouched() throws Exception {
        when(spaceTradersClient.fetchWaypointsBySystem(SYSTEM, SESSION_HEADER))
                .thenReturn(List.of(upstreamWaypoint(), objectMapper.readTree("""
                        {"type":"MOON"}""")));

        assertThatThrownBy(() ->
                service.refreshWaypointsBySystem(SYSTEM, OPERATOR, SESSION_HEADER))
                .isInstanceOf(ApiException.class);

        verify(repository, never()).deleteBySystemSymbol(any());
        verify(repository, never()).upsert(any());
        verify(systemCache, never()).markComplete(any());
    }

    // ── auth propagation ─────────────────────────────────────────────────────

    /**
     * Regression: the service dropped the caller's header on the floor, so every live
     * fetch reached st-gateway unidentified and queued in the background lane behind
     * autopilot traffic. The header has to survive the whole way down, unchanged.
     */
    @Test
    void getWaypoint_cacheMiss_handsTheCallersSessionToTheClientUnchanged() throws Exception {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
        when(spaceTradersClient.fetchWaypoint(anyString(), anyString(), any()))
                .thenReturn(upstreamWaypoint());

        service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER);

        verify(spaceTradersClient).fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER);
    }

    // ── upstream error propagation ───────────────────────────────────────────

    @Test
    void getWaypoint_upstreamReturns404_propagatesNotFound() {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
        when(spaceTradersClient.fetchWaypoint(any(), any(), any()))
                .thenThrow(new ApiException(HttpStatus.NOT_FOUND, "Not found"));

        assertThatThrownBy(() -> service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getStatus())
                        .isEqualTo(HttpStatus.NOT_FOUND));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private JsonNode upstreamWaypoint() throws Exception {
        return objectMapper.readTree("""
                {"symbol":"X1-FQ86-B29","type":"ASTEROID","systemSymbol":"X1-FQ86","x":10,"y":20}""");
    }

    private WaypointEntity waypointEntity() {
        return new WaypointEntity(SYMBOL, SYSTEM, "ASTEROID", 10, 20, """
                {"symbol":"X1-FQ86-B29","type":"ASTEROID","systemSymbol":"X1-FQ86","x":10,"y":20}""",
                "2024-01-01T00:00:00Z");
    }

    // ── coalescing of concurrent misses (meta#139) ───────────────────────────

    /**
     * Regression: two simultaneous requests for one uncached waypoint both called upstream,
     * spending the shared rate budget twice.
     */
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void getWaypoint_concurrentMisses_shareOneUpstreamCallAndOneUpsert() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger started = new java.util.concurrent.atomic.AtomicInteger();
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
        when(spaceTradersClient.fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER)).thenAnswer(inv -> {
            started.incrementAndGet();
            release.await(15, java.util.concurrent.TimeUnit.SECONDS);
            return upstreamWaypoint();
        });
        var pool = java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        try {
            var leader = pool.submit(() -> service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER));
            de.vnm.navigation.ConcurrencyGates.awaitCalls(started, 1);
            List<Thread> threads = new java.util.concurrent.CopyOnWriteArrayList<>();
            var follower = pool.submit(() -> {
                threads.add(Thread.currentThread());
                return service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER);
            });
            de.vnm.navigation.ConcurrencyGates.awaitParkedInRun(1, threads);
            release.countDown();

            assertThat(leader.get(10, java.util.concurrent.TimeUnit.SECONDS).path("symbol").asText()).isEqualTo(SYMBOL);
            assertThat(follower.get(10, java.util.concurrent.TimeUnit.SECONDS).path("symbol").asText()).isEqualTo(SYMBOL);
            verify(spaceTradersClient, times(1)).fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER);
            verify(repository, times(1)).upsert(any());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void getWaypoint_failedFetch_doesNotPoisonTheNextRequest() throws Exception {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
        when(spaceTradersClient.fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER))
                .thenThrow(new ApiException(HttpStatus.TOO_MANY_REQUESTS, "slow down"))
                .thenReturn(upstreamWaypoint());

        assertThatThrownBy(() -> service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        assertThat(service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER).path("symbol").asText())
                .isEqualTo(SYMBOL);

        verify(spaceTradersClient, times(2)).fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER);
    }

    @Test
    void getWaypoint_anonymousMiss_is401BeforeJoiningAnyFlight() {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getWaypoint(SYMBOL, null, false, null))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
        verifyNoInteractions(spaceTradersClient);
    }

    /** The flight that just finished stored the row: the next elected leader serves it, no upstream call. */
    @Test
    void getWaypoint_rowAppearsAfterTheFirstMiss_leaderServesItWithoutUpstream() {
        when(repository.findBySymbol(SYMBOL))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(waypointEntity()));

        JsonNode result = service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER);

        assertThat(result.path("symbol").asText()).isEqualTo(SYMBOL);
        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void refreshWaypoint_alwaysFetches_evenWhenARowExists() throws Exception {
        when(spaceTradersClient.fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER)).thenReturn(upstreamWaypoint());
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.of(waypointEntity()));

        service.refreshWaypoint(SYMBOL, OPERATOR, SESSION_HEADER);

        verify(spaceTradersClient).fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER);
        verify(repository).findBySymbol(SYMBOL);   // the store is asked before the game
    }

    // ── coalescing: AC2-AC5 at service level (meta#139) ─────────────────────

    private static final String OTHER = "X1-FQ86-C30";

    private JsonNode body(String symbol) {
        return objectMapper.createObjectNode().put("symbol", symbol).put("systemSymbol", SYSTEM)
                .put("type", "ASTEROID").put("x", 1).put("y", 2);
    }

    private static String symbolOf(JsonNode node) {
        return node.path("symbol").asText();
    }

    /** AC4: an anonymous caller never joins a session leader's flight; it gets 401 and the call count stays 1. */
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void getWaypoint_anonymousWhileSessionLeaderInFlight_is401AndNeverJoins() throws Exception {
        try (var gate = new de.vnm.navigation.GatedFetch()) {
            when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
            when(spaceTradersClient.fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER))
                    .thenAnswer(inv -> gate.hold(() -> body(SYMBOL)));
            var leader = gate.leader(() -> service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER));

            assertThatThrownBy(() -> service.getWaypoint(SYMBOL, null, false, null))
                    .isInstanceOf(ApiException.class)
                    .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
            gate.release();

            assertThat(symbolOf(leader.get(10, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(SYMBOL);
            verify(spaceTradersClient, times(1)).fetchWaypoint(any(), any(), any());
        }
    }

    /** AC3: a different symbol is its own flight and gets its own body while the first is still in flight. */
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void getWaypoint_differentSymbolsConcurrently_doNotCoalesce() throws Exception {
        try (var gate = new de.vnm.navigation.GatedFetch()) {
            when(repository.findBySymbol(any())).thenReturn(Optional.empty());
            when(spaceTradersClient.fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER))
                    .thenAnswer(inv -> gate.hold(() -> body(SYMBOL)));
            when(spaceTradersClient.fetchWaypoint(SYSTEM, OTHER, SESSION_HEADER)).thenReturn(body(OTHER));
            var leader = gate.leader(() -> service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER));

            assertThat(symbolOf(service.getWaypoint(OTHER, OPERATOR, false, SESSION_HEADER))).isEqualTo(OTHER);
            gate.release();

            assertThat(symbolOf(leader.get(10, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(SYMBOL);
            verify(spaceTradersClient, times(1)).fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER);
            verify(spaceTradersClient, times(1)).fetchWaypoint(SYSTEM, OTHER, SESSION_HEADER);
        }
    }

    /** AC5: concurrent forced refreshes share one call. */
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void refreshWaypoint_concurrentRefreshes_shareOneUpstreamCall() throws Exception {
        try (var gate = new de.vnm.navigation.GatedFetch()) {
            when(spaceTradersClient.fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER))
                    .thenAnswer(inv -> gate.hold(() -> body(SYMBOL)));
            var leader = gate.leader(() -> service.refreshWaypoint(SYMBOL, OPERATOR, SESSION_HEADER));
            var follower = gate.follower(() -> service.refreshWaypoint(SYMBOL, OPERATOR, SESSION_HEADER));
            gate.awaitFollowers(1);
            gate.release();

            assertThat(symbolOf(leader.get(10, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(SYMBOL);
            assertThat(symbolOf(follower.get(10, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(SYMBOL);
            verify(spaceTradersClient, times(1)).fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER);
            verify(repository, times(1)).upsert(any());
        }
    }

    /** AC5, intended: a forced refresh arriving while a non-forced leader is in flight joins it. */
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void refreshWaypoint_joiningANonForcedLeader_sharesItsCall() throws Exception {
        try (var gate = new de.vnm.navigation.GatedFetch()) {
            when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
            when(spaceTradersClient.fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER))
                    .thenAnswer(inv -> gate.hold(() -> body(SYMBOL)));
            var leader = gate.leader(() -> service.getWaypoint(SYMBOL, OPERATOR, false, SESSION_HEADER));
            var follower = gate.follower(() -> service.refreshWaypoint(SYMBOL, OPERATOR, SESSION_HEADER));
            gate.awaitFollowers(1);
            gate.release();

            assertThat(symbolOf(leader.get(10, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(SYMBOL);
            assertThat(symbolOf(follower.get(10, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(SYMBOL);
            verify(spaceTradersClient, times(1)).fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER);
        }
    }

    /** AC5: after a flight completes, a forced refresh starts a new one. */
    @Test
    void refreshWaypoint_sequentialRefreshes_eachFetch() {
        when(spaceTradersClient.fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER)).thenReturn(body(SYMBOL));

        service.refreshWaypoint(SYMBOL, OPERATOR, SESSION_HEADER);
        service.refreshWaypoint(SYMBOL, OPERATOR, SESSION_HEADER);

        verify(spaceTradersClient, times(2)).fetchWaypoint(SYSTEM, SYMBOL, SESSION_HEADER);
    }
}
