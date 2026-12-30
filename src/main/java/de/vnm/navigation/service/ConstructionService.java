package de.vnm.navigation.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.api.schema.ConstructionMaterial;
import de.vnm.navigation.api.schema.ConstructionSite;
import de.vnm.navigation.api.schema.ConstructionSiteResponse;
import de.vnm.navigation.auth.Session;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.exception.ApiException;
import de.vnm.navigation.model.LocationDataEntity;
import de.vnm.navigation.repository.ConstructionSiteRepository;
import de.vnm.navigation.repository.UniverseStateRepository;
import de.vnm.navigation.repository.WaypointRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Stored construction sites (meta#520). A read is from the store alone, for everyone. Two
 * writers: a supply's answer handed over by the caller (no game call) and the operator's
 * refresh (one game call). A site stored as complete ends the construction of its waypoint,
 * in the same transaction.
 *
 * <p>Units on a site only grow, and two supply answers can cross on the way back, so a
 * hand-over that is lower than the stored row is dropped.
 */
@Service
public class ConstructionService {

    private static final Logger log = LoggerFactory.getLogger(ConstructionService.class);

    /** A validated answer of the game about one site. */
    record Site(String symbol, boolean isComplete, List<ConstructionMaterial> materials) {}

    private final ConstructionSiteRepository sites;
    private final WaypointRepository waypoints;
    private final UniverseStateRepository universe;
    private final SpaceTradersClient client;
    private final ObjectMapper mapper;
    private final CachedJson json;
    private final TransactionTemplate transaction;
    private final SingleFlight<ConstructionSiteResponse> refreshes = new SingleFlight<>();

    public ConstructionService(ConstructionSiteRepository sites, WaypointRepository waypoints,
                               UniverseStateRepository universe, SpaceTradersClient client,
                               ObjectMapper mapper, PlatformTransactionManager transactionManager) {
        this.sites = sites;
        this.waypoints = waypoints;
        this.universe = universe;
        this.client = client;
        this.mapper = mapper;
        this.json = new CachedJson(mapper);
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public ConstructionSiteResponse read(String symbol) {
        Symbols.systemOf(symbol);
        ConstructionSite site = sites.findBySymbol(symbol).map(row -> {
            Site stored = stored(row);
            // The waypoint may have been re-read as finished without any supply of ours.
            return new ConstructionSite(stored.isComplete() || waypointIsFinished(symbol),
                    row.getFetchedAt(), stored.materials());
        }).orElse(null);
        return new ConstructionSiteResponse(symbol, site);
    }

    /** One game call, shared by concurrent clicks; none when the stored waypoint is finished (409). */
    public ConstructionSiteResponse refresh(String symbol, Session session, String callerAuthorization) {
        String system = Symbols.systemOf(symbol);
        String context = "construction site " + symbol;
        LiveFetch.requireSession(session, context);
        return refreshes.run(symbol, () -> {
            if (waypointIsFinished(symbol)) {
                throw new ApiException(HttpStatus.CONFLICT, "The stored waypoint is not under construction.");
            }
            long generation = universe.generation();   // before the game read
            String before = version(symbol);
            Site fresh = fromGame(client.fetchConstruction(system, symbol, callerAuthorization), symbol);
            Instant readAt = Instant.now();
            transaction.executeWithoutResult(status -> {
                if (universe.generation() != generation) {
                    log.info("Not storing the {}: the universe was reset during its read", context);
                    throw new ApiException(HttpStatus.CONFLICT,
                            "The universe was reset while the site was read; nothing was stored. Click again.");
                }
                // A supply handed over while we read may be newer than our answer; else ours repairs the row.
                if (Objects.equals(before, version(symbol))) {
                    store(fresh, readAt);
                } else {
                    handOver(fresh, readAt);
                }
            });
            return read(symbol);
        });
    }

    /** Stores a supply's answer unless the stored row is already ahead of it. The caller owns the transaction. */
    void handOver(Site site, Instant receivedAt) {
        boolean behind = sites.findBySymbol(site.symbol()).map(row -> isBehind(site, stored(row))).orElse(false);
        if (!behind) {
            Instant now = Instant.now();
            store(site, receivedAt.isAfter(now) ? now : receivedAt);
        }
    }

    /** @throws IllegalArgumentException when the node is not a construction site as the game sends it */
    static Site parse(JsonNode construction) {
        String symbol = ObservationService.text(construction, "symbol");
        Symbols.systemOf(symbol);
        JsonNode complete = construction.path("isComplete");
        if (!complete.isBoolean()) {
            throw new IllegalArgumentException("isComplete must be a boolean");
        }
        List<ConstructionMaterial> materials = new ArrayList<>();
        for (JsonNode material : ObservationService.elements(ObservationService.array(construction, "materials"))) {
            materials.add(new ConstructionMaterial(
                    Symbols.requireGood(ObservationService.text(material, "tradeSymbol")),
                    units(material, "required"), units(material, "fulfilled")));
        }
        return new Site(symbol, complete.asBoolean(), materials);
    }

    private static int units(JsonNode material, String field) {
        ObservationService.integer(material, field);
        int value = material.path(field).asInt();
        if (value < 0) {
            throw new IllegalArgumentException(field + " must not be negative");
        }
        return value;
    }

    private static boolean isBehind(Site fresh, Site stored) {
        if (stored.isComplete() && !fresh.isComplete()) {
            return true;
        }
        return stored.materials().stream().anyMatch(known -> fresh.materials().stream()
                .filter(m -> m.tradeSymbol().equals(known.tradeSymbol()))
                .mapToInt(ConstructionMaterial::fulfilled)
                .findFirst().orElse(0) < known.fulfilled());
    }

    private void store(Site site, Instant readAt) {
        sites.upsert(new LocationDataEntity(site.symbol(), Symbols.systemOf(site.symbol()),
                json.write(mapper.valueToTree(site), "construction site " + site.symbol()), readAt.toString()));
        if (site.isComplete()) {
            waypoints.endConstruction(site.symbol());
        }
    }

    private Site fromGame(JsonNode data, String symbol) {
        try {
            Site site = parse(data);
            if (site.symbol().equals(symbol)) {
                return site;
            }
        } catch (IllegalArgumentException unusable) {
            log.warn("Unusable construction site of {}: {}", symbol, unusable.getMessage());
        }
        throw new ApiException(HttpStatus.BAD_GATEWAY,
                "SpaceTraders returned an unusable construction site for " + symbol);
    }

    private Site stored(LocationDataEntity row) {
        JsonNode raw = json.read(row.getRawJson(), "construction site " + row.getSymbol());
        return new Site(row.getSymbol(), raw.path("isComplete").asBoolean(),
                mapper.convertValue(raw.path("materials"), new TypeReference<List<ConstructionMaterial>>() {}));
    }

    /** Changes whenever the row is written. */
    private String version(String symbol) {
        return sites.findBySymbol(symbol).map(row -> row.getFetchedAt() + row.getRawJson()).orElse(null);
    }

    private boolean waypointIsFinished(String symbol) {
        return waypoints.findBySymbol(symbol).map(row -> {
            JsonNode flag = json.read(row.getRawJson(), "waypoint " + symbol).path("isUnderConstruction");
            return flag.isBoolean() && !flag.asBoolean();
        }).orElse(false);
    }
}
