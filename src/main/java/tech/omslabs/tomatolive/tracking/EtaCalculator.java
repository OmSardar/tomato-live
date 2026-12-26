package tech.omslabs.tomatolive.tracking;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tech.omslabs.tomatolive.order.OrderStatus;
import tech.omslabs.tomatolive.rider.location.RiderLocationStore.Position;

/**
 * Pure Haversine distance and dynamic two-segment / single-segment delivery ETA calculator.
 * Reusable by Phase 17 AI customer support without opening SSE connections.
 *
 * Limitations: Does not model live traffic, road networks, or multi-stop batching.
 * Zero ETA or proximity alone never transitions an order to DELIVERED.
 */
@Component
public class EtaCalculator {

    public static final double EARTH_RADIUS_METERS = 6_371_000.0;

    private final double speedMetersPerSecond;
    private final double roadFactor;
    private final long pickupBufferSeconds;

    public EtaCalculator(
            @Value("${tomato.eta.average-speed-kmh:20}") double averageSpeedKmh,
            @Value("${tomato.eta.road-factor:1.25}") double roadFactor,
            @Value("${tomato.eta.pickup-buffer:120s}") Duration pickupBuffer) {
        if (!Double.isFinite(averageSpeedKmh) || averageSpeedKmh <= 0.0) {
            throw new IllegalStateException("average-speed-kmh must be positive.");
        }
        if (!Double.isFinite(roadFactor) || roadFactor < 1.0) {
            throw new IllegalStateException("road-factor must be >= 1.0.");
        }
        if (pickupBuffer == null || pickupBuffer.isNegative()) {
            throw new IllegalStateException("pickup-buffer must not be negative.");
        }
        this.speedMetersPerSecond = (averageSpeedKmh * 1000.0) / 3600.0;
        this.roadFactor = roadFactor;
        this.pickupBufferSeconds = pickupBuffer.toSeconds();
    }

    public static double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);

        double sinLat = Math.sin(dLat / 2.0);
        double sinLng = Math.sin(dLng / 2.0);
        double a = (sinLat * sinLat) + (Math.cos(rLat1) * Math.cos(rLat2) * sinLng * sinLng);
        // Clamp against floating-point overshoot at antipodal coordinates.
        double clamped = Math.max(0.0, Math.min(1.0, a));
        double c = 2.0 * Math.atan2(Math.sqrt(clamped), Math.sqrt(1.0 - clamped));
        return EARTH_RADIUS_METERS * c;
    }

    public Long estimateSeconds(
            OrderStatus status,
            boolean hasAssignedRider,
            Position riderPosition,
            double restaurantLat,
            double restaurantLng,
            double customerLat,
            double customerLng) {
        if (status == null) {
            return null;
        }
        if (status == OrderStatus.DELIVERED) {
            return 0L;
        }
        if (status == OrderStatus.CANCELLED || status == OrderStatus.PLACED || status == OrderStatus.ACCEPTED) {
            return null;
        }
        if (!hasAssignedRider || riderPosition == null) {
            return null;
        }

        if (status == OrderStatus.READY) {
            double toRestaurant = haversineMeters(riderPosition.lat(), riderPosition.lng(), restaurantLat, restaurantLng);
            double toCustomer = haversineMeters(restaurantLat, restaurantLng, customerLat, customerLng);
            double adjustedMeters = (toRestaurant + toCustomer) * roadFactor;
            return (long) Math.ceil(adjustedMeters / speedMetersPerSecond) + pickupBufferSeconds;
        }

        if (status == OrderStatus.PICKED_UP) {
            double toCustomer = haversineMeters(riderPosition.lat(), riderPosition.lng(), customerLat, customerLng);
            double adjustedMeters = toCustomer * roadFactor;
            return (long) Math.ceil(adjustedMeters / speedMetersPerSecond);
        }

        return null;
    }
}
