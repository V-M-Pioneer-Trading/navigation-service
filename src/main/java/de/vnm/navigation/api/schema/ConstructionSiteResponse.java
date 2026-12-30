package de.vnm.navigation.api.schema;

import io.swagger.v3.oas.annotations.media.Schema;

/** What is stored of a waypoint's construction site; {@code site} is null when nobody read it. The runtime body. */
public record ConstructionSiteResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String symbol,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ConstructionSite site) {
}
