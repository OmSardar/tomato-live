package tech.omslabs.tomatolive.order;

import org.springframework.http.HttpStatus;

/**
 * Authoritative Phase 08 error factory for order operations.
 * Reuses exact codes from docs/api/02-error-specification.md and tomato-openapi.yaml.
 */
public final class OrderErrors {

    private OrderErrors() {
    }

    public static OrderException validationError(String message) {
        return new OrderException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", message);
    }

    public static OrderException idempotencyKeyRequired(String message) {
        return new OrderException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", message);
    }

    public static OrderException accessDenied() {
        return new OrderException(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Access to this resource is denied.");
    }

    public static OrderException orderNotFound() {
        return new OrderException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found.");
    }

    public static OrderException restaurantNotFound() {
        return new OrderException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found.");
    }

    public static OrderException idempotencyConflict() {
        return new OrderException(
                HttpStatus.CONFLICT,
                "IDEMPOTENCY_CONFLICT",
                "Idempotency-Key was already used with a different request payload.");
    }

    public static OrderException invalidTransition(String message) {
        return new OrderException(HttpStatus.CONFLICT, "INVALID_ORDER_TRANSITION", message);
    }

    public static OrderException paymentRequired() {
        return new OrderException(
                HttpStatus.CONFLICT,
                "PAYMENT_REQUIRED_FOR_ACCEPTANCE",
                "Order payment must succeed before restaurant acceptance.");
    }
}
