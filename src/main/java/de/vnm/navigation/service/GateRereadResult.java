package de.vnm.navigation.service;

/** The answer of a gate re-read: the outcome and the gate waypoint symbol it concerned (null for NO_GATE). */
public record GateRereadResult(GateOutcome outcome, String gate) {
}
