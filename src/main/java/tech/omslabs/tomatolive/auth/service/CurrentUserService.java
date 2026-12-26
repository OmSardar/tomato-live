package tech.omslabs.tomatolive.auth.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import tech.omslabs.tomatolive.auth.enums.Role;

@Service
public class CurrentUserService {

    public record Identity(
            @JsonProperty("user_id") UUID userId,
            @JsonProperty("actor_id") UUID actorId,
            Role role
    ) {
    }

    public Identity from(Jwt jwt) {
        if (jwt == null) {
            throw new AccessDeniedException("Authentication token is required");
        }
        UUID userId = parseUuid(jwt.getSubject(), "sub");
        UUID actorId = parseUuid(jwt.getClaimAsString("actor_id"), "actor_id");
        String roleClaim = jwt.getClaimAsString("role");
        if (roleClaim == null || roleClaim.isBlank()) {
            throw new AccessDeniedException("Missing role claim");
        }
        final Role role;
        try {
            role = Role.valueOf(roleClaim);
        } catch (IllegalArgumentException e) {
            throw new AccessDeniedException("Unknown role claim");
        }
        return new Identity(userId, actorId, role);
    }

    public void requireOwner(Jwt jwt, Role expectedRole, UUID resourceOwner) {
        Identity identity = from(jwt);
        if (expectedRole == null || resourceOwner == null) {
            throw new AccessDeniedException("Access denied");
        }
        if (identity.role() != expectedRole || !identity.actorId().equals(resourceOwner)) {
            throw new AccessDeniedException("Access to this resource is denied");
        }
    }

    private static UUID parseUuid(String value, String claimName) {
        if (value == null || value.isBlank()) {
            throw new AccessDeniedException("Missing " + claimName + " claim");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new AccessDeniedException("Invalid " + claimName + " claim");
        }
    }
}
