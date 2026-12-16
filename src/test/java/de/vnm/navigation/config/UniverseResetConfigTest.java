package de.vnm.navigation.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UniverseResetConfigTest {

    @Test
    void theProductionIntrospectionUrlBecomesTheSiblingStatusUrl() {
        assertThat(UniverseResetConfig.statusUrl("http://localhost:3005/auth/v1/introspect"))
                .hasToString("http://localhost:3005/auth/v1/status");
    }

    @Test
    void aUrlNotEndingInIntrospectRefusesToStart() {
        assertThatThrownBy(() -> UniverseResetConfig.statusUrl("http://localhost:3005/auth/v1/check"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("AUTH_INTROSPECTION_URL");
        assertThatThrownBy(() -> UniverseResetConfig.statusUrl(null)).isInstanceOf(IllegalStateException.class);
    }
}
