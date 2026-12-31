package de.vnm.navigation.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.repository.MarketRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;

/**
 * Market data access.
 *
 * <h3>Cache policy</h3>
 * Unlike waypoints and shipyards, market prices move with trading activity, so a cached
 * row is served to a signed-in caller only while it is younger than {@code navigation.market.cache-ttl}
 * (60 seconds by default); for that caller an older row is a miss. A visitor is served the stored row at any
 * age, and a missing row is a 401 (meta#199).
 *
 * <p>The game sends prices only while a ship of ours is there, so an answer without them never
 * replaces a stored one with them (meta#480).
 */
@Service
public class MarketService extends CachedResourceService {

    private final MarketRepository repository;
    private final SpaceTradersClient spaceTradersClient;
    private final ObjectMapper objectMapper;

    public MarketService(MarketRepository repository,
                         SpaceTradersClient spaceTradersClient,
                         ObjectMapper objectMapper,
                         @Value("${navigation.market.cache-ttl:60s}") Duration ttl) {
        super(repository, objectMapper, "market", ttl);
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.spaceTradersClient = spaceTradersClient;
    }

    @Override
    protected boolean keepsStoredRow(String waypointSymbol, JsonNode fetched) {
        return !hasPrices(fetched)
                && repository.findBySymbol(waypointSymbol).map(row -> hasPrices(row.getRawJson())).orElse(false);
    }

    private static boolean hasPrices(JsonNode market) {
        return !market.path("tradeGoods").isEmpty();
    }

    /** An unreadable row has no prices to keep: it must not stay for good. */
    private boolean hasPrices(String rawJson) {
        try {
            return hasPrices(objectMapper.readTree(rawJson));
        } catch (JsonProcessingException e) {
            return false;
        }
    }

    @Override
    protected JsonNode fetchUpstream(String systemSymbol, String waypointSymbol,
                                     String callerAuthorization) {
        return spaceTradersClient.fetchMarket(systemSymbol, waypointSymbol, callerAuthorization);
    }
}
