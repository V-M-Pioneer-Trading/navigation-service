package de.vnm.navigation;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.support.OldFile;
import de.vnm.navigation.support.TestEnvironment;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * meta#576: after the copy, every route answers as the SQLite version did over the same data,
 * byte for byte, before and after writes. {@code copy/answers-before.txt} was recorded from that
 * version ({@link AnswerScript}).
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext
class SameAnswersAfterCopyTest {

    private static final GenericContainer<?> MONGO = TestEnvironment.newMongo();

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        MONGO.start();   // its own: the copy wants an empty store
        TestEnvironment.store(registry, TestEnvironment.uri(MONGO));
        registry.add("navigation.sqlite-path", () -> OldFile.create().toString());
        TestCenter.register(registry);
    }

    @AfterAll
    static void stop() {
        MONGO.stop();
    }

    @MockitoBean SpaceTradersClient client;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;

    @Test
    void theAnswersAreThoseOfTheSqliteVersion() throws Exception {
        String before;
        try (var recorded = getClass().getResourceAsStream("/copy/answers-before.txt")) {
            before = new String(recorded.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertThat(AnswerScript.run(mvc, mapper, client)).isEqualTo(before);
    }
}
