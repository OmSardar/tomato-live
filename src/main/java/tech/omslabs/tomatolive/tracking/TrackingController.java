package tech.omslabs.tomatolive.tracking;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tech.omslabs.tomatolive.auth.service.CurrentUserService;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;
import tech.omslabs.tomatolive.tracking.TrackingReader.TrackingSnapshot;

@RestController
@Tag(name = "Tracking", description = "Authorized customer live order tracking via Server-Sent Events (SSE)")
@SecurityRequirement(name = "bearerAuth")
public class TrackingController {

    private final CurrentUserService currentUserService;
    private final TrackingReader trackingReader;
    private final TrackingHub trackingHub;

    public TrackingController(
            CurrentUserService currentUserService,
            TrackingReader trackingReader,
            TrackingHub trackingHub) {
        this.currentUserService = currentUserService;
        this.trackingReader = trackingReader;
        this.trackingHub = trackingHub;
    }

    @GetMapping(value = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(
            summary = "Stream live order tracking snapshots (owning CUSTOMER only)",
            description = "Bearer JWT header required (never query strings). Browsers should use fetch() streaming.")
    public SseEmitter trackOrder(
            @PathVariable UUID id,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletResponse response) {
        Identity identity = currentUserService.from(jwt);
        TrackingSnapshot initial = trackingReader.loadForCustomer(id, identity.actorId());
        Instant jwtExpiresAt = jwt.getExpiresAt();
        response.setHeader("Cache-Control", "no-store, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        return trackingHub.subscribe(id, identity.actorId(), jwtExpiresAt, initial);
    }
}
