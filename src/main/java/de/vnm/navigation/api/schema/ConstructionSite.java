package de.vnm.navigation.api.schema;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/** A construction site as last read from the game. */
public record ConstructionSite(
        @JsonProperty("isComplete") @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean isComplete,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "When the stored numbers were read, ISO-8601")
        String readAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<ConstructionMaterial> materials) {
}
