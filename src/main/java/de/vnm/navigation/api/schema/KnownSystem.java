package de.vnm.navigation.api.schema;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/** One system this service knows. Serialized from this record, so field order is the wire order. */
public record KnownSystem(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, example = "X1-FQ86") String symbol,
        @Schema(nullable = true, description = "Galaxy x coordinate. Null means \"not read yet\": the system was charted before known-systems storage existed, or it is only known through another system's gate and not yet read, or its own record could not be read on its first walk. Filled by the next explicit refresh of that system (`POST /systems/{systemSymbol}/waypoints/refresh`), or by a first walk or refresh of another system whose gate lists it.")
        Integer x,
        @Schema(nullable = true, description = "Galaxy y coordinate. Null in the same cases as `x`: not read yet.")
        Integer y,
        @Schema(nullable = true, example = "ORANGE_STAR", description = "Star type. Null in the same cases as `x`: not read yet.")
        String type,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "True when this service holds the system's full waypoint walk; nothing else makes a system charted.")
        boolean charted,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "System symbols this system's own jump gate listed, sorted, never the system itself. Empty can mean the system has no jump gate, or that its gate was not read (yet): the gate is uncharted or under construction, unreadable, or its read failed on the system's first walk. The list cannot tell these apart. A gate is read only on a system's first walk and on an explicit refresh, never by a read, a poll or a timer. A non-empty list is only what this system's own gate said, never mirrored from the other end.")
        List<String> connections,
        @Schema(nullable = true, example = "X1-FQ86-I1", description = "Symbol of this system's jump gate waypoint, the value a jump to this system takes. Null means the gate's symbol is not stored: the system's gate was not read, or the system was seen only through another gate that was not read.")
        String gate) {
}
