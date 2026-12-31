package de.vnm.navigation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.auth.Session;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.repository.Store;
import de.vnm.navigation.repository.SystemCacheRepository;
import de.vnm.navigation.repository.TestStore;
import de.vnm.navigation.service.WaypointService;
import de.vnm.navigation.support.TestEnvironment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** meta#576: a reader during a system refresh sees the system before it or after it, never a mix. */
@SpringBootTest
class RefreshReaderTest {

    private static final String SYSTEM = "X1-AA11";

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        TestEnvironment.store(registry);
        TestCenter.register(registry);
    }

    @MockitoBean SpaceTradersClient client;
    @MockitoSpyBean SystemCacheRepository systemCache;
    @Autowired WaypointService waypoints;
    @Autowired Store store;
    @Autowired ObjectMapper mapper;

    @BeforeEach
    void emptyTheStore() {
        TestStore.empty(store);
    }

    @Test
    void aReaderSeesTheOldListingUntilTheRefreshCommits() throws Exception {
        Session operator = TestCenter.OPERATOR;
        // More than one driver batch, so a mix would be possible without a snapshot.
        List<JsonNode> old = listing("O", 150);
        List<JsonNode> fresh = listing("N", 120);
        when(client.fetchWaypointsBySystem(eq(SYSTEM), any())).thenReturn(old, fresh);
        when(client.fetchSystem(any(), any())).thenReturn(
                mapper.readTree("{\"symbol\":\"" + SYSTEM + "\",\"type\":\"RED_STAR\",\"x\":1,\"y\":2}"));
        waypoints.getWaypointsBySystem(SYSTEM, operator, false, "Bearer x");

        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        doAnswer(invocation -> {
            invocation.callRealMethod();   // the old rows are gone and the new ones in, not committed
            written.countDown();
            commit.await(10, TimeUnit.SECONDS);
            return null;
        }).when(systemCache).markComplete(SYSTEM);
        CompletableFuture<List<JsonNode>> refresh = CompletableFuture.supplyAsync(
                () -> waypoints.refreshWaypointsBySystem(SYSTEM, operator, "Bearer x"));
        assertThat(written.await(10, TimeUnit.SECONDS)).isTrue();

        assertThat(waypoints.getWaypointsBySystem(SYSTEM, null, false, null)).isEqualTo(old);

        commit.countDown();
        refresh.get(10, TimeUnit.SECONDS);
        assertThat(waypoints.getWaypointsBySystem(SYSTEM, null, false, null)).isEqualTo(fresh);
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
