package de.vnm.navigation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.auth.Session;
import de.vnm.navigation.model.LocationDataEntity;
import de.vnm.navigation.repository.LocationDataRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.Optional;

/**
 * The cache-then-fetch sequence shared by every SpaceTraders resource keyed by a single
 * waypoint symbol (shipyard). Subclasses supply only what actually differs: the
 * table-backed repository, the upstream call and a label for logs and errors. A stored row
 * never expires on its own.
 *
 * <p>The sequence is: validate the symbol, serve the stored row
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

    protected CachedResourceService(LocationDataRepository repository, ObjectMapper objectMapper,
                                    String label) {
        this.repository = repository;
        this.json = new CachedJson(objectMapper);
        this.label = label;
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
            if (cached.isPresent()) {
                log.debug("Cache hit for {}", context);
                return stored(cached.get(), context);
            }
        }

        LiveFetch.requireSession(session, context);
        // Concurrent misses for one symbol share one upstream call and one upsert.
        return flight.run(waypointSymbol, () -> {
            // Also on forceRefresh: a store that is away is found out before the game call, not after it.
            // Otherwise: a flight that finished just before this one was elected has stored the row.
            Optional<LocationDataEntity> stored = repository.findBySymbol(waypointSymbol);
            if (!forceRefresh && stored.isPresent()) {
                return stored(stored.get(), context);
            }
            log.debug("Cache miss for {} — fetching from SpaceTraders", context);
            JsonNode data = fetchUpstream(systemSymbol, waypointSymbol, callerAuthorization);
            Instant readAt = Instant.now();
            repository.upsert(new LocationDataEntity(
                    waypointSymbol, systemSymbol, json.write(data, context), readAt.toString()));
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
}
