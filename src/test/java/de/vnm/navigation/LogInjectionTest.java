package de.vnm.navigation;

import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.introspection.TestCenter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** A value a caller sent stays inside the one log line that quotes it. */
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class LogInjectionTest {

    private static final String BASE = "/api/navigation/v1";
    private static final String BREAKS = "x\nFORGED\r\nFORGED\u001bFORGED\u0085FORGED\u2028FORGED";

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:"
                + Path.of("build", "tmp", "log-injection-" + System.nanoTime() + ".db").toAbsolutePath());
        TestCenter.register(registry);
    }

    @MockitoBean SpaceTradersClient spaceTradersClient;

    @Autowired MockMvc mvc;

    @Test
    void aQueryValueCannotStartALogLine(CapturedOutput output) throws Exception {
        for (String path : List.of("/waypoints/X1-FQ86-B29", "/waypoints/X1-FQ86-B29/shipyard",
                "/systems/X1-FQ86/waypoints", "/waypoints/X1-FQ86-B29/construction")) {
            mvc.perform(get(BASE + path).param("forceRefresh", BREAKS));
        }

        assertOneLineEach(output);
    }

    @Test
    void aPathValueCannotStartALogLine(CapturedOutput output) throws Exception {
        mvc.perform(get(BASE + "/waypoints/{symbol}", BREAKS));

        assertOneLineEach(output);
    }

    @Test
    void aBodyValueCannotStartALogLine(CapturedOutput output) throws Exception {
        mvc.perform(post(BASE + "/universe/observations")
                .header("Authorization", TestCenter.FLEET_CONTROL_BEARER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"kind\":\"x\\nFORGED\",\"receivedAt\":\"2026-12-31T00:00:00Z\",\"data\":{}}"));

        assertOneLineEach(output);
    }

    private static void assertOneLineEach(CapturedOutput output) {
        assertThat(output.getAll()).contains("FORGED");
        assertThat(output.getAll().split("[\\n\\r\\u001b\\u0085\\u2028]"))
                .filteredOn(line -> line.startsWith("FORGED"))
                .isEmpty();
    }
}
