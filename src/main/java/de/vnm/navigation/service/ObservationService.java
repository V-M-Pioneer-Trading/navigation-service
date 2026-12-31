package de.vnm.navigation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import de.vnm.navigation.model.WaypointEntity;
import de.vnm.navigation.repository.Store;
import de.vnm.navigation.repository.SystemRepository;
import de.vnm.navigation.repository.UniverseStateRepository;
import de.vnm.navigation.repository.WaypointRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stores what a scan or chart call (meta#344) or a construction supply (meta#520) answered. The caller made the game call; this
 * service makes none, never touches {@code system_fetches}, and writes in one short transaction
 * after every check has passed. Any bad element rejects the whole answer.
 */
@Service
public class ObservationService {

    private static final Logger log = LoggerFactory.getLogger(ObservationService.class);

    /** Most elements one answer may carry; the game's own pages are far smaller. */
    static final int MAX_ELEMENTS = 1000;

    private final WaypointRepository waypoints;
    private final SystemRepository systems;
    private final UniverseStateRepository universe;
    private final ConstructionService construction;
    private final ObjectMapper mapper;
    private final Store store;

    public ObservationService(WaypointRepository waypoints, SystemRepository systems,
                              UniverseStateRepository universe, ConstructionService construction,
                              ObjectMapper mapper,
                              Store store) {
        this.waypoints = waypoints;
        this.systems = systems;
        this.universe = universe;
        this.construction = construction;
        this.mapper = mapper;
        this.store = store;
    }

    /** @throws IllegalArgumentException (400) when any part of the answer is not what the game sends */
    public void record(String kind, JsonNode data, String receivedAtText) {
        Instant receivedAt = parseInstant(receivedAtText);
        if (data == null || !data.isObject()) {
            throw bad("data must be an object");
        }
        if (kind == null) {
            throw bad("kind is required");
        }
        switch (kind) {
            case "scan-systems" -> recordSystems(validSystems(data), receivedAt);
            case "scan-waypoints" -> recordScannedWaypoints(validWaypoints(array(data, "waypoints")), receivedAt);
            case "chart" -> recordChart(validChart(data), receivedAt);
            case "construction-supply" -> recordSupply(
                    ConstructionService.parse(data.path("construction")), receivedAt);
            default -> throw bad("unknown kind: " + kind);
        }
    }

    // ── writes ───────────────────────────────────────────────────────────────────────

    private void recordSystems(List<JsonNode> scanned, Instant receivedAt) {
        store.write(() -> {
            if (beforeReset(receivedAt)) {
                return;
            }
            // Positions never move: an existing record is kept.
            systems.insertMissingRecords(scanned.stream()
                    .map(system -> new SystemRepository.SystemRecord(system.path("symbol").asText(),
                            system.path("type").asText(), system.path("x").asInt(), system.path("y").asInt()))
                    .toList());
        });
    }

    private void recordScannedWaypoints(List<JsonNode> scanned, Instant receivedAt) {
        store.write(() -> {
            if (beforeReset(receivedAt)) {
                return;
            }
            Map<String, WaypointEntity> rows = new HashMap<>(waypoints.findBySymbols(
                    scanned.stream().map(scan -> scan.path("symbol").asText()).toList()));
            Map<String, WaypointEntity> changed = new LinkedHashMap<>();
            for (JsonNode scan : scanned) {
                // Overlay only: an absent row is not inserted, the first walk of that system reads it whole.
                WaypointEntity stored = rows.get(scan.path("symbol").asText());
                WaypointEntity merged = stored == null ? null : overlay(stored, scan);
                if (merged != null) {   // a waypoint named twice is overlaid twice
                    rows.put(merged.getSymbol(), merged);
                    changed.put(merged.getSymbol(), merged);
                }
            }
            waypoints.upsertAll(List.copyOf(changed.values()));
        });
    }

    private void recordChart(JsonNode waypoint, Instant receivedAt) {
        store.write(() -> {
            if (beforeReset(receivedAt)) {
                return;
            }
            waypoints.upsert(entity(waypoint, waypoint));
        });
    }

    private void recordSupply(ConstructionService.Site site, Instant receivedAt) {
        store.write(() -> {
            if (!beforeReset(receivedAt)) {
                construction.handOver(site, receivedAt);
            }
        });
    }

    /** The stored row with the scan laid over it; null when the row cannot be read. */
    private WaypointEntity overlay(WaypointEntity stored, JsonNode scan) {
        JsonNode parsed;
        try {
            parsed = mapper.readTree(stored.getRawJson());
        } catch (Exception unreadable) {
            log.warn("Not overlaying {}: its stored row is unreadable", stored.getSymbol());
            return null;
        }
        if (!(parsed instanceof ObjectNode merged)) {
            return null;
        }
        boolean wasUncharted = hasTrait(merged.path("traits"), "UNCHARTED");
        for (String key : List.of("type", "x", "y", "orbitals", "traits", "chart", "faction")) {
            if (scan.has(key)) {
                merged.set(key, scan.get(key));
            }
        }
        // A scan without a chart says nothing about being charted: keep the stored UNCHARTED trait,
        // else Chart, Negotiate and Repair would be disabled for good.
        if (wasUncharted && !scan.has("chart") && !hasTrait(merged.path("traits"), "UNCHARTED")) {
            ArrayNode traits = merged.path("traits").isArray()
                    ? (ArrayNode) merged.get("traits") : merged.putArray("traits");
            ObjectNode uncharted = traits.addObject();
            uncharted.put("symbol", "UNCHARTED");
        }
        return entity(stored.getSymbol(), merged, stored.getSystemSymbol());
    }

    private WaypointEntity entity(JsonNode symbolSource, JsonNode raw) {
        return entity(symbolSource.path("symbol").asText(), raw, symbolSource.path("systemSymbol").asText());
    }

    private WaypointEntity entity(String symbol, JsonNode raw, String systemSymbol) {
        try {
            return new WaypointEntity(symbol, systemSymbol, raw.path("type").asText(),
                    raw.path("x").asInt(), raw.path("y").asInt(),
                    mapper.writeValueAsString(raw), Instant.now().toString());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize waypoint " + symbol, e);
        }
    }

    private boolean beforeReset(Instant receivedAt) {
        boolean stale = universe.resetDate().map(receivedAt::isBefore).orElse(false);
        if (stale) {
            log.info("Not storing an answer received {}: before the stored universe's reset", receivedAt);
        }
        return stale;
    }

    private static boolean hasTrait(JsonNode traits, String symbol) {
        if (!traits.isArray()) {
            return false;
        }
        for (JsonNode trait : traits) {
            if (symbol.equals(trait.path("symbol").asText())) {
                return true;
            }
        }
        return false;
    }

    // ── validation: all or nothing, before any write ────────────────────────────────

    private List<JsonNode> validSystems(JsonNode data) {
        List<JsonNode> list = elements(array(data, "systems"));
        for (JsonNode system : list) {
            Symbols.requireSystem(text(system, "symbol"));
            text(system, "type");
            integer(system, "x");
            integer(system, "y");
        }
        return list;
    }

    private List<JsonNode> validWaypoints(JsonNode array) {
        List<JsonNode> list = elements(array);
        list.forEach(this::requireWaypoint);
        return list;
    }

    private JsonNode validChart(JsonNode data) {
        JsonNode waypoint = data.path("waypoint");
        requireWaypoint(waypoint);
        if (!waypoint.path("symbol").asText().equals(data.path("transaction").path("waypointSymbol").asText())) {
            throw bad("the chart transaction names another waypoint than the charted one");
        }
        return waypoint;
    }

    private void requireWaypoint(JsonNode waypoint) {
        if (!waypoint.isObject()) {
            throw bad("a waypoint must be an object");
        }
        String symbol = text(waypoint, "symbol");
        String system = Symbols.systemOf(symbol);
        if (!system.equals(text(waypoint, "systemSymbol"))) {
            throw bad("waypoint " + symbol + " does not belong to system " + waypoint.path("systemSymbol").asText());
        }
        text(waypoint, "type");
        integer(waypoint, "x");
        integer(waypoint, "y");
        for (String key : List.of("orbitals", "traits")) {
            if (waypoint.has(key) && !waypoint.get(key).isArray()) {
                throw bad(key + " must be an array");
            }
        }
        for (String key : List.of("chart", "faction")) {
            if (waypoint.has(key) && !waypoint.get(key).isObject()) {
                throw bad(key + " must be an object");
            }
        }
    }

    static JsonNode array(JsonNode data, String field) {
        JsonNode node = data.path(field);
        if (!node.isArray()) {
            throw bad(field + " must be an array");
        }
        return node;
    }

    static List<JsonNode> elements(JsonNode array) {
        if (array.size() > MAX_ELEMENTS) {
            throw bad("more than " + MAX_ELEMENTS + " elements");
        }
        List<JsonNode> list = new ArrayList<>(array.size());
        array.forEach(list::add);
        return list;
    }

    static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank()) {
            throw bad(field + " must be a non-empty string");
        }
        return value.asText();
    }

    static void integer(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw bad(field + " must be an integer");
        }
    }

    private static Instant parseInstant(String text) {
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException | NullPointerException e) {
            throw bad("receivedAt must be an ISO-8601 instant");
        }
    }

    private static IllegalArgumentException bad(String message) {
        return new IllegalArgumentException(message);
    }
}
