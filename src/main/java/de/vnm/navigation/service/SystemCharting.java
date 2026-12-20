package de.vnm.navigation.service;

import com.fasterxml.jackson.databind.JsonNode;
import de.vnm.navigation.client.SpaceTradersClient;
import de.vnm.navigation.exception.ApiException;
import de.vnm.navigation.repository.SystemRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Everything a first walk of a system adds to the known-systems list (meta#201): the system's
 * own record, what its jump gate lists, and the record of each unseen system at the far end.
 *
 * <p>The whole extra step lives here and {@link WaypointService} calls it from one block, so
 * removing it or changing its trigger is a small edit. A plain class, not a second service.
 *
 * <h3>The call budget is the contract</h3>
 * SpaceTraders is called only when required. A bundle runs on a first walk of a system (no
 * {@code system_fetches} row) or an explicit refresh, and nowhere else. One bundle costs:
 * the walk pages, plus one system read (skipped when the record is stored and the call is not
 * an explicit refresh), plus one gate read (only a charted, finished gate), plus at most
 * {@link #MAX_FAR_END_READS} reads of unseen far ends. No retry, no timer, no cache expiry.
 * A record that another live walk has claimed (a far end, or this system's own record on a first
 * walk) is skipped, not read twice and not waited for: the claimant's commit stores it. If the
 * claimant fails, that record stays unread until the next event that reads it (an explicit
 * refresh, or a gate listing it). A walk claims a far end only when it is about to read it.
 *
 * <p>All reads happen before any write. On a first walk only the walk is all or nothing: a
 * failing own-record or gate read (a gate answering 400 or 404 is final, the same result) is
 * logged, stores nothing, and the walk still commits, so a failing endpoint costs one request
 * once and never multiplies per caller. Nothing retries it: only an explicit refresh, or another
 * system's gate listing it as a far end, reads it again. An explicit refresh is all or nothing:
 * a failing record or gate read fails the request with nothing changed. A far end is best
 * effort everywhere: the first failure stops the far-end reads and the bundle still commits.
 *
 * <h3>The gate re-read is a second, smaller budget (meta#351)</h3>
 * {@link #rereadGate} runs only on the operator's click: one waypoint read, then one gate read
 * when the gate is charted and finished. At most two calls, never the walk, never a system record.
 */
class SystemCharting {

    private static final Logger log = LoggerFactory.getLogger(SystemCharting.class);

    // shortcut: 10 keeps one bundle near 16 requests at st-gateway's pace; raise it when a
    // gate with more than 10 unseen ends matters. A constant, not a property.
    static final int MAX_FAR_END_READS = 10;

    private final SpaceTradersClient client;
    private final SystemRepository systems;
    /**
     * System symbols whose record a live walk has claimed to read (meta#274). Walks read outside
     * the transaction, so without this two concurrent walks would read one far end twice. Nothing
     * ever waits on a claim: a lost claim means "skip it", and the claiming walk's commit stores
     * the record (if that walk fails, the record stays unread: a best-effort miss, never retried).
     */
    private final Set<String> claimed = ConcurrentHashMap.newKeySet();

    SystemCharting(SpaceTradersClient client, SystemRepository systems) {
        this.client = client;
        this.systems = systems;
    }

    /**
     * A bundle that has claimed nothing yet. The caller runs {@link Bundle#readOwn()} and must
     * call {@link Bundle#release()} in a {@code finally}, so a failing read still gives its claims back.
     */
    Bundle bundle(String systemSymbol, boolean explicitRefresh, String callerAuthorization) {
        return new Bundle(systemSymbol, callerAuthorization, explicitRefresh);
    }

    private JsonNode readRecord(String symbol, String callerAuthorization) {
        JsonNode data = client.fetchSystem(symbol, callerAuthorization);
        // Strict: nothing here defaults, a half-read record would store a position that is a lie.
        if (!symbol.equals(data.path("symbol").asText(null))
                || data.path("type").asText("").isBlank()
                || !data.path("x").isIntegralNumber() || !data.path("y").isIntegralNumber()) {
            throw new ApiException(HttpStatus.BAD_GATEWAY,
                    "SpaceTraders returned an unusable system record for " + symbol);
        }
        return data;
    }

    private record SystemRecord(JsonNode data) {
        void store(SystemRepository systems) {
            systems.upsertSystem(data.path("symbol").asText(), data.path("type").asText(),
                    data.path("x").asInt(), data.path("y").asInt());
        }
    }

    /** One bundle in flight: reads first ({@link #readAround}), then {@link #write}. */
    class Bundle {
        private final String systemSymbol;
        private final String callerAuthorization;
        private final boolean explicitRefresh;
        private SystemRecord own;
        private final Map<String, SystemRecord> farEndRecords = new LinkedHashMap<>();
        private final List<String> connections = new ArrayList<>();
        private boolean gateRead;
        private final Map<String, String> gateWaypoints = new LinkedHashMap<>();
        private final Set<String> mine = new HashSet<>();

        private Bundle(String systemSymbol, String callerAuthorization, boolean explicitRefresh) {
            this.systemSymbol = systemSymbol;
            this.callerAuthorization = callerAuthorization;
            this.explicitRefresh = explicitRefresh;
        }

        /** Step 1, before the walk: the system's own record, so a failure here wastes no walk page. */
        void readOwn() {
            // An explicit refresh always reads (a lost claim never skips it); a first walk skips
            // a record another walk claimed or that is stored.
            boolean won = claim(systemSymbol);
            if (explicitRefresh || (won && !systems.hasRecord(systemSymbol))) {
                try {
                    own = new SystemRecord(readRecord(systemSymbol, callerAuthorization));
                } catch (RuntimeException e) {
                    if (explicitRefresh) {
                        throw e;
                    }
                    // First walk: the walk is the contract, the record is a bonus. Charted with no
                    // position; nothing reads it again except an explicit refresh or another gate.
                    log.warn("Own record of {} not read ({}); the walk goes on without it", systemSymbol, describe(e));
                }
            }
        }

        /** Gives back every claim of this bundle: after the commit, or after any failure. */
        void release() {
            claimed.removeAll(mine);
            mine.clear();
        }

        private boolean claim(String symbol) {
            boolean won = claimed.add(symbol);
            if (won) {
                mine.add(symbol);
            }
            return won;
        }

        /** Steps 3 and 4, after the walk: the gate, then the unseen far ends. */
        void readAround(List<JsonNode> walked) {
            String gate = readableGate(walked);
            if (gate == null) {
                return;   // not read: what is stored stays as it is; empty means "not known", not "no gate"
            }
            JsonNode listed;
            try {
                listed = readGate(gate);
            } catch (RuntimeException e) {
                if (explicitRefresh) {
                    throw e;   // an explicit refresh is all or nothing: the operator sees it and clicks again
                }
                // First walk: no connection rows and no far-end reads (they hang off the gate); the walk still commits.
                log.warn("Gate {} of {} not read ({}); the walk goes on without connections", gate, systemSymbol, describe(e));
                return;
            }
            if (listed == null) {
                return;   // answered 400 or 404: the same, and never retried
            }
            gateRead = true;
            gateWaypoints.put(systemSymbol, gate);
            TreeSet<String> farEnds = farEnds(systemSymbol, listed, gateWaypoints);
            connections.addAll(farEnds);
            int reads = 0;
            for (String far : farEnds) {
                if (reads == MAX_FAR_END_READS) {
                    break;   // checked before the claim: a symbol this walk will not read is never claimed
                }
                if (!claim(far)) {
                    continue;   // another live walk reads it, and its commit stores it
                }
                if (systems.hasRecord(far)) {
                    continue;
                }
                reads++;
                try {
                    farEndRecords.put(far, new SystemRecord(readRecord(far, callerAuthorization)));
                } catch (ApiException e) {
                    log.warn("Far end {} of {} not read ({}); the rest are listed by symbol only",
                            far, systemSymbol, e.getStatus());
                    break;   // best effort: the first failure of any class ends the far-end reads
                }
            }
        }

        /** Step 5, after the walk's own writes and inside the same transaction. */
        void write() {
            if (own != null) {
                own.store(systems);
            }
            farEndRecords.values().forEach(r -> r.store(systems));
            if (gateRead) {
                // Only a gate that was read speaks for the connections; a refresh that could not
                // read it leaves what an earlier read stored exactly as it is.
                systems.replaceConnections(systemSymbol, connections);
                systems.upsertGateWaypoints(gateWaypoints);
            }
        }

        /** The symbol of the gate worth reading, or null: none, uncharted, or under construction. */
        private String readableGate(List<JsonNode> walked) {
            for (JsonNode waypoint : walked) {
                GateState state = gateState(waypoint);
                if (state != GateState.NOT_A_GATE) {
                    return state == GateState.READABLE ? waypoint.path("symbol").asText() : null;
                }
            }
            return null;
        }

        private JsonNode readGate(String gate) {
            return SystemCharting.this.readGate(systemSymbol, gate, callerAuthorization);
        }
    }

    /** What a waypoint answer says about a jump gate; one definition for the walk and the gate re-read. */
    enum GateState { NOT_A_GATE, UNCHARTED, UNDER_CONSTRUCTION, READABLE }

    static GateState gateState(JsonNode waypoint) {
        if (!"JUMP_GATE".equals(waypoint.path("type").asText())) {
            return GateState.NOT_A_GATE;
        }
        for (JsonNode trait : waypoint.path("traits")) {
            if ("UNCHARTED".equals(trait.path("symbol").asText())) {
                return GateState.UNCHARTED;
            }
        }
        return waypoint.path("isUnderConstruction").asBoolean(false) ? GateState.UNDER_CONSTRUCTION : GateState.READABLE;
    }

    /**
     * The gate's connections array, or null when the game answers 400 or 404 (final, never retried).
     * Anything else fails the caller: 401, 403, 429, 5xx, 504 may pass, so the next event retries.
     */
    private JsonNode readGate(String systemSymbol, String gate, String callerAuthorization) {
        try {
            JsonNode connected = client.fetchJumpGate(systemSymbol, gate, callerAuthorization).path("connections");
            if (!connected.isArray()) {
                throw new ApiException(HttpStatus.BAD_GATEWAY,
                        "SpaceTraders returned a jump gate without a connections array: " + gate);
            }
            return connected;
        } catch (ApiException e) {
            if (e.getStatus().value() == 400 || e.getStatus().value() == 404) {
                log.warn("Gate {} cannot be read ({}); its connections stay empty", gate, e.getStatus());
                return null;   // final: not read, and not a reason to forget what an earlier read stored
            }
            throw e;
        }
    }

    /** The far-end systems a gate lists (never the system itself), filling each far end's gate waypoint. */
    private static TreeSet<String> farEnds(String systemSymbol, JsonNode listed, Map<String, String> gateWaypoints) {
        TreeSet<String> farEnds = new TreeSet<>();
        for (JsonNode element : listed) {
            try {
                if (!element.isTextual()) {
                    throw new IllegalArgumentException("not a string");
                }
                String far = Symbols.systemOf(element.asText());
                if (!far.equals(systemSymbol)) {
                    farEnds.add(far);
                    gateWaypoints.put(far, element.asText());   // the far end's gate, from the answer already read
                }
            } catch (IllegalArgumentException e) {
                log.warn("Skipping a gate connection of {} that is not a waypoint symbol: {}",
                        systemSymbol, element.toString().length() > 80
                                ? element.toString().substring(0, 80) : element);
            }
        }
        return farEnds;
    }

    /**
     * The operator's gate re-read (meta#351): at most two game calls, the waypoint then the gate;
     * one when the gate is uncharted or under construction. No page walk, no system record, no far-end
     * record. Reads only: the caller writes in one short transaction ({@link GateReread#write}).
     */
    GateReread rereadGate(String systemSymbol, String gate, String callerAuthorization) {
        JsonNode waypoint = client.fetchWaypoint(systemSymbol, gate, callerAuthorization);   // call 1
        GateState state = gateState(waypoint);
        if (state == GateState.NOT_A_GATE) {
            return new GateReread(GateOutcome.NO_GATE, null, null, systemSymbol, List.of(), Map.of());
        }
        if (state != GateState.READABLE) {
            return new GateReread(state == GateState.UNCHARTED ? GateOutcome.UNCHARTED : GateOutcome.UNDER_CONSTRUCTION,
                    gate, waypoint, systemSymbol, List.of(), Map.of());
        }
        JsonNode listed = readGate(systemSymbol, gate, callerAuthorization);   // call 2
        if (listed == null) {
            return new GateReread(GateOutcome.UNREADABLE, gate, null, systemSymbol, List.of(), Map.of());
        }
        Map<String, String> gateWaypoints = new LinkedHashMap<>();
        gateWaypoints.put(systemSymbol, gate);
        List<String> connections = List.copyOf(farEnds(systemSymbol, listed, gateWaypoints));
        return new GateReread(GateOutcome.READ, gate, waypoint, systemSymbol, connections, gateWaypoints);
    }

    /** What a gate re-read read. {@code waypoint} is what to store (null: nothing); {@code gateWaypoints} is set for READ only. */
    record GateReread(GateOutcome outcome, String gate, JsonNode waypoint, String systemSymbol,
                      List<String> connections, Map<String, String> gateWaypoints) {
        /** Inside the caller's transaction, after its generation check. The waypoint row is the caller's. */
        void write(SystemRepository systems) {
            if (outcome == GateOutcome.READ) {
                systems.replaceConnections(systemSymbol, connections);
                systems.upsertGateWaypoints(gateWaypoints);
            }
        }
    }

    /** Status or class only: never a message, never a header. */
    private static String describe(RuntimeException e) {
        return e instanceof ApiException api ? String.valueOf(api.getStatus()) : e.getClass().getSimpleName();
    }
}
