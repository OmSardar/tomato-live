package tech.omslabs.tomatolive.order;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tech.omslabs.tomatolive.auth.service.CurrentUserService;
import tech.omslabs.tomatolive.order.OrderService.CreationResult;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Order creation (idempotent), retrieval (BOLA-protected), and lifecycle status transitions")
@SecurityRequirement(name = "bearerAuth")
public class OrderController {

    private final OrderService orderService;
    private final CurrentUserService currentUserService;

    public OrderController(OrderService orderService, CurrentUserService currentUserService) {
        this.orderService = orderService;
        this.currentUserService = currentUserService;
    }

    @PostMapping
    @Operation(summary = "Create an order idempotently (CUSTOMER only)")
    public ResponseEntity<OrderResponse> createOrder(
            @Parameter(description = "Customer-scoped unique idempotency key (max 255 characters)", required = true)
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        CreationResult result = orderService.createOrder(currentUserService.from(jwt), idempotencyKey, request);
        OrderResponse body = result.response();
        return ResponseEntity.status(result.httpStatus())
                .location(URI.create("/api/orders/" + body.id()))
                .body(body);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Retrieve current order state (ownership enforced)")
    public ResponseEntity<OrderResponse> getOrder(
            @PathVariable UUID id,
            @AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok(orderService.getOrder(currentUserService.from(jwt), id));
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Transition order status (role, ownership, lock, and precondition enforced)")
    public ResponseEntity<OrderResponse> updateStatus(
            @PathVariable UUID id,
            @Valid @RequestBody UpdateOrderStatusRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok(orderService.updateStatus(currentUserService.from(jwt), id, request.status()));
    }
}
