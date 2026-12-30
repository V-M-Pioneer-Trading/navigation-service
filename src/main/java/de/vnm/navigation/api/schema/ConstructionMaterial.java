package de.vnm.navigation.api.schema;

import io.swagger.v3.oas.annotations.media.Schema;

/** One good a construction site needs. */
public record ConstructionMaterial(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String tradeSymbol,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int required,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int fulfilled) {
}
