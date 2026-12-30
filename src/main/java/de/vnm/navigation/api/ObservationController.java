package de.vnm.navigation.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.auth.Scopes;
import de.vnm.navigation.exception.ApiException;
import de.vnm.navigation.introspection.web.RequireScope;
import de.vnm.navigation.service.ObservationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/** Takes what a scan or chart call answered and stores it; never calls the game (meta#344). */
@RestController
@RequestMapping("/api/navigation/v1")
@Tag(name = "Universe", description = "Universe data handed over by a caller")
public class ObservationController {

    /** The body is read at most this far: a hand-over answer is a few KiB, never megabytes. */
    static final int MAX_BODY_BYTES = 1 << 20;

    private final ObservationService observations;
    private final ObjectMapper mapper;

    public ObservationController(ObservationService observations, ObjectMapper mapper) {
        this.observations = observations;
        this.mapper = mapper;
    }

    @Operation(
        summary = "Store what a scan, chart or construction supply call answered",
        description = """
            Body: `{kind: scan-systems | scan-waypoints | chart | construction-supply, data: the game answer's data, verbatim, \
            receivedAt: ISO-8601}`. For fleet-service, right after such a game call, with the operator's own \
            token. Stores the answer in the universe data and makes no game call: `scan-systems` \
            adds systems not yet known; `scan-waypoints` overlays waypoints already stored (an \
            absent waypoint is not inserted, and a stored `UNCHARTED` trait stays unless the scan \
            carries a `chart`); `chart` upserts the full waypoint. Any bad element rejects the whole \
            answer with 400; an answer received before the stored universe's reset is dropped, \
            still 204. Never marks a system as walked. `construction-supply` reads \
            `data.construction` only and stores the site, unless the stored one is already further; a \
            complete site ends the stored waypoint's construction.""",
        requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                schema = @Schema(type = "object", requiredProperties = {"kind", "data", "receivedAt"})))
    )
    @ApiResponses({
        @ApiResponse(responseCode = "204", description = "Stored, or dropped as older than the reset"),
        @ApiResponse(responseCode = "400", description = "Unknown kind or an answer that is not what the game sends",
                     content = @Content),
        @ApiResponse(responseCode = "413", description = "Body over 1 MiB", content = @Content)
    })
    @RequireScope(Scopes.FLEET_CONTROL)
    @PostMapping("/universe/observations")
    public ResponseEntity<Void> observe(HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "body over " + MAX_BODY_BYTES + " bytes");
        }
        JsonNode body;
        try {
            body = mapper.readTree(bytes);
        } catch (IOException notJson) {
            throw new IllegalArgumentException("body is not valid JSON");
        }
        if (body == null || !body.isObject() || !body.path("kind").isTextual() || !body.path("receivedAt").isTextual()) {
            throw new IllegalArgumentException("body needs a textual kind and receivedAt");
        }
        observations.record(body.path("kind").asText(), body.path("data"), body.path("receivedAt").asText());
        return ResponseEntity.noContent().build();
    }
}
