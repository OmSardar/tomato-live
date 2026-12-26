package tech.omslabs.tomatolive.rider.location;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

public record LocationRequest(
        @NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") Double lat,
        @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
) {
    public static final double REDIS_GEO_MAX_LAT = 85.05112878;
    public static final double MAX_LNG = 180.0;

    @AssertTrue(message = "Coordinates must be finite numbers")
    public boolean isFinite() {
        return lat != null && lng != null && Double.isFinite(lat) && Double.isFinite(lng);
    }
}
