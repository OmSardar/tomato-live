package tech.omslabs.tomatolive.auth.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tech.omslabs.tomatolive.auth.repository.UserRepository;
import tech.omslabs.tomatolive.auth.service.CurrentUserService;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;

@RestController
@Tag(name = "Identity", description = "Authenticated identity diagnostic endpoints (non-mandatory)")
@SecurityRequirement(name = "bearerAuth")
public class IdentityController {

    private final CurrentUserService currentUserService;
    private final ObjectProvider<UserRepository> userRepositoryProvider;

    public IdentityController(
            CurrentUserService currentUserService,
            ObjectProvider<UserRepository> userRepositoryProvider) {
        this.currentUserService = currentUserService;
        this.userRepositoryProvider = userRepositoryProvider;
    }

    @GetMapping("/api/me")
    @Operation(summary = "Return authenticated identity")
    public Identity me(@AuthenticationPrincipal Jwt jwt) {
        Identity identity = currentUserService.from(jwt);
        requireActiveUser(identity);
        return identity;
    }

    @GetMapping("/api/admin/me")
    @Operation(summary = "Return authenticated ADMIN identity")
    public Identity adminMe(@AuthenticationPrincipal Jwt jwt) {
        Identity identity = currentUserService.from(jwt);
        requireActiveUser(identity);
        return identity;
    }

    private void requireActiveUser(Identity identity) {
        UserRepository repo = userRepositoryProvider.getIfAvailable();
        if (repo == null) {
            return;
        }
        boolean activeAndMatchesRole = repo.findByIdAndEnabledTrue(identity.userId())
                .map(user -> user.getRole() == identity.role())
                .orElse(false);
        if (!activeAndMatchesRole) {
            throw new AccessDeniedException("User account is disabled or role mismatch.");
        }
    }
}
