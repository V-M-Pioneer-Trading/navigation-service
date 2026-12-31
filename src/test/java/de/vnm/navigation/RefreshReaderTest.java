package de.vnm.navigation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.model.WaypointEntity;
import de.vnm.navigation.repository.Store;
import de.vnm.navigation.repository.TestStore;
import de.vnm.navigation.repository.WaypointRepository;
import de.vnm.navigation.service.WaypointService;
import de.vnm.navigation.support.CommandTap;
import de.vnm.navigation.support.TestEnvironment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** meta#576: a reader during a system refresh sees the system before it or after it, never a mix. */
@SpringBootTest
@Import(CommandTap.class)
class RefreshReaderTest {

    private static final String SYSTEM = "X1-AA11";

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        TestEnvironment.store(registry);
        TestCenter.register(registry);
    }

    @MockitoBean SpaceTradersClient client;
    @Autowired WaypointService waypoints;
    @Autowired WaypointRepository repository;
    @Autowired Store store;
    @Autowired ObjectMapper mapper;

    @BeforeEach
    void emptyTheStore() {
        TestStore.empty(store);
    }

    @AfterEach
    void removeTheTap() {
        CommandTap.onCommand = event -> {
        };
    }

    /** The reader is held between the first and the second batch of its read while a refresh commits. */
    @Test
    void aRefreshThatCommitsInTheMiddleOfARead_isNotSeenByIt() throws Exception {
        // More than the driver's first batch (101), so the read takes two round trips.
        List<JsonNode> old = listing("O", 250);
        List<JsonNode> fresh = listing("N", 220);
        when(client.fetchWaypointsBySystem(eq(SYSTEM), any())).thenReturn(old, fresh);
        when(client.fetchSystem(any(), any())).thenReturn(
                mapper.readTree("{\"symbol\":\"" + SYSTEM + "\",\"type\":\"RED_STAR\",\"x\":1,\"y\":2}"));
        waypoints.getWaypointsBySystem(SYSTEM, TestCenter.OPERATOR, false, "Bearer x");

        CountDownLatch halfRead = new CountDownLatch(1);
        CountDownLatch committed = new CountDownLatch(1);
        Thread[] reader = new Thread[1];
        CommandTap.onCommand = event -> {
            if (Thread.currentThread() == reader[0] && event.getCommandName().equals("getMore")) {
                halfRead.countDown();
                await(committed);
            }
        };
        CompletableFuture<List<String>> read = CompletableFuture.supplyAsync(() -> {
            reader[0] = Thread.currentThread();
            return repository.findBySystemSymbol(SYSTEM).stream().map(WaypointEntity::getSymbol).toList();
        });
        assertThat(halfRead.await(10, TimeUnit.SECONDS)).isTrue();
        waypoints.refreshWaypointsBySystem(SYSTEM, TestCenter.OPERATOR, "Bearer x");
        committed.countDown();

        assertThat(read.get(10, TimeUnit.SECONDS))
                .isEqualTo(old.stream().map(w -> w.path("symbol").asText()).toList());
        assertThat(repository.findBySystemSymbol(SYSTEM)).hasSize(220);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<JsonNode> listing(String prefix, int size) {
        return IntStream.range(100, 100 + size).mapToObj(i -> {
            try {
                return mapper.readTree("{\"symbol\":\"" + SYSTEM + "-" + prefix + i + "\",\"systemSymbol\":\""
                        + SYSTEM + "\",\"type\":\"ASTEROID\",\"x\":1,\"y\":2}");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).toList();
    }
}
