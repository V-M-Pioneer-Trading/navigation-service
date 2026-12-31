package de.vnm.navigation;

import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.support.TestEnvironment;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;

import static de.vnm.navigation.SqliteCopyStartupTest.get;
import static org.assertj.core.api.Assertions.assertThat;

/** MongoDB not there: the service starts and stays up, requests fail in time, health says so (meta#576). */
class StoreUnreachableTest {

    private static final String DOWN = "{\"status\":\"ok\",\"store\":\"down\"}";

    @Test
    void downAtStart_theServiceStartsAndRefusesInTime() {
        try (ConfigurableApplicationContext application = application(TestEnvironment.unreachableUri())) {
            assertThat(get(application, "/health").body()).isEqualTo(DOWN);
            assertThat(get(application, "/api/navigation/health").body()).isEqualTo(DOWN);
            assertRefusedInTime(application);
        }
    }

    @Test
    void downLater_requestsFailInTimeAndHealthShowsIt() throws Exception {
        try (GenericContainer<?> mongo = TestEnvironment.newMongo()) {
            mongo.start();
            try (ConfigurableApplicationContext application = application(TestEnvironment.uri(mongo))) {
                assertThat(get(application, "/api/navigation/v1/systems").statusCode()).isEqualTo(200);

                DockerClientFactory.instance().client().pauseContainerCmd(mongo.getContainerId()).exec();
                try {
                    assertRefusedInTime(application);
                    Instant deadline = Instant.now().plusSeconds(30);
                    while (!get(application, "/health").body().equals(DOWN)) {
                        assertThat(Instant.now()).as("health still says up").isBefore(deadline);
                        Thread.sleep(500);
                    }
                } finally {
                    DockerClientFactory.instance().client().unpauseContainerCmd(mongo.getContainerId()).exec();
                }
            }
        }
    }

    private static void assertRefusedInTime(ConfigurableApplicationContext application) {
        Instant before = Instant.now();
        HttpResponse<String> response = get(application, "/api/navigation/v1/waypoints/X1-AA11-A1");

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).contains("\"detail\":\"the navigation store is unavailable\"");
        assertThat(Duration.between(before, Instant.now())).isLessThan(Duration.ofSeconds(8));
    }

    private static ConfigurableApplicationContext application(String mongoUri) {
        return SpringApplication.run(NavigationServiceApplication.class,
                "--server.port=0",
                "--MONGODB_SRV_HOST=",
                "--MONGODB_URI=" + mongoUri,
                "--navigation.sqlite-path=",
                "--AUTH_INTROSPECTION_URL=" + TestCenter.center().url(),
                "--AUTH_INTROSPECTION_SECRET=" + TestCenter.SECRET);
    }
}
