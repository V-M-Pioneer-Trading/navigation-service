package de.vnm.navigation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.introspection.TestCenter;
import de.vnm.navigation.repository.Store;
import de.vnm.navigation.repository.TestStore;
import de.vnm.navigation.service.ObservationService;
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

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * meta#576: the write lock is held for a few round trips, however many waypoints a refresh or a
 * scan brings. Atlas answers each in tens of milliseconds.
 */
@SpringBootTest
@Import(CommandTap.class)
class WriteRoundTripsTest {

    private static final String SYSTEM = "X1-AA11";

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        TestEnvironment.store(registry);
        TestCenter.register(registry);
    }

    @MockitoBean SpaceTradersClient client;
    @Autowired WaypointService waypoints;
    @Autowired ObservationService observations;
    @Autowired Store store;
    @Autowired ObjectMapper mapper;

    private final List<String> commands = new CopyOnWriteArrayList<>();

    @BeforeEach
    void emptyTheStore() {
        TestStore.empty(store);
    }

    @AfterEach
    void removeTheTap() {
        CommandTap.onCommand = event -> {
        };
    }

    @Test
    void aRefreshAndAScanOfManyWaypointsTakeFewRoundTrips() throws Exception {
        String rows = IntStream.range(10, 100).mapToObj(i -> waypoint("A" + i, i < 50)).collect(Collectors.joining(","));
        List<JsonNode> listing = java.util.stream.StreamSupport
                .stream(mapper.readTree("[" + rows + "]").spliterator(), false).toList();
        when(client.fetchWaypointsBySystem(eq(SYSTEM), any())).thenReturn(listing);
        when(client.fetchSystem(any(), any())).thenReturn(
                mapper.readTree("{\"symbol\":\"" + SYSTEM + "\",\"type\":\"RED_STAR\",\"x\":1,\"y\":2}"));
        waypoints.getWaypointsBySystem(SYSTEM, TestCenter.OPERATOR, false, "Bearer x");

        count();
        waypoints.refreshWaypointsBySystem(SYSTEM, TestCenter.OPERATOR, "Bearer x");
        assertThat(commands).as("refresh of 90").hasSizeLessThanOrEqualTo(20);

        String scanned = IntStream.range(10, 50).mapToObj(i -> waypoint("A" + i, true)).collect(Collectors.joining(","));
        count();
        observations.record("scan-waypoints", mapper.readTree("{\"waypoints\":[" + scanned + "]}"),
                Instant.now().toString());
        assertThat(commands).as("scan of 40 waypoints").hasSizeLessThanOrEqualTo(6);

        String systems = IntStream.range(10, 50).mapToObj(i -> "{\"symbol\":\"X1-BB" + i
                + "\",\"type\":\"RED_STAR\",\"x\":1,\"y\":2}").collect(Collectors.joining(","));
        count();
        observations.record("scan-systems", mapper.readTree("{\"systems\":[" + systems + "]}"),
                Instant.now().toString());
        assertThat(commands).as("scan of 40 systems").hasSizeLessThanOrEqualTo(4);
        assertThat(TestStore.records(store)).isEqualTo(41);
        assertThat(TestStore.waypoints(store)).isEqualTo(90);
    }

    private void count() {
        commands.clear();
        CommandTap.onCommand = event -> {
            if (List.of("find", "getMore", "insert", "update", "delete").contains(event.getCommandName())) {
                commands.add(event.getCommandName());
            }
        };
    }

    private static String waypoint(String suffix, boolean building) {
        return "{\"symbol\":\"" + SYSTEM + "-" + suffix + "\",\"systemSymbol\":\"" + SYSTEM
                + "\",\"type\":\"ASTEROID\",\"x\":1,\"y\":2,\"isUnderConstruction\":" + building + "}";
    }
}
