package de.vnm.navigation.api.schema;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/** One system this service knows. Serialized from this record, so field order is the wire order. */
public record KnownSystem(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, example = "X1-FQ86") String symbol,
        @Schema(nullable = true, description = "Galaxy x coordinate. Null when this service holds no record of the system's own position: a system charted before known-systems storage existed, or one seen only through another system's gate and not yet read.")
        Integer x,
        @Schema(nullable = true, description = "Galaxy y coordinate. Null in the same cases as `x`.")
        Integer y,
        @Schema(nullable = true, example = "ORANGE_STAR", description = "Star type. Null in the same cases as `x`.")
        String type,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "True when this service holds the system's full waypoint walk; nothing else makes a system charted.")
        boolean charted,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "System symbols this system's own jump gate listed, sorted, never the system itself. Empty when the gate was never read, was uncharted or under construction, or is unreadable: empty means \"not known\", not \"no gate\". Connections are never mirrored from the other end.")
        List<String> connections) {
}
