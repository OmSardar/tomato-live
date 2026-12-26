package tech.omslabs.tomatolive.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tech.omslabs.tomatolive.auth.enums.Role;
import tech.omslabs.tomatolive.auth.repository.UserRepository;
import tech.omslabs.tomatolive.auth.service.CurrentUserService;
import tech.omslabs.tomatolive.auth.service.CurrentUserService.Identity;
import tech.omslabs.tomatolive.support.SupportService.AdminDelayDiagnosticsResponse;
import tech.omslabs.tomatolive.support.SupportService.SupportOutcome;
import tech.omslabs.tomatolive.support.SupportService.SupportResponse;

@RestController
@Tag(name = "Support", description = "Grounded AI customer support and administrative delay diagnostics")
@SecurityRequirement(name = "bearerAuth")
public class SupportController {

    public record SupportRequest(
            @NotNull(message = "order_id is required.")
            @JsonProperty("order_id")
            UUID orderId,
            @NotBlank(message = "question must not be blank.")
            @Size(max = 500, message = "question must not exceed 500 characters.")
            String question
    ) {
    }

    private final CurrentUserService currentUserService;
    private final SupportRateLimit supportRateLimit;
    private final SupportService supportService;
    private final ObjectProvider<UserRepository> userRepositoryProvider;

    public SupportController(
            CurrentUserService currentUserService,
            SupportRateLimit supportRateLimit,
            SupportService supportService,
            ObjectProvider<UserRepository> userRepositoryProvider) {
        this.currentUserService = currentUserService;
        this.supportRateLimit = supportRateLimit;
        this.supportService = supportService;
        this.userRepositoryProvider = userRepositoryProvider;
    }

    @PostMapping("/api/support/ask")
    @Operation(
            summary = "Ask grounded AI customer support about an owned order (CUSTOMER only)",
            description = "Gemini selects only one read-only zero-arg tool intent (get_order_progress or diagnose_delay). "
                    + "All factual fields and answers are built deterministically in Java from PostgreSQL, Redis, "
                    + "EtaCalculator, and DelayPolicy. Returns 404 for both unknown and cross-customer orders. "
                    + "Protected by optional Redis fixed-window per-customer rate limiting (10 req / 30s default).")
    public ResponseEntity<SupportResponse> ask(
            @Valid @RequestBody SupportRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        Identity identity = currentUserService.from(jwt);
        supportRateLimit.enforce(identity.actorId());
        SupportOutcome outcome = supportService.ask(identity, request.orderId(), request.question());
        return ResponseEntity.ok()
                .header("Cache-Control", "private, no-store")
                .header("X-Support-Router", outcome.routerSource())
                .header("X-Support-Tool", outcome.tool().wireName())
                .body(outcome.response());
    }

    @GetMapping("/api/admin/orders/{id}/delay")
    @Operation(
            summary = "Get deterministic operational delay diagnostics for an order (ADMIN only)",
            description = "Direct PostgreSQL + Redis + DelayPolicy inspection without calling Gemini.")
    public ResponseEntity<AdminDelayDiagnosticsResponse> delayDiagnostics(
            @PathVariable UUID id,
            @AuthenticationPrincipal Jwt jwt) {
        UserRepository repo = userRepositoryProvider.getIfAvailable();
        if (repo != null) {
            Identity identity = currentUserService.from(jwt);
            boolean activeAdmin = repo.findByIdAndEnabledTrue(identity.userId())
                    .map(user -> user.getRole() == Role.ADMIN)
                    .orElse(false);
            if (!activeAdmin) {
                throw new AccessDeniedException("Admin account is disabled or role mismatch.");
            }
        }
        AdminDelayDiagnosticsResponse response = supportService.diagnoseForAdmin(id);
        return ResponseEntity.ok()
                .header("Cache-Control", "private, no-store")
                .body(response);
    }
}
