package de.vnm.navigation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.introspection.TestCenter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * What a signed-out visitor can and cannot do (meta#199), on the whole application and a real
 * SQLite file, with a mock st-gateway client that no test here may touch: a visitor reads what
 * this service stores, whatever its age, and nothing a visitor does reaches the game.
 */
@SpringBootTest
@AutoConfigureMockMvc
class VisitorAccessIntegrationTest {

    private static final Path DATABASE = temporaryDatabase();
    private static final String SYSTEM = "X1-FQ86";
    private static final String SYMBOL = "X1-FQ86-B29";
    private static final String BASE = "/api/navigation/v1";
    private static final Set<String> WRITES = Set.of("post", "put", "patch", "delete");

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + DATABASE);
        TestCenter.register(registry);
    }

    @MockitoBean SpaceTradersClient spaceTradersClient;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void emptyTheStore() {
        for (String table : List.of("waypoints", "markets", "shipyards", "system_fetches", "systems",
                "system_connections")) {
            jdbc.execute("DELETE FROM " + table);
        }
        TestCenter.center().resetCalls();
    }

    // ── reads: the stored row is served, nothing reaches the game ──────────────────────

    @Test
    void aStoredWaypoint_isServedToAVisitor() throws Exception {
        storeWaypoint(SYMBOL);

        mvc.perform(MockMvcRequestBuilders.get(BASE + "/waypoints/" + SYMBOL))
           .andExpect(status().isOk()).andExpect(jsonPath("$.symbol").value(SYMBOL));

        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void aWalkedSystemsWaypoints_areServedToAVisitor() throws Exception {
        storeWaypoint(SYMBOL);
        jdbc.update("INSERT INTO system_fetches (system_symbol, fetched_at) VALUES (?, ?)", SYSTEM, Instant.now().toString());

        mvc.perform(MockMvcRequestBuilders.get(BASE + "/systems/" + SYSTEM + "/waypoints"))
           .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));

        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void aFreshMarketRow_isServedToAVisitor() throws Exception {
        storeLocation("markets", Instant.now().minusSeconds(5));

        mvc.perform(MockMvcRequestBuilders.get(BASE + "/waypoints/" + SYMBOL + "/market")).andExpect(status().isOk());

        verifyNoInteractions(spaceTradersClient);
    }

    /** Regression: a market row past its 60 s TTL answered a visitor 401 although the row existed. */
    @Test
    void aMarketRowPastItsTtl_isServedToAVisitorWithNoGameCall() throws Exception {
        storeLocation("markets", Instant.now().minusSeconds(3600));

        mvc.perform(MockMvcRequestBuilders.get(BASE + "/waypoints/" + SYMBOL + "/market"))
           .andExpect(status().isOk()).andExpect(jsonPath("$.symbol").value(SYMBOL));

        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void aShipyardRow_isServedToAVisitor() throws Exception {
        storeLocation("shipyards", Instant.now().minusSeconds(3600));

        mvc.perform(MockMvcRequestBuilders.get(BASE + "/waypoints/" + SYMBOL + "/shipyard")).andExpect(status().isOk());

        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void theKnownSystems_areServedToAVisitor() throws Exception {
        mvc.perform(MockMvcRequestBuilders.get(BASE + "/systems")).andExpect(status().isOk());

        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void aMissIsA401ForAVisitor_withNoGameCall() throws Exception {
        for (String path : List.of("/waypoints/" + SYMBOL, "/systems/" + SYSTEM + "/waypoints",
                "/waypoints/" + SYMBOL + "/market", "/waypoints/" + SYMBOL + "/shipyard")) {
            mvc.perform(MockMvcRequestBuilders.get(BASE + path)).andExpect(status().isUnauthorized());
        }

        verifyNoInteractions(spaceTradersClient);
    }

    /** A visitor cannot force a refresh even where the row is stored: 401 before any fetch. */
    @Test
    void forceRefreshByAVisitor_is401_withNoGameCall() throws Exception {
        storeWaypoint(SYMBOL);
        storeLocation("markets", Instant.now());
        storeLocation("shipyards", Instant.now());
        jdbc.update("INSERT INTO system_fetches (system_symbol, fetched_at) VALUES (?, ?)", SYSTEM, Instant.now().toString());

        for (String path : List.of("/waypoints/" + SYMBOL, "/systems/" + SYSTEM + "/waypoints",
                "/waypoints/" + SYMBOL + "/market", "/waypoints/" + SYMBOL + "/shipyard")) {
            mvc.perform(MockMvcRequestBuilders.get(BASE + path).param("forceRefresh", "true"))
               .andExpect(status().isUnauthorized());
        }

        verifyNoInteractions(spaceTradersClient);
    }

    // ── writes: every mutating operation in openapi.json refuses without a session ─────

    @Test
    void everyWriteOperationInTheSpec_refusesWithoutASession_andNeverReachesTheGame() throws Exception {
        List<String[]> writes = writeOperations();
        assertThat(writes).hasSizeGreaterThanOrEqualTo(4);   // the four /refresh POSTs today

        for (String[] write : writes) {
            String method = write[0];
            String path = write[1];
            TestCenter.center().resetCalls();
            // No credential, empty body: refused by the guard, the center is not even asked.
            mvc.perform(request(method, path)).andExpect(status().isUnauthorized());
            assertThat(TestCenter.center().calls()).as("%s %s", method, path).isZero();
            // Malformed JSON: the guard runs before the body is read.
            mvc.perform(request(method, path).contentType(MediaType.APPLICATION_JSON).content("{not json"))
               .andExpect(status().isUnauthorized());
            // A bad token is 401 too, never a visitor.
            mvc.perform(request(method, path).header("Authorization", TestCenter.INACTIVE_BEARER))
               .andExpect(status().isUnauthorized());
        }

        verifyNoInteractions(spaceTradersClient);
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────

    private List<String[]> writeOperations() throws IOException {
        JsonNode paths = mapper.readTree(new File("openapi.json")).path("paths");
        List<String[]> writes = new ArrayList<>();
        paths.fields().forEachRemaining(path -> path.getValue().fieldNames().forEachRemaining(method -> {
            if (WRITES.contains(method)) {
                writes.add(new String[] {method.toUpperCase(), dummied(path.getKey())});
            }
        }));
        return writes;
    }

    /** Path parameters get a well-formed value; the guard answers before it is looked at. */
    private static String dummied(String path) {
        return path.replaceAll("\\{[^}]*[sS]ystem[^}]*}", SYSTEM).replaceAll("\\{[^}]*}", SYMBOL);
    }

    private static MockHttpServletRequestBuilder request(String method, String path) {
        return MockMvcRequestBuilders.request(HttpMethod.valueOf(method), path);
    }

    private void storeWaypoint(String symbol) {
        jdbc.update("INSERT INTO waypoints (symbol, system_symbol, type, x, y, raw_json, fetched_at) VALUES (?,?,?,?,?,?,?)",
                symbol, SYSTEM, "ASTEROID", 1, 2,
                "{\"symbol\":\"" + symbol + "\",\"type\":\"ASTEROID\",\"x\":1,\"y\":2}", Instant.now().toString());
    }

    private void storeLocation(String table, Instant fetchedAt) {
        jdbc.update("INSERT INTO " + table + " (symbol, system_symbol, raw_json, fetched_at) VALUES (?,?,?,?)",
                SYMBOL, SYSTEM, "{\"symbol\":\"" + SYMBOL + "\"}", fetchedAt.toString());
    }

    private static Path temporaryDatabase() {
        try {
            Path directory = Files.createTempDirectory("navigation-service-visitors");
            directory.toFile().deleteOnExit();
            Path database = directory.resolve("nav.db");
            database.toFile().deleteOnExit();
            return database;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
