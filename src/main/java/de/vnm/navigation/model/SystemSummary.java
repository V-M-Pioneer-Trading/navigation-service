package de.vnm.navigation.model;

import java.util.List;

/**
 * One entry of the known-systems list. {@code type}, {@code x} and {@code y} are null when
 * the service holds no {@code systems} row for the symbol.
 */
public record SystemSummary(String symbol, Integer x, Integer y, String type,
                            boolean charted, List<String> connections) {
}
