package de.vnm.navigation;

import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.support.TestEnvironment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * meta#577: a host may still pass {@code SQLITE_DB_PATH} and hold the old file. The service starts
 * and neither reads nor touches it.
 */
class LeftoverSqliteTest {

    @Test
    void aLeftoverSettingAndFileAreIgnored(@TempDir Path directory) throws IOException, InterruptedException {
        Path file = Files.writeString(directory.resolve("nav.db"), "not a database");

        try (ConfigurableApplicationContext application = SpringApplication.run(NavigationServiceApplication.class,
                "--server.port=0",
                "--MONGODB_SRV_HOST=",
                "--MONGODB_URI=" + TestEnvironment.uri(TestEnvironment.sharedMongo()),
                "--SQLITE_DB_PATH=" + file,
                "--AUTH_INTROSPECTION_URL=" + TestCenter.center().url(),
                "--AUTH_INTROSPECTION_SECRET=" + TestCenter.SECRET)) {
            HttpResponse<String> health = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + application.getEnvironment().getProperty("local.server.port")
                                    + "/health")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(health.body()).isEqualTo("{\"status\":\"ok\",\"store\":\"up\"}");
        }

        assertThat(file).content().isEqualTo("not a database");
        assertThat(directory.toFile().list()).containsExactly("nav.db");
    }

    @Test
    void noSqliteDriverIsOnTheClassPath() {
        assertThatThrownBy(() -> Class.forName("org.sqlite.JDBC")).isInstanceOf(ClassNotFoundException.class);
    }
}
