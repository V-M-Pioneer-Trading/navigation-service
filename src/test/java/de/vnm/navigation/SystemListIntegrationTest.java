package de.vnm.navigation;

import de.vnm.navigation.support.TestEnvironment;
import de.vnm.navigation.repository.Store;
import de.vnm.navigation.repository.TestStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.repository.SystemCacheRepository;
import de.vnm.navigation.repository.SystemRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The known-systems list against a real MongoDB. The upstream client is a mock that no
 * test here may touch: the list is a read of what this service already stores, and costs
 * the game zero requests on every path (meta#201, criterion 3).
 */
@SpringBootTest
@AutoConfigureMockMvc
class SystemListIntegrationTest {

    private static final String LIST = "/api/navigation/v1/systems";

    @DynamicPropertySource
    static void storeContainer(DynamicPropertyRegistry registry) {
        TestEnvironment.store(registry);
        TestCenter.register(registry);
    }

    @MockitoBean SpaceTradersClient spaceTradersClient;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired Store store;
    @Autowired SystemRepository systems;
    @Autowired SystemCacheRepository fetches;

    @BeforeEach
    void emptyTheStore() {
        TestStore.empty(store);
    }

    @Test
    void emptyStoreAnswersAnEmptyListWithoutAnyGameCall() throws Exception {
        assertThat(read(false)).isEqualTo("{\"data\":[],\"total\":0}");
        assertThat(read(true)).isEqualTo("{\"data\":[],\"total\":0}");

        verifyNoInteractions(spaceTradersClient);
    }

    /** Criterion 1: A and B charted, B's gate lists A and C, C only seen through B's gate. */
    @Test
    void chartedSystemsAndTheOneSeenThroughAGateAreListedSortedBySymbol() throws Exception {
        chart("X1-BB11", "NEBULA", 10, -20, "X1-AA11", "X1-CC11");
        chart("X1-AA11", "RED_STAR", 0, 5);
        systems.upsertSystem("X1-CC11", "BLUE_STAR", 7, 8);

        JsonNode body = mapper.readTree(read(false));

        assertThat(body.path("total").asInt()).isEqualTo(3);
        assertThat(body.path("data")).hasSize(3);
        assertThat(body.path("data").get(0).toString()).isEqualTo(
                "{\"symbol\":\"X1-AA11\",\"x\":0,\"y\":5,\"type\":\"RED_STAR\",\"charted\":true,\"connections\":[],\"gate\":null}");
        assertThat(body.path("data").get(1).toString()).isEqualTo(
                "{\"symbol\":\"X1-BB11\",\"x\":10,\"y\":-20,\"type\":\"NEBULA\",\"charted\":true,"
                        + "\"connections\":[\"X1-AA11\",\"X1-CC11\"],\"gate\":null}");
        assertThat(body.path("data").get(2).toString()).isEqualTo(
                "{\"symbol\":\"X1-CC11\",\"x\":7,\"y\":8,\"type\":\"BLUE_STAR\",\"charted\":false,\"connections\":[],\"gate\":null}");
        verifyNoInteractions(spaceTradersClient);
    }

    /** Criterion 2: a walk row and nothing else is charted; the position is simply not known. */
    @Test
    void aSystemWithOnlyAWalkRowIsChartedWithoutAPosition() throws Exception {
        fetches.markComplete("X1-OLD1");

        JsonNode body = mapper.readTree(read(true));

        assertThat(body.path("data")).hasSize(1);
        assertThat(body.path("data").get(0).toString()).isEqualTo(
                "{\"symbol\":\"X1-OLD1\",\"x\":null,\"y\":null,\"type\":null,\"charted\":true,\"connections\":[],\"gate\":null}");
        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void aConnectionTargetWithoutARecordIsListedUncharted() throws Exception {
        chart("X1-AA11", "RED_STAR", 1, 2, "X1-ZZ99");

        JsonNode body = mapper.readTree(read(false));

        assertThat(body.path("data").get(1).toString()).isEqualTo(
                "{\"symbol\":\"X1-ZZ99\",\"x\":null,\"y\":null,\"type\":null,\"charted\":false,\"connections\":[],\"gate\":null}");
        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void aSystemRowAloneDoesNotMakeASystemCharted() throws Exception {
        systems.upsertSystem("X1-AA11", "RED_STAR", 1, 2);

        JsonNode entry = mapper.readTree(read(false)).path("data").get(0);

        assertThat(entry.path("charted").asBoolean()).isFalse();
        assertThat(entry.path("x").asInt()).isEqualTo(1);
    }

    @Test
    void aGateListingItsOwnSystemIsNotEchoed() throws Exception {
        chart("X1-AA11", "RED_STAR", 1, 2, "X1-AA11", "X1-BB11");

        JsonNode entry = mapper.readTree(read(false)).path("data").get(0);

        assertThat(entry.path("connections").toString()).isEqualTo("[\"X1-BB11\"]");
    }

    @Test
    void replacingConnectionsDropsThePreviousOnes() throws Exception {
        chart("X1-AA11", "RED_STAR", 1, 2, "X1-BB11", "X1-CC11");
        systems.replaceConnections("X1-AA11", List.of("X1-CC11", "X1-CC11"));

        JsonNode entry = mapper.readTree(read(false)).path("data").get(0);

        assertThat(entry.path("connections").toString()).isEqualTo("[\"X1-CC11\"]");
    }

    @Test
    void hasRecordSaysWhetherASystemsRowExists() {
        assertThat(systems.hasRecord("X1-AA11")).isFalse();
        systems.upsertSystem("X1-AA11", "RED_STAR", 1, 2);
        systems.upsertSystem("X1-AA11", "BLUE_STAR", 3, 4);

        assertThat(systems.hasRecord("X1-AA11")).isTrue();
        assertThat(systems.findAllKnown()).extracting("type").containsExactly("BLUE_STAR");
    }

    /** The store promises no order; the same store must answer the same bytes whatever the insert order. */
    @Test
    void theBodyIsTheSameBytesForTheSameStoreWhateverTheInsertOrder() throws Exception {
        chart("X1-AA11", "RED_STAR", 0, 0, "X1-BB11", "X1-CC11");
        chart("X1-BB11", "NEBULA", 1, 1, "X1-CC11");
        chart("X1-CC11", "BLUE_STAR", 2, 2);
        String first = read(false);
        assertThat(read(false)).isEqualTo(first);

        emptyTheStore();
        chart("X1-CC11", "BLUE_STAR", 2, 2);
        chart("X1-BB11", "NEBULA", 1, 1, "X1-CC11");
        chart("X1-AA11", "RED_STAR", 0, 0, "X1-CC11", "X1-BB11");

        assertThat(read(false)).isEqualTo(first);
        verifyNoInteractions(spaceTradersClient);
    }

    private void chart(String symbol, String type, int x, int y, String... gate) {
        systems.upsertSystem(symbol, type, x, y);
        fetches.markComplete(symbol);
        systems.replaceConnections(symbol, List.of(gate));
    }

    /** Reads the list, as a visitor or with a session; both must cost the game nothing. */
    private String read(boolean withSession) throws Exception {
        var request = get(LIST);
        if (withSession) {
            request = request.header("Authorization", TestCenter.OPERATOR_BEARER);
        }
        String body = mvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        verifyNoInteractions(spaceTradersClient);   // the list read costs the game nothing, on every read
        return body;
    }
}
