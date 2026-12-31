package de.vnm.navigation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.auth.Session;
import de.vnm.navigation.model.LocationDataEntity;
import de.vnm.navigation.repository.LocationDataRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * The cache-then-fetch sequence shared by every SpaceTraders resource keyed by a single
 * waypoint symbol (market, shipyard). Subclasses supply only what actually differs: the
 * table-backed repository, the upstream call, a label for logs and errors, and how long a
 * cached row stays good.
 *
 * <p>The sequence is: validate the symbol, serve a fresh cached row (for a visitor, any stored row)
 * if one exists and the caller did not ask for a refresh, otherwise require a signed-in caller, fetch, store, return.
 *
 * <p>{@code callerAuthorization} is threaded through explicitly, next to {@code session}
 * and {@code forceRefresh}, rather than being read from ambient request state. It is a
 * plain {@code String} because {@code client} may not import from {@code auth} — and
 * because what st-gateway needs is literally the inbound header's bytes.
 */
public abstract class CachedResourceService {

    private final Logger log = LoggerFactory.getLogger(getClass());

    private final LocationDataRepository repository;
    private final CachedJson json;
    private final String label;
    private final SingleFlight<Answer> flight = new SingleFlight<>();

    /** How long a cached row stays servable to a signed-in caller (a visitor is served any stored row); {@code null} means it never expires on its own. */
    private final Duration ttl;

    protected CachedResourceService(LocationDataRepository repository, ObjectMapper objectMapper,
                                    String label, Duration ttl) {
        if (ttl != null && ttl.isNegative()) {
            throw new IllegalArgumentException(label + " cache TTL must not be negative: " + ttl);
        }
        this.repository = repository;
        this.json = new CachedJson(objectMapper);
        this.label = label;
        this.ttl = ttl;
    }

    /**
     * @param data   the resource, as SpaceTraders sent it
     * @param readAt when {@code data} was read from the game; {@code null} if the stored time is unreadable
     */
    public record Answer(JsonNode data, Instant readAt) {}

    /** Fetch this resource for one waypoint from SpaceTraders. */
    protected abstract JsonNode fetchUpstream(String systemSymbol, String waypointSymbol,
                                              String callerAuthorization);

    /**
     * Whether a fetched answer says less than the stored row and must leave it, time included, as it
     * is. The caller still gets the fetched answer. By default every answer replaces the row.
     */
    protected boolean keepsStoredRow(String waypointSymbol, JsonNode fetched) {
        return false;
    }

    /**
     * @param waypointSymbol      waypoint the resource belongs to, e.g. {@code X1-FQ86-B29}
     * @param session             the verified caller, or {@code null} for an anonymous,
     *                            cache-only read
     * @param forceRefresh        when {@code true}, skip the cache and re-fetch
     * @param callerAuthorization the caller's inbound {@code Authorization} header, forwarded
     *                            unchanged to st-gateway so it can assign the interactive
     *                            lane; {@code null} when the caller presented none
     */
    public Answer get(String waypointSymbol, Session session, boolean forceRefresh,
                        String callerAuthorization) {
        String systemSymbol = Symbols.systemOf(waypointSymbol);
        String context = label + " " + waypointSymbol;

        if (!forceRefresh) {
            Optional<LocationDataEntity> cached = repository.findBySymbol(waypointSymbol);
            if (cached.isPresent() && (isFresh(cached.get()) || servedToVisitor(session))) {
                log.debug("Cache hit for {}", context);
                return stored(cached.get(), context);
            }
        }

        LiveFetch.requireSession(session, context);
        // Concurrent misses for one symbol share one upstream call and one upsert.
        return flight.run(waypointSymbol, () -> {
            if (!forceRefresh) {
                // A flight that finished just before this one was elected has stored the row.
                Optional<LocationDataEntity> stored = repository.findBySymbol(waypointSymbol);
                if (stored.isPresent() && isFresh(stored.get())) {
                    return stored(stored.get(), context);
                }
            }
            log.debug("Cache miss for {} — fetching from SpaceTraders", context);
            JsonNode data = fetchUpstream(systemSymbol, waypointSymbol, callerAuthorization);
            Instant readAt = Instant.now();
            if (!keepsStoredRow(waypointSymbol, data)) {
                repository.upsert(new LocationDataEntity(
                        waypointSymbol, systemSymbol, json.write(data, context), readAt.toString()));
            }
            return new Answer(data, readAt);
        });
    }

    /** Force-fetch from SpaceTraders and update the cache. */
    public Answer refresh(String waypointSymbol, Session session, String callerAuthorization) {
        return get(waypointSymbol, session, true, callerAuthorization);
    }

    private Answer stored(LocationDataEntity row, String context) {
        return new Answer(json.read(row.getRawJson(), context), CachedJson.fetchedAtOrNull(row.getFetchedAt()));
    }

    /**
     * A visitor (no session) gets the stored row whatever its age: it can never cause a game
     * call, and the operator's view is the same numbers (auth-design decision 3). With
     * caching off ({@code ttl} zero) nothing is served from the store to anyone.
     */
    private boolean servedToVisitor(Session session) {
        return session == null && (ttl == null || !ttl.isZero());
    }

    private boolean isFresh(LocationDataEntity entity) {
        if (ttl == null) {
            return true;
        }
        if (ttl.isZero()) {
            // "Caching off" has to hold unconditionally. Deriving it from the comparison
            // below would leave a row stamped at or after "now" — a clock stepped back, a
            // restored database — reading as a hit on a service configured not to cache.
            return false;
        }
        Instant fetchedAt = CachedJson.fetchedAtOrNull(entity.getFetchedAt());
        return fetchedAt != null && !fetchedAt.isBefore(Instant.now().minus(ttl));
    }
}
