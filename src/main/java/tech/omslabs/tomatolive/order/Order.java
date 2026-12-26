package tech.omslabs.tomatolive.order;

import java.time.Instant;
import java.util.UUID;

public record Order(
        UUID id,
        UUID customerId,
        UUID restaurantId,
        OrderStatus status,
        long total,
        String currency,
        String paymentStatus,
        UUID activeRiderId,
        double deliveryLatitude,
        double deliveryLongitude,
        Instant createdAt,
        Instant updatedAt,
        Instant acceptedAt,
        Instant readyAt,
        Instant pickedUpAt,
        Instant deliveredAt,
        Instant cancelledAt
) {
    public OrderResponse toResponse() {
        return new OrderResponse(id, status, total, paymentStatus, activeRiderId);
    }
}
