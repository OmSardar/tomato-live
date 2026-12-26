package tech.omslabs.tomatolive.evaluation.service;

import java.util.concurrent.ThreadLocalRandom;
import tech.omslabs.tomatolive.evaluation.dto.CreateActorsRequest;

public final class CoordinateGenerator {

    public static final double MAX_OFFSET_DEGREES = 0.002;
    public static final double REDIS_GEO_MAX_LAT = CreateActorsRequest.REDIS_GEO_MAX_LAT;

    private CoordinateGenerator() {
    }

    public record Point(double lat, double lng) {
    }

    public static Point randomNear(double baseLat, double baseLng) {
        return nearWithOffsets(
                baseLat,
                baseLng,
                ThreadLocalRandom.current().nextDouble(-MAX_OFFSET_DEGREES, MAX_OFFSET_DEGREES),
                ThreadLocalRandom.current().nextDouble(-MAX_OFFSET_DEGREES, MAX_OFFSET_DEGREES));
    }

    public static Point nearWithOffsets(double baseLat, double baseLng, double latOffset, double lngOffset) {
        if (!Double.isFinite(baseLat) || !Double.isFinite(baseLng)
                || Math.abs(baseLat) > REDIS_GEO_MAX_LAT
                || Math.abs(baseLng) > 180.0) {
            throw new IllegalArgumentException("Invalid origin coordinates");
        }
        double lat = Math.max(-REDIS_GEO_MAX_LAT, Math.min(REDIS_GEO_MAX_LAT, baseLat + latOffset));
        double lng = wrapLongitude(baseLng + lngOffset);
        return new Point(lat, lng);
    }

    private static double wrapLongitude(double lng) {
        double wrapped = lng;
        while (wrapped > 180.0) {
            wrapped -= 360.0;
        }
        while (wrapped < -180.0) {
            wrapped += 360.0;
        }
        return wrapped;
    }
}
