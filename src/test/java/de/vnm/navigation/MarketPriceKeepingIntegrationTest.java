package de.vnm.navigation;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.introspection.TestCenter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A market answer without prices (no ship is there) never replaces stored prices (meta#480), and the
 * market answer says when it was read ({@code X-Read-At}). Whole application, real SQLite file.
 */
@SpringBootTest
@AutoConfigureMockMvc
class MarketPriceKeepingIntegrationTest {

    private static final Path DATABASE = temporaryDatabase();
    private static final String SYSTEM = "X1-FQ86";
    private static final String SYMBOL = "X1-FQ86-B29";
    private static final String MARKET = "/api/navigation/v1/waypoints/" + SYMBOL + "/market";
    private static final String STORED_AT = "2026-12-01T10:15:30Z";
    private static final String PRICED = "{\"symbol\":\"" + SYMBOL + "\",\"tradeGoods\":[{\"symbol\":\"FUEL\",\"purchasePrice\":72}]}";
    private static final String NO_GOODS = "{\"symbol\":\"" + SYMBOL + "\"}";
    private static final String EMPTY_GOODS = "{\"symbol\":\"" + SYMBOL + "\",\"tradeGoods\":[]}";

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
        jdbc.execute("DELETE FROM markets");
        jdbc.execute("DELETE FROM shipyards");
    }

    @ParameterizedTest
    @ValueSource(strings = {NO_GOODS, EMPTY_GOODS})
    void anAnswerWithoutPricesLeavesTheStoredPricesAndTheirTime(String priceless) throws Exception {
        store("markets", PRICED, STORED_AT);
        gameAnswers(priceless);
        Instant before = Instant.now();

        // The live read answers what the game said just now.
        String live = response(refresh()).getHeader("X-Read-At");
        assertThat(live).isNotNull();

        assertThat(Instant.parse(live)).isBetween(before, Instant.now());
        mvc.perform(get(MARKET)).andExpect(status().isOk())
           .andExpect(jsonPath("$.tradeGoods[0].purchasePrice").value(72))
           .andExpect(header().string("X-Read-At", STORED_AT));
    }

    @Test
    void aSignedInReadOfAStaleRowAnswersTheLiveReadAndKeepsTheStoredPrices() throws Exception {
        store("markets", PRICED, STORED_AT);
        gameAnswers(NO_GOODS);

        mvc.perform(get(MARKET).header("Authorization", TestCenter.OPERATOR_BEARER))
           .andExpect(status().isOk()).andExpect(jsonPath("$.tradeGoods").doesNotExist());

        mvc.perform(get(MARKET)).andExpect(header().string("X-Read-At", STORED_AT));
        verify(spaceTradersClient).fetchMarket(SYSTEM, SYMBOL, TestCenter.OPERATOR_BEARER);
    }

    @Test
    void anAnswerWithPricesReplacesStoredPrices() throws Exception {
        store("markets", PRICED, STORED_AT);
        gameAnswers(PRICED.replace("72", "80"));

        String live = response(refresh()).getHeader("X-Read-At");
        assertThat(live).isNotNull();

        mvc.perform(get(MARKET)).andExpect(jsonPath("$.tradeGoods[0].purchasePrice").value(80))
           .andExpect(header().string("X-Read-At", live));
    }

    @Test
    void anAnswerWithoutPricesReplacesOneWithoutPrices() throws Exception {
        store("markets", EMPTY_GOODS, STORED_AT);
        gameAnswers(NO_GOODS);

        String live = response(refresh()).getHeader("X-Read-At");
        assertThat(live).isNotNull();

        mvc.perform(get(MARKET)).andExpect(jsonPath("$.tradeGoods").doesNotExist())
           .andExpect(header().string("X-Read-At", live));
    }

    /** A row that cannot be read must not keep its place for good. */
    @Test
    void anUnreadableStoredRowIsReplaced() throws Exception {
        store("markets", "not json", STORED_AT);
        gameAnswers(NO_GOODS);

        refresh().andExpect(status().isOk());

        mvc.perform(get(MARKET)).andExpect(status().isOk()).andExpect(jsonPath("$.symbol").value(SYMBOL));
    }

    @Test
    void aShipyardAnswerReplacesTheStoredOneAsBefore() throws Exception {
        store("shipyards", PRICED, STORED_AT);
        when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, TestCenter.OPERATOR_BEARER))
                .thenReturn(mapper.readTree(NO_GOODS));
        String shipyard = "/api/navigation/v1/waypoints/" + SYMBOL + "/shipyard";

        mvc.perform(post(shipyard + "/refresh").header("Authorization", TestCenter.OPERATOR_BEARER))
           .andExpect(status().isOk());

        mvc.perform(get(shipyard)).andExpect(jsonPath("$.tradeGoods").doesNotExist());
    }

    private void gameAnswers(String body) throws Exception {
        when(spaceTradersClient.fetchMarket(SYSTEM, SYMBOL, TestCenter.OPERATOR_BEARER)).thenReturn(mapper.readTree(body));
    }

    private ResultActions refresh() throws Exception {
        return mvc.perform(post(MARKET + "/refresh").header("Authorization", TestCenter.OPERATOR_BEARER));
    }

    private static org.springframework.mock.web.MockHttpServletResponse response(ResultActions result) throws Exception {
        return result.andExpect(status().isOk()).andReturn().getResponse();
    }

    private void store(String table, String body, String fetchedAt) {
        jdbc.update("INSERT INTO " + table + " (symbol, system_symbol, raw_json, fetched_at) VALUES (?, ?, ?, ?)",
                SYMBOL, SYSTEM, body, fetchedAt);
    }

    private static Path temporaryDatabase() {
        try {
            Path directory = Files.createTempDirectory("navigation-service-market-prices-it");
            directory.toFile().deleteOnExit();
            Path database = directory.resolve("nav.db");
            database.toFile().deleteOnExit();
            return database;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
