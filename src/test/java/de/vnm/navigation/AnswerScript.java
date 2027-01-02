package de.vnm.navigation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.introspection.TestCenter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * A fixed run of requests over the data of {@code copy/old-data.sql}: reads, then writes, then
 * reads again. {@code copy/answers-before.txt} is what the SQLite version of this service (before
 * meta#576) answered to it, recorded by running this script against that version.
 */
final class AnswerScript {

    private static final String BASE = "/api/navigation/v1";

    private final MockMvc mvc;
    private final ObjectMapper mapper;
    private final StringBuilder out = new StringBuilder();

    private AnswerScript(MockMvc mvc, ObjectMapper mapper) {
        this.mvc = mvc;
        this.mapper = mapper;
    }

    static String run(MockMvc mvc, ObjectMapper mapper, SpaceTradersClient client) throws Exception {
        AnswerScript script = new AnswerScript(mvc, mapper);
        script.reads();
        script.writes(client);
        script.reads();
        return script.out.toString();
    }

    private void reads() throws Exception {
        for (String path : List.of(
                "/systems",
                "/systems/X1-AA11/waypoints", "/systems/X1-BB11/waypoints", "/systems/X1-OLD1/waypoints",
                "/systems/X1-CC11/waypoints", "/systems/bad/waypoints",
                "/waypoints/X1-AA11-A1", "/waypoints/X1-AA11-I1", "/waypoints/X1-CC11-C1", "/waypoints/X1-AA11-Q1",
                "/waypoints/NOPE",
                "/waypoints/X1-AA11-A1/shipyard", "/waypoints/X1-AA11-A10/shipyard", "/waypoints/X1-CC11-C1/shipyard",
                "/waypoints/X1-AA11-I1/construction", "/waypoints/X1-BB11-Z9/construction",
                "/waypoints/X1-CC11-C1/construction")) {
            send(get(BASE + path), "GET " + path);
        }
    }

    private void writes(SpaceTradersClient client) throws Exception {
        observe("scan-waypoints", "{\"waypoints\":[{\"symbol\":\"X1-AA11-A1\",\"systemSymbol\":\"X1-AA11\","
                + "\"type\":\"GAS_GIANT\",\"x\":4,\"y\":4,\"traits\":[{\"symbol\":\"MARKETPLACE\"}]},"
                + "{\"symbol\":\"X1-EE11-E1\",\"systemSymbol\":\"X1-EE11\",\"type\":\"MOON\",\"x\":1,\"y\":1}]}");
        observe("scan-systems", "{\"systems\":[{\"symbol\":\"X1-ZZ99\",\"type\":\"NEBULA\",\"x\":9,\"y\":9},"
                + "{\"symbol\":\"X1-AA11\",\"type\":\"IGNORED\",\"x\":1,\"y\":1},"
                + "{\"symbol\":\"X1-FF11\",\"type\":\"WHITE_DWARF\",\"x\":-1,\"y\":2}]}");
        observe("chart", "{\"waypoint\":{\"symbol\":\"X1-CC11-C2\",\"systemSymbol\":\"X1-CC11\",\"type\":\"JUMP_GATE\","
                + "\"x\":2,\"y\":2,\"chart\":{\"submittedBy\":\"é\"}},\"transaction\":{\"waypointSymbol\":\"X1-CC11-C2\"}}");
        // Completes the site: the stored gate waypoint stops being under construction.
        observe("construction-supply", "{\"construction\":{\"symbol\":\"X1-AA11-I1\",\"isComplete\":true,"
                + "\"materials\":[{\"tradeSymbol\":\"FAB_MATS\",\"required\":1600,\"fulfilled\":1600}]}}");

        // A walk that still says "under construction" for a waypoint whose stored site is complete.
        when(client.fetchWaypointsBySystem(any(), any())).thenReturn(List.of(
                json("{\"symbol\":\"X1-BB11-Z9\",\"systemSymbol\":\"X1-BB11\",\"type\":\"JUMP_GATE\",\"x\":0,\"y\":0,"
                        + "\"isUnderConstruction\":true,\"traits\":[]}"),
                json("{\"symbol\":\"X1-BB11-B3\",\"systemSymbol\":\"X1-BB11\",\"type\":\"PLANET\",\"x\":2,\"y\":2}")));
        when(client.fetchSystem(any(), any())).thenReturn(json(
                "{\"symbol\":\"X1-BB11\",\"type\":\"NEUTRON_STAR\",\"x\":11,\"y\":12}"));
        when(client.fetchJumpGate(any(), any(), any())).thenReturn(json("{\"connections\":[\"X1-AA11-I1\"]}"));
        send(post(BASE + "/systems/X1-BB11/waypoints/refresh")
                .header("Authorization", TestCenter.OPERATOR_BEARER), "POST refresh X1-BB11");
    }

    private void observe(String kind, String data) throws Exception {
        send(post(BASE + "/universe/observations")
                .header("Authorization", TestCenter.FLEET_CONTROL_BEARER)
                .contentType("application/json")
                .content("{\"kind\":\"" + kind + "\",\"receivedAt\":\"2026-12-20T10:00:00Z\",\"data\":" + data + "}"),
                "POST observation " + kind);
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text);
    }

    private void send(MockHttpServletRequestBuilder request, String title) throws Exception {
        MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
        List<String> lines = new ArrayList<>();
        lines.add("## " + title);
        lines.add(response.getStatus() + " " + response.getContentType());
        lines.add("X-Read-At: " + response.getHeader("X-Read-At"));
        // The listing is a Map.of: which of its two members comes first changes from JVM to JVM, before and after.
        lines.add(response.getContentAsString(StandardCharsets.UTF_8)
                .replaceFirst("^\\{(\"total\":\\d+),(\"data\":.*)\\}$", "{$2,$1}"));
        out.append(String.join("\n", lines)).append('\n');
    }
}
