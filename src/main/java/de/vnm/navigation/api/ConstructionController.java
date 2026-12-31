package de.vnm.navigation.api;

import de.vnm.navigation.api.schema.ConstructionSiteResponse;
import de.vnm.navigation.auth.CallerAttributes;
import de.vnm.navigation.auth.Scopes;
import de.vnm.navigation.auth.Session;
import de.vnm.navigation.introspection.web.AllowPublic;
import de.vnm.navigation.introspection.web.RequireScope;
import de.vnm.navigation.service.ConstructionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** The stored construction site of a waypoint and its one-call refresh (meta#520). */
@RestController
@RequestMapping("/api/navigation/v1/waypoints/{symbol}/construction")
@Tag(name = "Construction", description = "What a waypoint under construction still needs")
public class ConstructionController {

    private final ConstructionService construction;

    public ConstructionController(ConstructionService construction) {
        this.construction = construction;
    }

    @Operation(
        summary = "Get the stored construction site of a waypoint",
        description = """
            From the store alone for every caller, signed in or not: never a game call. \
            `site: null` means not stored. A site is stored by a supply's answer or by the refresh. \
            `isComplete` is also true when the stored waypoint is no longer under construction."""
    )
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "The stored site, or null",
                     content = @Content(mediaType = "application/json", schema = @Schema(implementation = ConstructionSiteResponse.class))),
        @ApiResponse(responseCode = "400", description = "Malformed waypoint symbol", content = @Content),
        @ApiResponse(responseCode = "401", description = "auth-service says a presented token is not active", content = @Content),
        @ApiResponse(responseCode = "503", description = "auth-service could not verify a presented token", content = @Content)
    })
    @AllowPublic
    @GetMapping
    public ResponseEntity<ConstructionSiteResponse> getConstructionSite(
            @Parameter(description = "Waypoint symbol, e.g. X1-FQ86-I52")
            @PathVariable String symbol) {
        return ResponseEntity.ok(construction.read(symbol));
    }

    @Operation(
        summary = "Re-read a construction site",
        description = """
            Exactly one game call; concurrent clicks on one waypoint share it. Replaces the stored \
            site, except that a supply stored while the read ran is not lowered. A complete site \
            also ends the stored waypoint's construction."""
    )
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "The stored site after the read",
                     content = @Content(mediaType = "application/json", schema = @Schema(implementation = ConstructionSiteResponse.class))),
        @ApiResponse(responseCode = "400", description = "Malformed waypoint symbol", content = @Content),
        @ApiResponse(responseCode = "401", description = "No bearer token, or auth-service says the presented one is not active", content = @Content),
        @ApiResponse(responseCode = "403", description = "A verified session with neither the universe:refresh nor the fleet:control scope", content = @Content),
        @ApiResponse(responseCode = "409", description = "The stored waypoint is not under construction (no game call), or the game universe was reset while the site was read (nothing stored)", content = @Content),
        @ApiResponse(responseCode = "4XX", description = "Any other status st-gateway sent, relayed with its own message and its Retry-After / X-RateLimit-* headers - 429 when the shared rate budget is spent, 401 when the injected agent token was rejected",
                     content = @Content),
        @ApiResponse(responseCode = "503", description = "auth-service could not verify a presented token (`the authentication service could not process this request`), or relayed from st-gateway: no SpaceTraders credential configured",
                     content = @Content),
        @ApiResponse(responseCode = "504", description = "st-gateway did not answer", content = @Content),
        @ApiResponse(responseCode = "502", description = "st-gateway answered with something unreadable", content = @Content)
    })
    @RequireScope({Scopes.UNIVERSE_REFRESH, Scopes.FLEET_CONTROL})
    @PostMapping("/refresh")
    public ResponseEntity<ConstructionSiteResponse> refreshConstructionSite(
            @Parameter(description = "Waypoint symbol, e.g. X1-FQ86-I52")
            @PathVariable String symbol,
            @Parameter(hidden = true)
            @RequestAttribute(value = CallerAttributes.SESSION_ATTRIBUTE, required = false) Session session,
            @Parameter(hidden = true)
            @RequestAttribute(value = CallerAttributes.CALLER_AUTHORIZATION_ATTRIBUTE, required = false)
            String callerAuthorization) {
        return ResponseEntity.ok(construction.refresh(symbol, session, callerAuthorization));
    }
}
