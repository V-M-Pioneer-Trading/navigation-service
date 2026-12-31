package de.vnm.navigation;

import com.sun.net.httpserver.HttpServer;
import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.support.TestEnvironment;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** MongoDB not there: the service starts and stays up, requests fail in time, health says so (meta#576). */
class StoreUnreachableTest {

    private static final String DOWN = "{\"status\":\"ok\",\"store\":\"down\"}";

    @Test
    void downAtStart_theServiceStartsAndRefusesInTime() throws Exception {
        try (ConfigurableApplicationContext application = application(TestEnvironment.unreachableUri())) {
            assertThat(get(application, "/health").body()).isEqualTo(DOWN);
            assertThat(get(application, "/api/navigation/health").body()).isEqualTo(DOWN);
            assertRefusedInTime(application);
            // A browser must still be let in to see the 503.
            assertThat(HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(application, "/api/navigation/v1/systems"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .header("Origin", "http://localhost:3000").header("Access-Control-Request-Method", "GET").build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).as("preflight").isEqualTo(200);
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

    /**
     * meta#576 review: writes that waited for each other added their timeouts up, and a forced
     * refresh spent its game call before it found the store gone.
     */
    @Test
    void downLater_writesEndInTimeAlsoEightAtOnce_andAForcedRefreshAsksTheGameNothing() throws Exception {
        AtomicInteger gameRequests = new AtomicInteger();
        HttpServer game = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        game.createContext("/", exchange -> {
            gameRequests.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        game.start();
        try (GenericContainer<?> mongo = TestEnvironment.newMongo()) {
            mongo.start();
            try (ConfigurableApplicationContext application = application(TestEnvironment.uri(mongo),
                    "--ST_GATEWAY_URL=http://127.0.0.1:" + game.getAddress().getPort())) {
                DockerClientFactory.instance().client().stopContainerCmd(mongo.getContainerId()).exec();   // gone, not hanging
                    Instant before = Instant.now();
                    List<CompletableFuture<HttpResponse<String>>> writes = IntStream.range(0, 8)
                            .mapToObj(i -> post(application, "/universe/observations",
                                    TestCenter.MACHINE_FLEET_CONTROL_BEARER, "{\"kind\":\"scan-systems\",\"receivedAt\":\""
                                            + Instant.now() + "\",\"data\":{\"systems\":[{\"symbol\":\"X1-AA11\","
                                            + "\"type\":\"RED_STAR\",\"x\":1,\"y\":2}]}}"))
                            .toList();
                    for (CompletableFuture<HttpResponse<String>> write : writes) {
                        assertThat(write.get(60, TimeUnit.SECONDS).statusCode()).isEqualTo(503);
                    }
                    assertThat(Duration.between(before, Instant.now())).isLessThan(Duration.ofSeconds(8));

                    for (String path : List.of("/waypoints/X1-AA11-A1/refresh", "/waypoints/X1-AA11-A1/shipyard/refresh")) {
                        assertThat(post(application, path, TestCenter.OPERATOR_BEARER, "")
                                .get(60, TimeUnit.SECONDS).statusCode()).as(path).isEqualTo(503);
                    }
                    assertThat(gameRequests.get()).as("game requests").isZero();
            }
        } finally {
            game.stop(0);
        }
    }

    private static CompletableFuture<HttpResponse<String>> post(ConfigurableApplicationContext application,
                                                                String path, String bearer, String body) {
        return HttpClient.newHttpClient().sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                                + application.getEnvironment().getProperty("local.server.port")
                                + "/api/navigation/v1" + path))
                        .header("Authorization", bearer).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static URI uri(ConfigurableApplicationContext application, String path) {
        return URI.create("http://127.0.0.1:" + application.getEnvironment().getProperty("local.server.port") + path);
    }

    private static HttpResponse<String> get(ConfigurableApplicationContext application, String path) {
        try {
            return HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(application, path)).build(),
                    HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void assertRefusedInTime(ConfigurableApplicationContext application) {
        Instant before = Instant.now();
        HttpResponse<String> response = get(application, "/api/navigation/v1/waypoints/X1-AA11-A1");

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).contains("\"detail\":\"the navigation store is unavailable\"");
        assertThat(Duration.between(before, Instant.now())).isLessThan(Duration.ofSeconds(8));
    }

    private static ConfigurableApplicationContext application(String mongoUri, String... more) {
        return SpringApplication.run(NavigationServiceApplication.class, Stream.concat(Stream.of(
                "--server.port=0",
                "--MONGODB_SRV_HOST=",
                "--MONGODB_URI=" + mongoUri,
                "--AUTH_INTROSPECTION_URL=" + TestCenter.center().url(),
                "--AUTH_INTROSPECTION_SECRET=" + TestCenter.SECRET), Stream.of(more)).toArray(String[]::new));
    }
}
