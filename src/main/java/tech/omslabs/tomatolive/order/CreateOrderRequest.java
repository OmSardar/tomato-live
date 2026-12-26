package tech.omslabs.tomatolive.order;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

public record CreateOrderRequest(
        @NotNull @JsonProperty("restaurant_id") UUID restaurantId,
        @NotEmpty @Size(max = 100) List<@NotNull @Valid OrderItemRequest> items,
        @NotNull @Valid @JsonProperty("delivery_location") DeliveryLocation deliveryLocation
) {
    public record OrderItemRequest(
            @NotBlank @Size(max = 200) @Pattern(regexp = "^[^\\p{Cntrl}]+$", message = "must not contain control characters") String name,
            @NotNull @Min(1) @Max(100_000) Integer quantity,
            @NotNull @Min(0) @JsonProperty("unit_price") Long unitPrice
    ) {
    }

    public record DeliveryLocation(
            @NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {
        @AssertTrue(message = "Coordinates must be finite numbers")
        public boolean isFinite() {
            return lat != null && lng != null && Double.isFinite(lat) && Double.isFinite(lng);
        }
    }
}
