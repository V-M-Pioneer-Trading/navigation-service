package de.vnm.navigation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.auth.Session;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.exception.ApiException;
import de.vnm.navigation.model.LocationDataEntity;
import de.vnm.navigation.repository.ShipyardRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ShipyardServiceTest {

    @Mock ShipyardRepository repository;
    @Mock SpaceTradersClient spaceTradersClient;

    ShipyardService service;
    ObjectMapper objectMapper = new ObjectMapper();

    private static final Session OPERATOR = new Session("user_test", "operator", java.util.List.of("universe:refresh"));
    private static final String SYMBOL = "X1-FQ86-B29";
    private static final String SYSTEM = "X1-FQ86";
    /** What the controller hands down: the caller's inbound header, forwarded verbatim. */
    private static final String SESSION_HEADER = "Bearer eyJhbGciOiJSUzI1NiJ9.e30.c2ln";

    @BeforeEach
    void setUp() {
        service = new ShipyardService(repository, spaceTradersClient, objectMapper);
    }

    @Test
    void get_cacheHit_returnsDataWithoutCallingUpstream() {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.of(shipyardEntity()));

        JsonNode result = service.get(SYMBOL, OPERATOR, false, SESSION_HEADER).data();

        assertThat(result.path("symbol").asText()).isEqualTo(SYMBOL);
        verifyNoInteractions(spaceTradersClient);
    }

    /** Shipyards have no TTL: a row from 2024 is still a hit. */
    @Test
    void get_veryOldCacheRow_isStillServed() {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.of(shipyardEntity()));

        service.get(SYMBOL, OPERATOR, false, SESSION_HEADER);

        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void get_cacheMiss_fetchesFromUpstreamAndStores() throws Exception {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
        when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER))
                .thenReturn(upstreamShipyard());

        service.get(SYMBOL, OPERATOR, false, SESSION_HEADER);

        ArgumentCaptor<LocationDataEntity> captor = ArgumentCaptor.forClass(LocationDataEntity.class);
        verify(repository).upsert(captor.capture());
        assertThat(captor.getValue().getSymbol()).isEqualTo(SYMBOL);
        assertThat(captor.getValue().getSystemSymbol()).isEqualTo(SYSTEM);
    }

    @Test
    void refresh_bypassesCacheAndFetchesUpstream() throws Exception {
        when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER))
                .thenReturn(upstreamShipyard());

        service.refresh(SYMBOL, OPERATOR, SESSION_HEADER);

        verify(repository).findBySymbol(SYMBOL);   // the store is asked before the game
        verify(spaceTradersClient).fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER);
    }

    // ── anonymous callers (auth-design.md decision 18) ──────────────────────

    @Test
    void get_cacheHit_noTokenAtAll_stillSucceeds() {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.of(shipyardEntity()));

        JsonNode result = service.get(SYMBOL, null, false, null).data();

        assertThat(result.path("symbol").asText()).isEqualTo(SYMBOL);
        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void get_cacheMiss_noToken_throwsUnauthorizedWithoutCallingUpstream() {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.get(SYMBOL, null, false, null))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getStatus())
                        .isEqualTo(HttpStatus.UNAUTHORIZED));
        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void get_malformedSymbol_rejectedBeforeTouchingTheCache() {
        assertThatThrownBy(() -> service.get("NOSEPARATOR", OPERATOR, false, SESSION_HEADER))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(repository, spaceTradersClient);
    }

    /** Regression: simultaneous misses each called upstream; they now share one call and one upsert. */
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void get_concurrentMisses_shareOneUpstreamCallAndOneUpsert() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger started = new java.util.concurrent.atomic.AtomicInteger();
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
        when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER)).thenAnswer(inv -> {
            started.incrementAndGet();
            release.await(15, java.util.concurrent.TimeUnit.SECONDS);
            return upstreamShipyard();
        });
        var pool = java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        try {
            var leader = pool.submit(() -> service.get(SYMBOL, OPERATOR, false, SESSION_HEADER));
            de.vnm.navigation.ConcurrencyGates.awaitCalls(started, 1);
            java.util.List<Thread> threads = new java.util.concurrent.CopyOnWriteArrayList<>();
            var follower = pool.submit(() -> {
                threads.add(Thread.currentThread());
                return service.get(SYMBOL, OPERATOR, false, SESSION_HEADER);
            });
            de.vnm.navigation.ConcurrencyGates.awaitParkedInRun(1, threads);
            release.countDown();

            assertThat(leader.get(10, java.util.concurrent.TimeUnit.SECONDS).data().path("symbol").asText()).isEqualTo(SYMBOL);
            assertThat(follower.get(10, java.util.concurrent.TimeUnit.SECONDS).data().path("symbol").asText()).isEqualTo(SYMBOL);
            verify(spaceTradersClient, times(1)).fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER);
            verify(repository, times(1)).upsert(any());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void get_failedFetch_doesNotPoisonTheNextRequest() throws Exception {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
        when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER))
                .thenThrow(new ApiException(HttpStatus.BAD_GATEWAY, "unreadable"))
                .thenReturn(upstreamShipyard());

        assertThatThrownBy(() -> service.get(SYMBOL, OPERATOR, false, SESSION_HEADER))
                .isInstanceOf(ApiException.class);
        assertThat(service.get(SYMBOL, OPERATOR, false, SESSION_HEADER).data().path("symbol").asText()).isEqualTo(SYMBOL);

        verify(spaceTradersClient, times(2)).fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER);
    }

    /** The flight that just finished stored a row: the elected leader serves it, no upstream call. */
    @Test
    void get_storedRowAppearsAfterTheFirstMiss_leaderServesItWithoutUpstream() {
        when(repository.findBySymbol(SYMBOL))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(shipyardEntity()));

        assertThat(service.get(SYMBOL, OPERATOR, false, SESSION_HEADER).data().path("symbol").asText()).isEqualTo(SYMBOL);
        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void refresh_alwaysFetches_evenWhenARowExists() throws Exception {
        when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.of(shipyardEntity()));
        when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER)).thenReturn(upstreamShipyard());

        service.refresh(SYMBOL, OPERATOR, SESSION_HEADER);

        verify(spaceTradersClient).fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER);
        verify(repository).findBySymbol(SYMBOL);
    }

    /** AC4: an anonymous caller never joins a session leader's flight; it gets 401 and the call count stays 1. */
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void get_anonymousWhileSessionLeaderInFlight_is401AndNeverJoins() throws Exception {
        try (var gate = new de.vnm.navigation.GatedFetch()) {
            when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
            when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER))
                    .thenAnswer(inv -> gate.hold(() -> body(SYMBOL)));
            var leader = gate.leader(() -> service.get(SYMBOL, OPERATOR, false, SESSION_HEADER));

            assertThatThrownBy(() -> service.get(SYMBOL, null, false, null))
                    .isInstanceOf(ApiException.class)
                    .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
            gate.release();

            assertThat(symbolOf(leader.get(10, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(SYMBOL);
            verify(spaceTradersClient, times(1)).fetchShipyard(any(), any(), any());
        }
    }

    /** AC3: a different symbol is its own flight and gets its own body while the first is still in flight. */
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void get_differentSymbolsConcurrently_doNotCoalesce() throws Exception {
        try (var gate = new de.vnm.navigation.GatedFetch()) {
            when(repository.findBySymbol(any())).thenReturn(Optional.empty());
            when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER))
                    .thenAnswer(inv -> gate.hold(() -> body(SYMBOL)));
            when(spaceTradersClient.fetchShipyard(SYSTEM, OTHER, SESSION_HEADER)).thenReturn(body(OTHER));
            var leader = gate.leader(() -> service.get(SYMBOL, OPERATOR, false, SESSION_HEADER));

            assertThat(symbolOf(service.get(OTHER, OPERATOR, false, SESSION_HEADER))).isEqualTo(OTHER);
            gate.release();

            assertThat(symbolOf(leader.get(10, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(SYMBOL);
            verify(spaceTradersClient, times(1)).fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER);
            verify(spaceTradersClient, times(1)).fetchShipyard(SYSTEM, OTHER, SESSION_HEADER);
        }
    }

    /** AC5: concurrent forced refreshes share one call. */
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void refresh_concurrentRefreshes_shareOneUpstreamCall() throws Exception {
        try (var gate = new de.vnm.navigation.GatedFetch()) {
            when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER))
                    .thenAnswer(inv -> gate.hold(() -> body(SYMBOL)));
            var leader = gate.leader(() -> service.refresh(SYMBOL, OPERATOR, SESSION_HEADER));
            var follower = gate.follower(() -> service.refresh(SYMBOL, OPERATOR, SESSION_HEADER));
            gate.awaitFollowers(1);
            gate.release();

            assertThat(symbolOf(leader.get(10, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(SYMBOL);
            assertThat(symbolOf(follower.get(10, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(SYMBOL);
            verify(spaceTradersClient, times(1)).fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER);
            verify(repository, times(1)).upsert(any());
        }
    }

    /** AC5, intended: a forced refresh arriving while a non-forced leader is in flight joins it. */
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void refresh_joiningANonForcedLeader_sharesItsCall() throws Exception {
        try (var gate = new de.vnm.navigation.GatedFetch()) {
            when(repository.findBySymbol(SYMBOL)).thenReturn(Optional.empty());
            when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER))
                    .thenAnswer(inv -> gate.hold(() -> body(SYMBOL)));
            var leader = gate.leader(() -> service.get(SYMBOL, OPERATOR, false, SESSION_HEADER));
            var follower = gate.follower(() -> service.refresh(SYMBOL, OPERATOR, SESSION_HEADER));
            gate.awaitFollowers(1);
            gate.release();

            assertThat(symbolOf(leader.get(10, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(SYMBOL);
            assertThat(symbolOf(follower.get(10, java.util.concurrent.TimeUnit.SECONDS))).isEqualTo(SYMBOL);
            verify(spaceTradersClient, times(1)).fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER);
        }
    }

    /** AC5: after a flight completes, a forced refresh starts a new one. */
    @Test
    void refresh_sequentialRefreshes_eachFetch() {
        when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER)).thenReturn(body(SYMBOL));

        service.refresh(SYMBOL, OPERATOR, SESSION_HEADER);
        service.refresh(SYMBOL, OPERATOR, SESSION_HEADER);

        verify(spaceTradersClient, times(2)).fetchShipyard(SYSTEM, SYMBOL, SESSION_HEADER);
    }

    private static final String OTHER = "X1-FQ86-C30";

    private JsonNode body(String symbol) {
        return objectMapper.createObjectNode().put("symbol", symbol).set("shipTypes", objectMapper.createArrayNode());
    }

    private static String symbolOf(CachedResourceService.Answer answer) {
        return answer.data().path("symbol").asText();
    }

    private JsonNode upstreamShipyard() throws Exception {
        return objectMapper.readTree("""
                {"symbol":"X1-FQ86-B29","shipTypes":[]}""");
    }

    private LocationDataEntity shipyardEntity() {
        return new LocationDataEntity(SYMBOL, SYSTEM, """
                {"symbol":"X1-FQ86-B29","shipTypes":[]}""", "2024-01-01T00:00:00Z");
    }
}
