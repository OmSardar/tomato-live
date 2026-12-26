package tech.omslabs.tomatolive.evaluation.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public record CreateActorsRequest(
        @NotNull @Min(0) @Max(1000) Integer riders,
        @NotNull @Min(0) @Max(1000) Integer restaurants,
        @NotNull @Min(0) @Max(1000) Integer customers,
        @NotNull @Valid Coordinates near,
        @NotNull @Min(1) @Max(100) @JsonProperty("rider_capacity") Integer riderCapacity
) {
    public static final double REDIS_GEO_MAX_LAT = 85.05112878;

    public record Coordinates(
            @NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {
        @AssertTrue(message = "Coordinates must be finite numbers")
        public boolean isFinite() {
            return lat != null && lng != null && Double.isFinite(lat) && Double.isFinite(lng);
        }
    }
}
