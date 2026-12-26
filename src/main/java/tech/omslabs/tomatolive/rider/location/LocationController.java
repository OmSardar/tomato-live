package tech.omslabs.tomatolive.rider.location;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.service.CurrentUserService;

@RestController
@Tag(name = "Riders", description = "Rider 5-second location pings backed by Redis GEO")
@SecurityRequirement(name = "bearerAuth")
public class LocationController {

    public record LocationResponse(
            @JsonProperty("updated_at") Instant updatedAt
    ) {
    }

    private final CurrentUserService currentUserService;
    private final RiderLocationStore locationStore;
    private final ObjectProvider<JdbcTemplate> jdbcTemplateProvider;

    public LocationController(
            CurrentUserService currentUserService,
            RiderLocationStore locationStore,
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        this.currentUserService = currentUserService;
        this.locationStore = locationStore;
        this.jdbcTemplateProvider = jdbcTemplateProvider;
    }

    @PostMapping("/api/riders/{id}/location")
    @Operation(summary = "Update authenticated rider coordinates (RIDER self only; no DB write)")
    public ResponseEntity<LocationResponse> updateLocation(
            @PathVariable UUID id,
            @Valid @RequestBody LocationRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        currentUserService.requireOwner(jwt, Role.RIDER, id);
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        if (jdbcTemplate != null) {
            Boolean enabled = jdbcTemplate.queryForObject(
                    """
                    SELECT EXISTS (
                        SELECT 1 FROM riders r JOIN users u ON u.id = r.user_id
                        WHERE r.id = ? AND r.enabled = TRUE AND u.enabled = TRUE AND u.role = 'RIDER'
                    )
                    """,
                    Boolean.class,
                    id);
            if (!Boolean.TRUE.equals(enabled)) {
                throw new AccessDeniedException("Rider account is disabled.");
            }
        }
        Instant updatedAt = locationStore.update(id, request);
        return ResponseEntity.ok(new LocationResponse(updatedAt));
    }
}
