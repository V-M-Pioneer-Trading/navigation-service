package de.vnm.navigation.api.schema;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/** The known-systems list, sorted by symbol, and its count. */
public record KnownSystemsResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<KnownSystem> data,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Integer total) {
}
