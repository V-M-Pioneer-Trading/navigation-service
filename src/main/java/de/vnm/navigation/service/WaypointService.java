package de.vnm.navigation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.auth.Session;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.exception.ApiException;
import de.vnm.navigation.model.WaypointEntity;
import de.vnm.navigation.repository.SystemCacheRepository;
import de.vnm.navigation.repository.SystemRepository;
import de.vnm.navigation.repository.UniverseStateRepository;
import de.vnm.navigation.repository.WaypointRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Waypoint access.
 *
 * <h3>Cache policy</h3>
 * A waypoint is fetched on first miss and stored indefinitely — waypoints do not move.
 * Refresh happens only when the caller asks for it.
 *
 * <h3>Whole-system listings</h3>
 * A system listing is only served from cache once a <em>complete</em> walk of that system
 * has been recorded in {@code system_fetches}. Rows alone are not enough: a single
 * {@code GET /waypoints/{symbol}} stores one row for the system, and treating that as a
 * cache hit made the listing endpoint answer "this system has one waypoint" forever.
 *
 * <h3>Who may fetch live</h3>
 * A cache hit needs no identity at all, which is what makes reads public; a live fetch
 * requires a session auth-service verified (auth-design.md decisions 2, 3 and 21). The upstream
 * game credential is st-gateway's concern, not this service's (decision 5) — but the
 * caller's own session is forwarded to it verbatim, which is how the gateway knows to
 * put an operator's lookup in the interactive lane (decision 2).
 */
@Service
public class WaypointService {

    private static final Logger log = LoggerFactory.getLogger(WaypointService.class);
    private static final String REFRESH_SUFFIX = "#refresh";

    private final WaypointRepository repository;
    private final SystemCacheRepository systemCache;
    private final UniverseStateRepository universe;
    private final SpaceTradersClient spaceTradersClient;
    private final SystemCharting charting;
    private final CachedJson json;
    private final SingleFlight<JsonNode> flight = new SingleFlight<>();
    /** The upstream page reads of a system: one per system at a time, for every walk (GET or POST). */
    private final SingleFlight<List<JsonNode>> pageFlights = new SingleFlight<>();
    /**
     * A whole walk, read to commit. Key {@code <system>} for every GET, {@code <system>#refresh}
     * for a POST: the two have different outcome rules (best effort vs all or nothing), so
     * neither takes the other's outcome; both share the pages through {@link #pageFlights}.
     */
    private final SingleFlight<List<JsonNode>> walks = new SingleFlight<>();
    private final TransactionTemplate transaction;

    public WaypointService(WaypointRepository repository,
                           SystemCacheRepository systemCache,
                           SpaceTradersClient spaceTradersClient,
                           SystemRepository systems,
                           UniverseStateRepository universe,
                           ObjectMapper objectMapper,
                           PlatformTransactionManager transactionManager) {
        this.transaction = new TransactionTemplate(transactionManager);
        this.repository = repository;
        this.systemCache = systemCache;
        this.universe = universe;
        this.spaceTradersClient = spaceTradersClient;
        this.charting = new SystemCharting(spaceTradersClient, systems);
        this.json = new CachedJson(objectMapper);
    }

    /**
     * Return a waypoint by symbol, fetching from SpaceTraders on cache miss.
     *
     * @param symbol              waypoint symbol, e.g. {@code X1-FQ86-B29}
     * @param session             the verified caller, or {@code null} for an anonymous,
     *                            cache-only read
     * @param forceRefresh        when {@code true}, bypass the cache and re-fetch
     * @param callerAuthorization the caller's inbound {@code Authorization} header, forwarded
     *                            unchanged to st-gateway so it can assign the interactive
     *                            lane; {@code null} when the caller presented none
     */
    public JsonNode getWaypoint(String symbol, Session session, boolean forceRefresh,
                                String callerAuthorization) {
        String systemSymbol = Symbols.systemOf(symbol);
        String context = "waypoint " + symbol;

        if (!forceRefresh) {
            Optional<WaypointEntity> cached = repository.findBySymbol(symbol);
            if (cached.isPresent()) {
                log.debug("Cache hit for {}", context);
                return json.read(cached.get().getRawJson(), context);
            }
        }

        LiveFetch.requireSession(session, context);
        // A walk of this system that is running now will store this row: wait for it, then the
        // in-flight recheck below finds it and no game call is made. Also on forceRefresh,
        // so a refresh lands after the walk and the walk's commit cannot overwrite it.
        walks.awaitLive(systemSymbol);
        walks.awaitLive(systemSymbol + REFRESH_SUFFIX);
        // Concurrent misses for one symbol share one upstream call, mapping and upsert.
        return flight.run(symbol, () -> {
            if (!forceRefresh) {
                // A flight that finished just before this one was elected has stored the row.
                Optional<WaypointEntity> stored = repository.findBySymbol(symbol);
                if (stored.isPresent()) {
                    return json.read(stored.get().getRawJson(), context);
                }
            }
            log.debug("Cache miss for {} — fetching from SpaceTraders", context);
            JsonNode data = spaceTradersClient.fetchWaypoint(systemSymbol, symbol, callerAuthorization);
            repository.upsert(toEntity(data));
            return data;
        });
    }

    /**
     * Return every waypoint in a system, fetching the whole system on cache miss.
     *
     * <p>The upstream reads run outside any transaction and are shared by concurrent walks of
     * the system; only the write is transactional: the refresh replaces the system's rows, and a
     * failure part-way through must leave the previous listing intact rather than a half-written one.
     *
     * @param forceRefresh        when {@code true}, bypass the cache and re-walk the system
     * @param callerAuthorization the caller's inbound {@code Authorization} header, forwarded
     *                            unchanged on every page of the walk
     */
    public List<JsonNode> getWaypointsBySystem(String systemSymbol, Session session,
                                               boolean forceRefresh, String callerAuthorization) {
        return walkSystem(systemSymbol, session, forceRefresh, false, callerAuthorization);
    }

    private List<JsonNode> walkSystem(String systemSymbol, Session session, boolean forceRefresh,
                                      boolean explicitRefresh, String callerAuthorization) {
        Symbols.requireSystem(systemSymbol);
        String context = "system " + systemSymbol;

        if (!forceRefresh && systemCache.isComplete(systemSymbol)) {
            return cachedListing(systemSymbol, context);
        }

        // Before joining or leading any flight: an anonymous caller never takes a session's result.
        LiveFetch.requireSession(session, context);
        String key = explicitRefresh ? systemSymbol + REFRESH_SUFFIX : systemSymbol;
        // The leader's header serves every upstream call of the flight, and followers get its list or its error.
        return walks.run(key, () -> {
            if (!forceRefresh && systemCache.isComplete(systemSymbol)) {
                // A flight that finished just before this one was elected has stored the listing.
                return cachedListing(systemSymbol, context);
            }
            return lead(systemSymbol, context, explicitRefresh, callerAuthorization);
        });
    }

    private List<JsonNode> cachedListing(String systemSymbol, String context) {
        List<WaypointEntity> cached = repository.findBySystemSymbol(systemSymbol);
        log.debug("Cache hit for {} ({} waypoints)", context, cached.size());
        return cached.stream()
                     .map(e -> json.read(e.getRawJson(), "waypoint " + e.getSymbol()))
                     .toList();
    }

    /** One walk, every read outside the transaction, then one short write transaction. */
    private List<JsonNode> lead(String systemSymbol, String context, boolean explicitRefresh,
                                String callerAuthorization) {
        // The one place the known-systems step (meta#201) runs: only on a first walk or an
        // explicit refresh. A forceRefresh GET of a system with a marker stays a plain walk.
        long generation = universe.generation();   // before any game read of this walk
        boolean hasMarker = !explicitRefresh && systemCache.isComplete(systemSymbol);
        SystemCharting.Bundle chart = hasMarker
                ? null : charting.bundle(systemSymbol, explicitRefresh, callerAuthorization);
        try {
            if (chart != null) {
                chart.readOwn();
            }
            log.debug("Cache miss for {} — fetching all waypoints from SpaceTraders", context);
            List<JsonNode> fetched = pageFlights.run(systemSymbol,
                    () -> spaceTradersClient.fetchWaypointsBySystem(systemSymbol, callerAuthorization));

            // Map before writing: an unusable waypoint in the response aborts the refresh
            // while the previously cached listing is still on disk.
            List<WaypointEntity> rows = fetched.stream().map(this::toEntity).toList();
            if (chart != null) {
                chart.readAround(fetched);
            }
            transaction.executeWithoutResult(status -> {
                if (universe.generation() != generation) {
                    // A reset was seen while this walk read the game (meta#309): these rows are of
                    // the old universe, so nothing is stored and the next walk reads again.
                    log.info("Not storing {}: the universe was reset during its walk", context);
                    return;
                }
                repository.deleteBySystemSymbol(systemSymbol);
                rows.forEach(repository::upsert);
                systemCache.markComplete(systemSymbol);
                if (chart != null) {
                    chart.write();
                }
            });
            return fetched;
        } finally {
            if (chart != null) {
                chart.release();   // after the commit, or after any failure
            }
        }
    }

    /** Force-refresh a single waypoint from SpaceTraders and update the cache. */
    public JsonNode refreshWaypoint(String symbol, Session session, String callerAuthorization) {
        return getWaypoint(symbol, session, true, callerAuthorization);
    }

    /**
     * Force-refresh every waypoint in a system and replace the cached listing.
     *
     * <p>Reads outside the transaction and writes inside one, as {@link #getWaypointsBySystem}.
     */
    public List<JsonNode> refreshWaypointsBySystem(String systemSymbol, Session session,
                                                   String callerAuthorization) {
        return walkSystem(systemSymbol, session, true, true, callerAuthorization);
    }

    private WaypointEntity toEntity(JsonNode node) {
        String symbol = node.path("symbol").asText();
        if (symbol.isBlank()) {
            // Storing this would key a row on "" and poison every later lookup.
            throw new ApiException(HttpStatus.BAD_GATEWAY,
                    "SpaceTraders returned a waypoint without a symbol");
        }
        String systemSymbol = node.path("systemSymbol").asText();
        if (systemSymbol.isBlank()) {
            systemSymbol = Symbols.systemOf(symbol);
        }
        return new WaypointEntity(
                symbol,
                systemSymbol,
                node.path("type").asText("UNKNOWN"),
                node.path("x").asInt(0),
                node.path("y").asInt(0),
                json.write(node, "waypoint " + symbol),
                Instant.now().toString());
    }
}
