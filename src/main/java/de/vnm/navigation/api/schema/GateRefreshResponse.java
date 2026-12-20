package de.vnm.navigation.api.schema;

import io.swagger.v3.oas.annotations.media.Schema;

/** What a gate re-read found (meta#351). The jump list is re-read from `GET /systems`, never from this body. */
public record GateRefreshResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "READ: the gate was read and its connections replaced. UNCHARTED or UNDER_CONSTRUCTION: the gate cannot be read yet, nothing changed. NO_GATE: no jump gate is stored for the system, or the game no longer lists the stored waypoint as one. UNREADABLE: the game refused the gate read (400 or 404), nothing changed.")
        Outcome outcome,
        @Schema(nullable = true, example = "X1-FQ86-I1", description = "The gate waypoint symbol the re-read concerned. Null for NO_GATE.")
        String gate) {

    /** Same names as the service's outcome; the schema owns its own enum so the layers stay apart. */
    public enum Outcome { READ, UNCHARTED, UNDER_CONSTRUCTION, NO_GATE, UNREADABLE }
}
