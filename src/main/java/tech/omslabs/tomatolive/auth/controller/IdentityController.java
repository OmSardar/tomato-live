package tech.omslabs.tomatolive.auth.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tech.omslabs.tomatolive.auth.service.CurrentUserService;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;

@RestController
@Tag(name = "Identity", description = "Authenticated identity diagnostic endpoints (non-mandatory)")
@SecurityRequirement(name = "bearerAuth")
public class IdentityController {

    private final CurrentUserService currentUserService;

    public IdentityController(CurrentUserService currentUserService) {
        this.currentUserService = currentUserService;
    }

    @GetMapping("/api/me")
    @Operation(summary = "Return authenticated identity")
    public Identity me(@AuthenticationPrincipal Jwt jwt) {
        return currentUserService.from(jwt);
    }

    @GetMapping("/api/admin/me")
    @Operation(summary = "Return authenticated ADMIN identity")
    public Identity adminMe(@AuthenticationPrincipal Jwt jwt) {
        return currentUserService.from(jwt);
    }
}
