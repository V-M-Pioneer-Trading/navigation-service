package de.vnm.navigation.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.AuthStatusClient;
import de.vnm.navigation.introspection.IntrospectionSettings;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.net.URI;

/**
 * Wires the reset watcher (meta#309). The status URL is derived from
 * {@code AUTH_INTROSPECTION_URL}, whose path must end in {@value #INTROSPECT}: that suffix becomes
 * {@value #STATUS}. Any other URL refuses to start, because a guessed path would silently disable
 * the detection. The timer is on unless {@code navigation.reset-watch.enabled=false}, which only
 * tests set (the stand-in auth-service counts every request).
 */
@Configuration
public class UniverseResetConfig {

    static final String INTROSPECT = "/introspect";
    static final String STATUS = "/status";

    @Bean
    public AuthStatusClient authStatusClient(ConfigurableEnvironment environment, ObjectMapper mapper) {
        return new AuthStatusClient(statusUrl(IntrospectionConfig.raw(environment, IntrospectionSettings.ENV_URL)), mapper);
    }

    static URI statusUrl(String introspectionUrl) {
        String url = introspectionUrl == null ? "" : introspectionUrl;
        if (!url.endsWith(INTROSPECT)) {
            throw new IllegalStateException(IntrospectionSettings.ENV_URL
                    + " must end in " + INTROSPECT + ": the universe reset check reads the sibling " + STATUS);
        }
        return URI.create(url.substring(0, url.length() - INTROSPECT.length()) + STATUS);
    }

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "navigation.reset-watch.enabled", havingValue = "true", matchIfMissing = true)
    static class Timer {
    }
}
