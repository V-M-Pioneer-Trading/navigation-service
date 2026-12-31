package de.vnm.navigation;

import de.vnm.navigation.introspection.TestCenter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/** A message or an exception text with line breaks or other control characters stays on its own line. */
@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
class LogLinesTest {

    private static final Logger log = LoggerFactory.getLogger(LogLinesTest.class);

    private static final String BREAKS = "x\nSECOND\r\nSECOND\u001bSECOND\u0085SECOND\u2028SECOND\u2029SECOND";

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:"
                + Path.of("build", "tmp", "log-lines-" + System.nanoTime() + ".db").toAbsolutePath());
        TestCenter.register(registry);
    }

    @Test
    void aMessageStaysOnOneLine(CapturedOutput output) {
        log.warn("Value: {}", BREAKS);

        assertNoSecondLine(output);
    }

    @Test
    void theTextOfAnExceptionItsCausesAndItsSuppressedOnesStaysOnOneLine(CapturedOutput output) {
        IllegalStateException failure = new IllegalStateException("outer " + BREAKS,
                new IllegalArgumentException("cause " + BREAKS, new RuntimeException("root " + BREAKS)));
        failure.addSuppressed(new UnsupportedOperationException("suppressed " + BREAKS));

        log.error("Failed", failure);

        assertNoSecondLine(output);
        for (String text : new String[] {"outer x", "cause x", "root x", "suppressed x"}) {
            assertThat(output.getAll()).contains(text);
        }
    }

    @Test
    void theStackFramesKeepTheirOwnLines(CapturedOutput output) {
        log.error("Failed", new IllegalStateException("outer", new IllegalArgumentException("cause")));

        assertThat(output.getAll().lines())
                .anyMatch(line -> line.startsWith("\tat de.vnm.navigation.LogLinesTest."))
                .anyMatch(line -> line.startsWith("java.lang.IllegalStateException: outer"))
                .anyMatch(line -> line.startsWith("Caused by: java.lang.IllegalArgumentException: cause"));
    }

    private static void assertNoSecondLine(CapturedOutput output) {
        assertThat(output.getAll()).contains("SECOND");
        assertThat(Arrays.stream(output.getAll().split("[\\n\\r\\u001b\\u0085\\u2028\\u2029]")))
                .noneMatch(line -> line.startsWith("SECOND"));
    }
}
