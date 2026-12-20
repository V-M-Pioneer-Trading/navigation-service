package de.vnm.navigation.service;

/** How one gate re-read ended (meta#351); what the operator is told. */
public enum GateOutcome {
    /** Gate read: its connections and gate rows replaced. */
    READ,
    /** The gate waypoint is still uncharted: one call, connections untouched. */
    UNCHARTED,
    /** The gate is under construction: one call, connections untouched. */
    UNDER_CONSTRUCTION,
    /** No stored gate (no call), or the game no longer calls the stored waypoint a jump gate. */
    NO_GATE,
    /** The game answered 400 or 404 for the gate: nothing stored. */
    UNREADABLE
}
