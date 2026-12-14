package de.vnm.navigation.service;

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
 */
@Service
public class MarketService extends CachedResourceService {

    private final SpaceTradersClient spaceTradersClient;

    public MarketService(MarketRepository repository,
                         SpaceTradersClient spaceTradersClient,
                         ObjectMapper objectMapper,
                         @Value("${navigation.market.cache-ttl:60s}") Duration ttl) {
        super(repository, objectMapper, "market", ttl);
        this.spaceTradersClient = spaceTradersClient;
    }

    @Override
    protected JsonNode fetchUpstream(String systemSymbol, String waypointSymbol,
                                     String callerAuthorization) {
        return spaceTradersClient.fetchMarket(systemSymbol, waypointSymbol, callerAuthorization);
    }
}
