package de.vnm.navigation.api;

import de.vnm.navigation.api.schema.KnownSystem;
import de.vnm.navigation.api.schema.KnownSystemsResponse;
import de.vnm.navigation.introspection.web.AllowPublic;
import de.vnm.navigation.service.SystemService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** The known-systems list: a read of the local store, never an upstream call. */
@RestController
@RequestMapping("/api/navigation/v1")
@Tag(name = "Systems", description = "The systems this service knows")
public class SystemController {

    private final SystemService systemService;

    public SystemController(SystemService systemService) {
        this.systemService = systemService;
    }

    @Operation(
        summary = "List the known systems",
        description = """
            Every system this service knows, sorted by symbol: those with a cached full walk \
            (`charted: true`), those whose own record was read, and those only listed by another \
            system's gate. Answered from the local store alone: it never calls SpaceTraders, for \
            any caller. `x`, `y` and `type` are null when no record of the system itself is \
            stored (charted before this list existed, or known only through a gate). \
            `connections` holds only what the system's own gate listed, and is empty when that \
            gate was never read; empty does not mean the system has no gate."""
    )
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "The known systems",
                     content = @Content(mediaType = "application/json",
                             schema = @Schema(implementation = KnownSystemsResponse.class)))
    })
    @AllowPublic
    @GetMapping("/systems")
    public ResponseEntity<KnownSystemsResponse> listSystems() {
        List<KnownSystem> data = systemService.listKnown().stream()
                .map(s -> new KnownSystem(s.symbol(), s.x(), s.y(), s.type(), s.charted(), s.connections()))
                .toList();
        return ResponseEntity.ok(new KnownSystemsResponse(data, data.size()));
    }
}
