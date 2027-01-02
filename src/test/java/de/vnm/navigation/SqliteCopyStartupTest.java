package de.vnm.navigation;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.sun.net.httpserver.HttpServer;
import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.support.OldFile;
import de.vnm.navigation.support.TestEnvironment;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * meta#576: the one-off copy, seen from starts of the whole application. The game gateway here
 * only counts: nothing may ever ask it.
 */
@ExtendWith(OutputCaptureExtension.class)
class SqliteCopyStartupTest {

    private static final GenericContainer<?> MONGO = TestEnvironment.newMongo();
    private static final AtomicInteger gameRequests = new AtomicInteger();
    private static HttpServer gateway;
    private static MongoClient client;

    @BeforeAll
    static void start() throws IOException {
        MONGO.start();
        client = MongoClients.create(TestEnvironment.uri(MONGO));
        gateway = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        gateway.createContext("/", exchange -> {
            gameRequests.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        gateway.start();
    }

    @AfterAll
    static void stop() {
        gateway.stop(0);
        client.close();
        MONGO.stop();
    }

    @BeforeEach
    void emptyDatabase() {
        database().drop();
    }

    @AfterEach
    void detach() {
        assertThat(gameRequests.get()).as("game requests").isZero();
    }

    @Test
    void theFileIsCopiedOnce_theCountsOfBothSidesAreLogged_andTheFileStaysAsItWas(CapturedOutput output) throws Exception {
        Path file = OldFile.create();
        byte[] before = Files.readAllBytes(file);

        try (ConfigurableApplicationContext application = application(file)) {
            assertThat(get(application, "/health").body()).isEqualTo("{\"status\":\"ok\",\"store\":\"up\"}");
        }
        assertThat(copyLines(output)).singleElement().asString().contains(
                "waypoints sqlite=6 mongodb=6, shipyards sqlite=2 mongodb=2, constructionSites sqlite=2 mongodb=2, "
                        + "systems sqlite=2 mongodb=2, walkedSystems sqlite=3 mongodb=3, "
                        + "connections sqlite=5 mongodb=5, gateWaypoints sqlite=3 mongodb=3");

        database().getCollection("waypoints").deleteOne(new Document("_id", "X1-CC11-C1"));
        try (ConfigurableApplicationContext application = application(file)) {
            assertThat(database().getCollection("waypoints").countDocuments()).isEqualTo(5);
        }
        assertThat(copyLines(output)).hasSize(2).last().asString().contains("already copied", "waypoints sqlite=6 mongodb=6");
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
        assertThat(file.getParent().toFile().list()).containsExactly("nav.db");
    }

    /** A universe reset empties the store; the next start must not bring the old universe back. */
    @Test
    void anEmptiedStoreIsNotFilledFromTheFileAgain() {
        Path file = OldFile.create();
        application(file).close();
        for (String collection : List.of("waypoints", "shipyards", "construction_sites", "systems")) {
            database().getCollection(collection).deleteMany(new Document());
        }

        application(file).close();

        assertThat(database().getCollection("waypoints").countDocuments()).isZero();
    }

    /**
     * The copy breaks off after the waypoints went in: nothing of it stays, requests are refused
     * without a game call, and the next start copies everything.
     */
    @Test
    void aCopyThatBreaksOffHalfWayLeavesNothing_andTheNextStartCopiesAll() throws Exception {
        Path file = OldFile.create();
        database().createCollection("shipyards");
        database().runCommand(new Document("collMod", "shipyards")
                .append("validator", new Document("refused", new Document("$exists", true))));

        try (ConfigurableApplicationContext application = application(file)) {
            assertThat(get(application, "/health").body()).isEqualTo("{\"status\":\"ok\",\"store\":\"down\"}");
            for (String path : List.of("/api/navigation/v1/systems", "/api/navigation/v1/waypoints/X1-AA11-A1",
                    "/api/navigation/v1/systems/X1-AA11/waypoints?forceRefresh=true",
                    "/api/navigation/v1/waypoints/X1-AA11-A1/shipyard?forceRefresh=true")) {
                HttpResponse<String> response = get(application, path);
                assertThat(response.statusCode()).as(path).isEqualTo(503);
                assertThat(response.body()).contains("the navigation store is unavailable");
            }
            assertThat(HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                            + application.getEnvironment().getProperty("local.server.port") + "/api/navigation/v1/systems"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .header("Origin", "http://localhost:3000").header("Access-Control-Request-Method", "GET").build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).as("preflight").isEqualTo(200);
        }
        for (String collection : List.of("waypoints", "shipyards", "systems", "universe_state", "migrations")) {
            assertThat(database().getCollection(collection).countDocuments()).as(collection).isZero();
        }

        database().runCommand(new Document("collMod", "shipyards").append("validator", new Document()));
        try (ConfigurableApplicationContext application = application(file)) {
            assertThat(get(application, "/api/navigation/v1/waypoints/X1-AA11-A1").statusCode()).isEqualTo(200);
        }
        assertThat(database().getCollection("waypoints").countDocuments()).isEqualTo(6);
    }

    /** A file of an older version: the market table is still there, newer tables are not. */
    @Test
    void anOlderFileWithMarketsAndWithoutNewerTablesIsCopied() {
        Path file = OldFile.empty();
        OldFile.run(file,
                "CREATE TABLE markets (symbol TEXT PRIMARY KEY, system_symbol TEXT, raw_json TEXT, fetched_at TEXT)",
                "CREATE TABLE shipyards (symbol TEXT PRIMARY KEY, system_symbol TEXT, raw_json TEXT, fetched_at TEXT)",
                "INSERT INTO markets VALUES ('X1-AA11-A1', 'X1-AA11', '{}', '2026-01-01T00:00:00Z')",
                "INSERT INTO shipyards VALUES ('X1-AA11-A1', 'X1-AA11', '{}', '2026-01-01T00:00:00Z')");

        application(file).close();

        assertThat(database().getCollection("shipyards").countDocuments()).isEqualTo(1);
        assertThat(database().listCollectionNames()).doesNotContain("markets");
    }

    @Test
    void aStoreThatAlreadyHoldsDataIsLeftAlone(CapturedOutput output) {
        database().getCollection("shipyards").insertOne(new Document("_id", "X1-ZZ99-A1"));

        application(OldFile.create()).close();

        assertThat(database().getCollection("waypoints").countDocuments()).isZero();
        assertThat(copyLines(output)).singleElement().asString().contains("not empty");
    }

    private static List<String> copyLines(CapturedOutput output) {
        return output.getOut().lines().filter(line -> line.contains("SqliteCopy")).toList();
    }

    private static MongoDatabase database() {
        return client.getDatabase("navigation");
    }

    private static ConfigurableApplicationContext application(Path file) {
        // As system properties would: command-line arguments outrank the test configuration.
        return SpringApplication.run(NavigationServiceApplication.class,
                "--server.port=0",
                "--MONGODB_SRV_HOST=",
                "--MONGODB_URI=" + TestEnvironment.uri(MONGO),
                "--navigation.sqlite-path=" + file,
                "--ST_GATEWAY_URL=http://127.0.0.1:" + gateway.getAddress().getPort(),
                "--AUTH_INTROSPECTION_URL=" + TestCenter.center().url(),
                "--AUTH_INTROSPECTION_SECRET=" + TestCenter.SECRET);
    }

    static HttpResponse<String> get(ConfigurableApplicationContext application, String path) {
        try {
            return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                            + application.getEnvironment().getProperty("local.server.port") + path))
                    .header("Authorization", path.contains("forceRefresh") ? TestCenter.OPERATOR_BEARER : "Basic none")
                    .build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
