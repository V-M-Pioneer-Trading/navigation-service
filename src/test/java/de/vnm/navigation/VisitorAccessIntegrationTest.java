package de.vnm.navigation;

import de.vnm.navigation.model.WaypointEntity;
import de.vnm.navigation.model.LocationDataEntity;
import de.vnm.navigation.support.TestEnvironment;
import de.vnm.navigation.repository.Store;
import de.vnm.navigation.repository.TestStore;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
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
 * MongoDB, with a mock st-gateway client that no test here may touch: a visitor reads what
 * this service stores, whatever its age, and nothing a visitor does reaches the game.
 */
@SpringBootTest
@AutoConfigureMockMvc
class VisitorAccessIntegrationTest {

    private static final String SYSTEM = "X1-FQ86";
    private static final String SYMBOL = "X1-FQ86-B29";
    private static final String BASE = "/api/navigation/v1";
    private static final Set<String> WRITES = Set.of("post", "put", "patch", "delete");

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        TestEnvironment.store(registry);
        TestCenter.register(registry);
    }

    @MockitoBean SpaceTradersClient spaceTradersClient;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired Store store;
    @Autowired de.vnm.navigation.repository.WaypointRepository waypointRepository;
    @Autowired de.vnm.navigation.repository.ShipyardRepository shipyards;

    @BeforeEach
    void emptyTheStore() {
        TestStore.empty(store);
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
        TestStore.walkedAt(store, SYSTEM, Instant.now().toString());

        mvc.perform(MockMvcRequestBuilders.get(BASE + "/systems/" + SYSTEM + "/waypoints"))
           .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));

        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void theMarketRoutesAreGone_forAVisitorAndForAnOperator() throws Exception {
        String market = BASE + "/waypoints/" + SYMBOL + "/market";
        mvc.perform(MockMvcRequestBuilders.get(market)).andExpect(status().isNotFound());
        mvc.perform(MockMvcRequestBuilders.get(market).header("Authorization", TestCenter.OPERATOR_BEARER))
           .andExpect(status().isNotFound());
        mvc.perform(MockMvcRequestBuilders.post(market + "/refresh").header("Authorization", TestCenter.OPERATOR_BEARER))
           .andExpect(status().isNotFound());

        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void aShipyardRow_isServedToAVisitor() throws Exception {
        storeShipyard(Instant.now().minusSeconds(3600));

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
                "/waypoints/" + SYMBOL + "/shipyard")) {
            mvc.perform(MockMvcRequestBuilders.get(BASE + path)).andExpect(status().isUnauthorized());
        }

        verifyNoInteractions(spaceTradersClient);
    }

    /** A visitor cannot force a refresh even where the row is stored: 401 before any fetch. */
    @Test
    void forceRefreshByAVisitor_is401_withNoGameCall() throws Exception {
        storeWaypoint(SYMBOL);
        storeShipyard(Instant.now());
        TestStore.walkedAt(store, SYSTEM, Instant.now().toString());

        for (String path : List.of("/waypoints/" + SYMBOL, "/systems/" + SYSTEM + "/waypoints",
                "/waypoints/" + SYMBOL + "/shipyard")) {
            mvc.perform(MockMvcRequestBuilders.get(BASE + path).param("forceRefresh", "true"))
               .andExpect(status().isUnauthorized());
        }

        verifyNoInteractions(spaceTradersClient);
    }

    // ── writes: every mutating operation in openapi.json refuses without a session ─────

    @Test
    void everyWriteOperationInTheSpec_refusesWithoutASession_andNeverReachesTheGame() throws Exception {
        List<String[]> writes = writeOperations();
        assertThat(writes).hasSizeGreaterThanOrEqualTo(4);   // more than this today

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
        waypointRepository.upsert(new WaypointEntity(symbol, SYSTEM, "ASTEROID", 1, 2,
                "{\"symbol\":\"" + symbol + "\",\"type\":\"ASTEROID\",\"x\":1,\"y\":2}", Instant.now().toString()));
    }

    private void storeShipyard(Instant fetchedAt) {
        shipyards.upsert(new LocationDataEntity(SYMBOL, SYSTEM, "{\"symbol\":\"" + SYMBOL + "\"}", fetchedAt.toString()));
    }
}
