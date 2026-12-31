package de.vnm.navigation.config;

import com.mongodb.MongoClientSettings;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class MongoSettingsTest {

    @Test
    void anSrvHostSignsInToAtlasAsTheHostsAwsRole() {
        MongoClientSettings settings = MongoSettings.from("cluster.example.invalid", "mongodb://ignored:27017");

        assertThat(settings.getClusterSettings().getSrvHost()).isEqualTo("cluster.example.invalid");
        assertThat(settings.getSslSettings().isEnabled()).isTrue();
        assertThat(settings.getCredential().getMechanism()).isEqualTo("MONGODB-AWS");
        assertThat(settings.getCredential().getUserName()).isNull();
        assertThat(settings.getCredential().getPassword()).isNull();
        assertLimits(settings);
    }

    @Test
    void withoutAnSrvHostTheUriIsUsedWithNoPasswordAndTheSameLimits() {
        MongoClientSettings settings = MongoSettings.from("", "mongodb://mongo:27017/?socketTimeoutMS=0");

        assertThat(settings.getClusterSettings().getHosts()).extracting(Object::toString).containsExactly("mongo:27017");
        assertThat(settings.getCredential()).isNull();
        assertThat(settings.getSslSettings().isEnabled()).isFalse();
        assertLimits(settings);
    }

    @Test
    void theDefaultIsALocalMongoDb() {
        assertThat(MongoSettings.from(null, null).getClusterSettings().getHosts()).extracting(Object::toString)
                .containsExactly("localhost:27017");
    }

    private static void assertLimits(MongoClientSettings settings) {
        assertThat(settings.getClusterSettings().getServerSelectionTimeout(TimeUnit.MILLISECONDS)).isEqualTo(2_000);
        assertThat(settings.getSocketSettings().getConnectTimeout(TimeUnit.MILLISECONDS)).isEqualTo(2_000);
        assertThat(settings.getSocketSettings().getReadTimeout(TimeUnit.MILLISECONDS)).isEqualTo(5_000);
        assertThat(settings.getRetryReads()).isFalse();
        assertThat(settings.getConnectionPoolSettings().getMaxWaitTime(TimeUnit.MILLISECONDS)).isEqualTo(2_000);
        assertThat(settings.getConnectionPoolSettings().getMaxSize()).isEqualTo(10);
    }
}
