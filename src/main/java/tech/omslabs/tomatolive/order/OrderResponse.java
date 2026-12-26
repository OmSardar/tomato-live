package tech.omslabs.tomatolive.order;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record OrderResponse(
        UUID id,
        OrderStatus status,
        long total,
        @JsonProperty("payment_status") String paymentStatus,
        @JsonProperty("rider_id") UUID riderId
) {
}
