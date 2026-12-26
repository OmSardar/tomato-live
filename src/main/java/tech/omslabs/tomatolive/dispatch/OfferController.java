package tech.omslabs.tomatolive.dispatch;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService;
import tech.omslabs.tomatolive.dispatch.OfferService.AcceptOfferResponse;
import tech.omslabs.tomatolive.dispatch.OfferService.OfferListResponse;

@RestController
@RequestMapping("/api/riders/{id}/offers")
@Tag(name = "Riders", description = "Rider location pings and delivery offer retrieval/acceptance")
@SecurityRequirement(name = "bearerAuth")
public class OfferController {

    private final CurrentUserService currentUserService;
    private final OfferService offerService;

    public OfferController(CurrentUserService currentUserService, OfferService offerService) {
        this.currentUserService = currentUserService;
        this.offerService = offerService;
    }

    @GetMapping
    @Operation(summary = "List unexpired pending delivery offers for the authenticated rider")
    public ResponseEntity<OfferListResponse> getOffers(
            @PathVariable UUID id,
            @AuthenticationPrincipal Jwt jwt) {
        currentUserService.requireOwner(jwt, Role.RIDER, id);
        return ResponseEntity.ok(offerService.getActiveOffers(id));
    }

    @PostMapping("/{offerId}/accept")
    @Operation(summary = "Accept a pending delivery offer atomically (no request body required)")
    public ResponseEntity<AcceptOfferResponse> acceptOffer(
            @PathVariable UUID id,
            @PathVariable UUID offerId,
            @AuthenticationPrincipal Jwt jwt) {
        currentUserService.requireOwner(jwt, Role.RIDER, id);
        return ResponseEntity.ok(offerService.acceptOffer(id, offerId));
    }
}
