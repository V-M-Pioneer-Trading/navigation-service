package de.vnm.navigation.api;

import de.vnm.navigation.introspection.web.IgnoreCredentials;
import de.vnm.navigation.service.StoreProbe;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Bare, unauthenticated liveness probe — not versioned under /api/navigation/v1.
 * Mounted both bare (local dev/compose) and under /api/navigation (production
 * CloudFront only routes requests matching a configured path pattern).
 *
 * <p>Declared {@link IgnoreCredentials}: the {@code Authorization} header is never read
 * and auth-service is never asked, so the probe keeps answering while auth-service is
 * down. A health check that failed with the center would restart this container for
 * somebody else's outage.
 */
@RestController
public class HealthController {

    private final StoreProbe store;

    public HealthController(StoreProbe store) {
        this.store = store;
    }

    @IgnoreCredentials
    @GetMapping({"/health", "/api/navigation/health"})
    public Map<String, String> health() {
        // Always 200, from memory: a store outage is no reason to restart the container.
        Map<String, String> health = new LinkedHashMap<>();
        health.put("status", "ok");
        health.put("store", store.up() ? "up" : "down");
        return health;
    }
}
