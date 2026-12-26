package tech.omslabs.tomatolive.evaluation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tech.omslabs.tomatolive.evaluation.service.CoordinateGenerator;
import tech.omslabs.tomatolive.evaluation.service.CoordinateGenerator.Point;

class CoordinateGeneratorTest {

    @Test
    void generatesPointsWithinExpectedOffset() {
        for (int i = 0; i < 50; i++) {
            Point p = CoordinateGenerator.randomNear(22.5726, 88.3639);
            assertTrue(Math.abs(p.lat() - 22.5726) <= CoordinateGenerator.MAX_OFFSET_DEGREES);
            assertTrue(Math.abs(p.lng() - 88.3639) <= CoordinateGenerator.MAX_OFFSET_DEGREES);
        }
    }

    @Test
    void clampsLatitudeToRedisGeoBoundsAndWrapsLongitude() {
        Point north = CoordinateGenerator.nearWithOffsets(85.0511, 179.999, 0.002, 0.002);
        assertEquals(CoordinateGenerator.REDIS_GEO_MAX_LAT, north.lat());
        assertEquals(-179.999, north.lng(), 1e-6);
    }

    @Test
    void rejectsInvalidOriginCoordinates() {
        assertThrows(IllegalArgumentException.class, () -> CoordinateGenerator.randomNear(89.0, 88.0));
        assertThrows(IllegalArgumentException.class, () -> CoordinateGenerator.randomNear(Double.NaN, 88.0));
        assertThrows(IllegalArgumentException.class, () -> CoordinateGenerator.randomNear(22.0, Double.POSITIVE_INFINITY));
    }
}
