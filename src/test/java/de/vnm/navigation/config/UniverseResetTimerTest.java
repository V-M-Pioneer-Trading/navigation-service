package de.vnm.navigation.config;

import de.vnm.navigation.service.UniverseResetWatcher;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every other test switches the reset poll off, so these pin it: without them the suite stays
 * green with no timer at all and a reset is then never seen in production (meta#309).
 */
class UniverseResetTimerTest {

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withUserConfiguration(UniverseResetConfig.Timer.class);

    @Test
    void theTimerIsOnByDefault() {
        runner.run(context -> assertThat(context).hasSingleBean(ScheduledAnnotationBeanPostProcessor.class));
    }

    @Test
    void theTimerIsOffOnlyWhenThePropertyIsFalse() {
        runner.withPropertyValues("navigation.reset-watch.enabled=false")
              .run(context -> assertThat(context).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class));
    }

    @Test
    void thePollRunsAtStartupAndThenEverySixtySeconds() throws Exception {
        Scheduled scheduled = UniverseResetWatcher.class.getMethod("poll").getAnnotation(Scheduled.class);

        assertThat(scheduled).isNotNull();
        assertThat(scheduled.initialDelay()).isZero();
        assertThat(scheduled.fixedDelay()).isEqualTo(60_000);
    }
}
