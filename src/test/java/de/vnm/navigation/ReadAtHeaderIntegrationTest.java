package de.vnm.navigation;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.introspection.TestCenter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code X-Read-At} (meta#518): when what the answer shows was read from the game, on the whole
 * application and a real SQLite file.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ReadAtHeaderIntegrationTest {

    private static final Path DATABASE = temporaryDatabase();
    private static final String SYSTEM = "X1-FQ86";
    private static final String SYMBOL = "X1-FQ86-B29";
    private static final String SHIPYARD = "/api/navigation/v1/waypoints/" + SYMBOL + "/shipyard";
    private static final String STORED_AT = "2026-12-01T10:15:30Z";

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
        jdbc.execute("DELETE FROM shipyards");
    }

    @Test
    void aStoredShipyardSaysWhenItWasRead_toAVisitorToo() throws Exception {
        store("shipyards", STORED_AT);

        mvc.perform(get(SHIPYARD)).andExpect(status().isOk()).andExpect(header().string("X-Read-At", STORED_AT));

        verifyNoInteractions(spaceTradersClient);
    }

    @Test
    void aLiveShipyardReadSaysNow_andTheStoredAnswerThenSaysTheSame() throws Exception {
        when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, TestCenter.OPERATOR_BEARER))
                .thenReturn(mapper.readTree("{\"symbol\":\"" + SYMBOL + "\"}"));
        Instant before = Instant.now();

        String live = readAt(mvc.perform(get(SHIPYARD).header("Authorization", TestCenter.OPERATOR_BEARER)));

        assertThat(Instant.parse(live)).isBetween(before, Instant.now());
        mvc.perform(get(SHIPYARD)).andExpect(header().string("X-Read-At", live));
        verify(spaceTradersClient).fetchShipyard(SYSTEM, SYMBOL, TestCenter.OPERATOR_BEARER);
    }

    @Test
    void aShipyardRefreshSaysNow() throws Exception {
        store("shipyards", STORED_AT);
        when(spaceTradersClient.fetchShipyard(SYSTEM, SYMBOL, TestCenter.OPERATOR_BEARER))
                .thenReturn(mapper.readTree("{\"symbol\":\"" + SYMBOL + "\"}"));
        Instant before = Instant.now();

        String live = readAt(mvc.perform(post(SHIPYARD + "/refresh").header("Authorization", TestCenter.OPERATOR_BEARER)));

        assertThat(Instant.parse(live)).isBetween(before, Instant.now());
    }

    /** A row whose time cannot be read is still served; the answer just does not claim one. */
    @Test
    void anUnreadableStoredTimeGivesNoHeader() throws Exception {
        store("shipyards", "not-a-timestamp");

        mvc.perform(get(SHIPYARD)).andExpect(status().isOk()).andExpect(header().doesNotExist("X-Read-At"));
    }

    private void store(String table, String fetchedAt) {
        jdbc.update("INSERT INTO " + table + " (symbol, system_symbol, raw_json, fetched_at) VALUES (?, ?, ?, ?)",
                SYMBOL, SYSTEM, "{\"symbol\":\"" + SYMBOL + "\"}", fetchedAt);
    }

    private static String readAt(ResultActions result) throws Exception {
        return result.andExpect(status().isOk()).andReturn().getResponse().getHeader("X-Read-At");
    }

    private static Path temporaryDatabase() {
        try {
            Path directory = Files.createTempDirectory("navigation-service-read-at-it");
            directory.toFile().deleteOnExit();
            Path database = directory.resolve("nav.db");
            database.toFile().deleteOnExit();
            return database;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
